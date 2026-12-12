package com.github.seregamorph.maven.turbo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.maven.RepositoryUtils;
import org.apache.maven.execution.ProjectDependencyGraph;
import org.apache.maven.lifecycle.internal.ProjectSegment;
import org.apache.maven.lifecycle.internal.builder.multithreaded.ConcurrencyDependencyGraph;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.RepositorySessionDecorator;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.ArtifactTypeRegistry;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.repository.LocalArtifactRequest;
import org.eclipse.aether.repository.LocalArtifactResult;
import org.eclipse.aether.repository.LocalRepositoryManager;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Best-effort background download of remote (non-reactor) dependencies of the projects of a task segment. It iterates
 * its own copy of the project dependency graph independently of the build: it starts with the root projects, and once
 * the dependencies of a project are resolved, its downstream projects whose upstream projects are all resolved are
 * submitted. So it is not limited by the build progress and usually runs well ahead of it.
 * <p>
 * The resolved artifacts are only stored in the local repository, Maven's own dependency resolution of the project
 * (and its caches) is not affected: it will just find the files locally. Only the artifacts missing in the local
 * repository are resolved, in small batches: the resolver locks all artifacts of a request exclusively while
 * downloading, which would block the build threads resolving the same artifacts.
 * <p>
 * Modules of the multi-module project (including the ones not selected via "-pl") are excluded from the dependency
 * collection: they may not be built yet, so the resolver would look them up in the remote repositories. The transitive
 * remote dependencies of a selected module are prefetched with the module itself, the ones of a non-selected module are
 * resolved by the regular project dependency resolution.
 * <p>
 * The repository session of a project is decorated with the {@link RepositorySessionDecorator}s the same way as
 * Maven's own project dependency resolution does, e.g. a decorating workspace reader can map the modules to their
 * local build output. The artifacts provided by the workspace reader are not resolved.
 * <p>
 * Failures are ignored (logged on debug level), the regular project dependency resolution reports them.
 *
 * @author Sergey Chernov
 */
final class DependencyPrefetcher {

    private static final Logger logger = LoggerFactory.getLogger(DependencyPrefetcher.class);

    private final RepositorySystem repositorySystem;
    private final List<RepositorySessionDecorator> repositorySessionDecorators;
    private final Set<String> moduleKeys;
    private final ProjectDependencyGraph projectDependencyGraph;
    // ConcurrencyDependencyGraph is not thread safe, all access is synchronized on it
    private final ConcurrencyDependencyGraph loadDepsAheadGraph;
    private final Map<MavenProject, ProjectSegment> projectBuildMap;
    private final ExecutorService executor;

    // projects which have started building, their own dependency resolution does the job
    private final Set<MavenProject> started = ConcurrentHashMap.newKeySet();
    private volatile boolean cancelled;

    DependencyPrefetcher(
        RepositorySystem repositorySystem,
        List<RepositorySessionDecorator> repositorySessionDecorators,
        Collection<MavenProject> allProjects,
        ProjectDependencyGraph projectDependencyGraph,
        ConcurrencyDependencyGraph loadDepsAheadGraph,
        Map<MavenProject, ProjectSegment> projectBuildMap,
        int threads
    ) {
        this.repositorySystem = repositorySystem;
        this.repositorySessionDecorators = repositorySessionDecorators;
        Set<String> moduleKeys = new HashSet<>();
        for (MavenProject project : allProjects) {
            moduleKeys.add(key(project.getGroupId(), project.getArtifactId(), project.getVersion()));
        }
        this.moduleKeys = moduleKeys;
        this.projectDependencyGraph = projectDependencyGraph;
        this.loadDepsAheadGraph = loadDepsAheadGraph;
        this.projectBuildMap = projectBuildMap;
        AtomicInteger threadCounter = new AtomicInteger();
        // executor supporting task ordering, prioritize modules that have more downstream dependencies (same as the
        // build executor)
        this.executor = OrderedExecutorUtils.newFixedOrderedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "mvn-turbo-deps-ahead-" + threadCounter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Start iterating the graph from the root projects.
     */
    void start() {
        List<MavenProject> rootProjects;
        synchronized (loadDepsAheadGraph) {
            rootProjects = loadDepsAheadGraph.getRootSchedulableBuilds();
        }
        List<MavenProject> sortedProjects = OrderedExecutorUtils.sortByProjectOrder(projectDependencyGraph,
            rootProjects);
        for (MavenProject project : sortedProjects) {
            submit(project);
        }
    }

    /**
     * Mark the project as started building, so its pending prefetch (if any) is skipped (the iteration of the graph
     * continues).
     */
    void markStarted(MavenProject project) {
        started.add(project);
    }

    /**
     * Stop the iteration, drop the pending prefetches and interrupt the running ones.
     */
    void cancel() {
        cancelled = true;
        executor.shutdownNow();
    }

    private void submit(MavenProject project) {
        try {
            // submit (not execute) to wrap the task as OrderedFutureTask comparable in the priority queue
            int order = OrderedExecutorUtils.getProjectOrder(projectDependencyGraph, project);
            executor.submit(new OrderedCallable<>(order, () -> {
                process(project);
                return null;
            }));
        } catch (RejectedExecutionException e) {
            // cancelled
        }
    }

    private void process(MavenProject project) {
        if (isCancelled()) {
            return;
        }
        prefetch(project);
        if (isCancelled()) {
            return;
        }
        List<MavenProject> nextProjects;
        synchronized (loadDepsAheadGraph) {
            nextProjects = loadDepsAheadGraph.markAsFinished(project);
        }
        List<MavenProject> sortedProjects = OrderedExecutorUtils.sortByProjectOrder(projectDependencyGraph,
            nextProjects);
        for (MavenProject nextProject : sortedProjects) {
            submit(nextProject);
        }
    }

    private boolean isCancelled() {
        return cancelled || Thread.currentThread().isInterrupted();
    }

    private void prefetch(MavenProject project) {
        if (started.contains(project)) {
            logger.debug("Skipping prefetching dependencies of {}: build already started", project);
            return;
        }
        long startNanos = System.nanoTime();
        try {
            RepositorySystemSession repositorySession = getRepositorySession(project);
            CollectRequest collectRequest = createCollectRequest(project, repositorySession);
            if (collectRequest.getDependencies().isEmpty()) {
                logger.debug("No remote dependencies to prefetch for {}", project);
                return;
            }
            logger.debug("Prefetching dependencies of {}", project);
            // collection downloads the missing POMs (each one is locked separately)
            DependencyNode root = repositorySystem.collectDependencies(repositorySession, collectRequest).getRoot();
            List<ArtifactRequest> missingArtifacts = getMissingArtifacts(repositorySession, root);
            if (missingArtifacts.isEmpty()) {
                logger.debug("Dependencies of {} are already available locally ({}ms)", project,
                    elapsedMillis(startNanos));
                return;
            }
            resolveInBatches(repositorySession, project, missingArtifacts);
            logger.debug("Prefetched {} missing artifacts of {} in {}ms", missingArtifacts.size(), project,
                elapsedMillis(startNanos));
        } catch (Exception e) {
            // will be reported by the regular project dependency resolution
            logger.debug("Failed to prefetch dependencies of {}", project, e);
        }
    }

    /**
     * Same as {@link org.apache.maven.project.DefaultProjectDependenciesResolver}: apply the decorators to the
     * repository session of the project, e.g. to replace the workspace reader.
     */
    private RepositorySystemSession getRepositorySession(MavenProject project) {
        RepositorySystemSession repositorySession = projectBuildMap.get(project).getSession().getRepositorySession();
        for (RepositorySessionDecorator decorator : repositorySessionDecorators) {
            RepositorySystemSession decorated = decorator.decorate(project, repositorySession);
            if (decorated != null) {
                repositorySession = decorated;
            }
        }
        return repositorySession;
    }

    /**
     * Collect the artifacts of the (conflict-resolved) dependency graph that are not available in the local
     * repository yet.
     * <p>
     * Only the missing artifacts should be resolved: the resolver acquires an exclusive lock on all artifacts of
     * a request while downloading any of them, so resolving the whole graph would block the build threads
     * resolving the same (already local) artifacts until the downloads are completed.
     */
    private List<ArtifactRequest> getMissingArtifacts(RepositorySystemSession repositorySession, DependencyNode root) {
        LocalRepositoryManager localRepositoryManager = repositorySession.getLocalRepositoryManager();
        WorkspaceReader workspaceReader = repositorySession.getWorkspaceReader();
        Map<String, ArtifactRequest> missingArtifacts = new LinkedHashMap<>();
        Set<DependencyNode> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<DependencyNode> nodes = new ArrayDeque<>();
        nodes.push(root);
        while (!nodes.isEmpty()) {
            DependencyNode node = nodes.pop();
            if (!visited.add(node)) {
                continue;
            }
            for (DependencyNode child : node.getChildren()) {
                nodes.push(child);
            }
            Artifact artifact = node.getArtifact();
            org.eclipse.aether.graph.Dependency dependency = node.getDependency();
            if (artifact == null || dependency == null || "system".equals(dependency.getScope())
                || isModuleArtifact(artifact)
                || missingArtifacts.containsKey(artifact.toString())
                || (workspaceReader != null && workspaceReader.findArtifact(artifact) != null)) {
                continue;
            }
            LocalArtifactResult localArtifact = localRepositoryManager.find(repositorySession,
                new LocalArtifactRequest(artifact, node.getRepositories(), null));
            if (!localArtifact.isAvailable()) {
                missingArtifacts.put(artifact.toString(),
                    new ArtifactRequest(artifact, node.getRepositories(), null));
            }
        }
        return new ArrayList<>(missingArtifacts.values());
    }

    private void resolveInBatches(
        RepositorySystemSession repositorySession,
        MavenProject project,
        List<ArtifactRequest> artifactRequests
    ) {
        // small batches limit the set of artifacts locked at once, the artifacts of a batch are downloaded in
        // parallel by the resolver connector
        int batchSize = getConnectorThreads(repositorySession);
        for (int i = 0; i < artifactRequests.size() && !isCancelled(); i += batchSize) {
            List<ArtifactRequest> batch =
                artifactRequests.subList(i, Math.min(i + batchSize, artifactRequests.size()));
            try {
                repositorySystem.resolveArtifacts(repositorySession, batch);
            } catch (ArtifactResolutionException e) {
                // will be reported by the regular project dependency resolution
                logger.debug("Failed to prefetch some artifacts of {}", project, e);
            }
        }
    }

    private static int getConnectorThreads(RepositorySystemSession repositorySession) {
        Object value = repositorySession.getConfigProperties().get("aether.connector.basic.threads");
        if (value != null) {
            try {
                int threads = Integer.parseInt(value.toString().trim());
                if (threads > 0) {
                    return threads;
                }
            } catch (NumberFormatException e) {
                // default
            }
        }
        return 5;
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private CollectRequest createCollectRequest(MavenProject project, RepositorySystemSession repositorySession) {
        ArtifactTypeRegistry typeRegistry = repositorySession.getArtifactTypeRegistry();
        List<Dependency> dependencies = new ArrayList<>();
        for (org.apache.maven.model.Dependency dependency : project.getDependencies()) {
            if (!moduleKeys.contains(
                key(dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion()))) {
                dependencies.add(RepositoryUtils.toDependency(dependency, typeRegistry));
            }
        }
        List<Dependency> managedDependencies = new ArrayList<>();
        DependencyManagement dependencyManagement = project.getDependencyManagement();
        if (dependencyManagement != null) {
            for (org.apache.maven.model.Dependency dependency : dependencyManagement.getDependencies()) {
                managedDependencies.add(RepositoryUtils.toDependency(dependency, typeRegistry));
            }
        }
        return new CollectRequest(dependencies, managedDependencies, project.getRemoteProjectRepositories());
    }

    private boolean isModuleArtifact(Artifact artifact) {
        // modules can still be reached via remote dependencies (rare), don't resolve them (they may be not built yet,
        // or not selected via "-pl")
        return moduleKeys.contains(
            key(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion()));
    }

    private static String key(String groupId, String artifactId, String version) {
        return groupId + ':' + artifactId + ':' + version;
    }
}
