package com.github.seregamorph.maven.turbo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.graph.DefaultProjectDependencyGraph;
import org.apache.maven.lifecycle.internal.LifecycleModuleBuilder;
import org.apache.maven.lifecycle.internal.LifecycleTask;
import org.apache.maven.lifecycle.internal.ProjectBuildList;
import org.apache.maven.lifecycle.internal.ProjectSegment;
import org.apache.maven.lifecycle.internal.ReactorBuildStatus;
import org.apache.maven.lifecycle.internal.ReactorContext;
import org.apache.maven.lifecycle.internal.TaskSegment;
import org.apache.maven.model.Build;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.RepositorySessionDecorator;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.collection.CollectResult;
import org.eclipse.aether.graph.DefaultDependencyNode;
import org.eclipse.aether.repository.LocalArtifactRequest;
import org.eclipse.aether.repository.LocalArtifactResult;
import org.eclipse.aether.repository.LocalRepositoryManager;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.repository.WorkspaceRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class TurboBuilderTest {

    private static final long AWAIT_SECONDS = 10;
    // time given to a wrong scheduler to start a waiting project too early
    private static final long ABSENCE_MILLIS = 200;

    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, CountDownLatch> latches = new ConcurrentHashMap<>();
    private final Map<MavenProject, ProjectBuild> builds = new HashMap<>();
    // artifactIds of each resolveArtifacts batch
    private final List<List<String>> prefetchBatches = Collections.synchronizedList(new ArrayList<>());
    // artifactIds available in the local repository
    private final Set<String> localArtifacts = ConcurrentHashMap.newKeySet();
    // transitive dependencies (coordinates) of remote dependencies by artifactId
    private final Map<String, List<String>> transitiveDependencies = new ConcurrentHashMap<>();
    private String connectorThreads;
    // behaviour of the prefetch of a module by its remote dependency artifactId, default: success
    private final Map<String, Prefetch> prefetches = new ConcurrentHashMap<>();
    private final List<RepositorySessionDecorator> repositorySessionDecorators = new ArrayList<>();
    // repository sessions passed to collectDependencies
    private final List<RepositorySystemSession> collectSessions = Collections.synchronizedList(new ArrayList<>());
    // artifactIds of the direct dependencies of each collectDependencies request
    private final List<List<String>> collectedDependencies = Collections.synchronizedList(new ArrayList<>());
    private ReactorBuildStatus reactorBuildStatus;
    private boolean loadDepsAhead;
    private String loadDepsAheadThreads;

    @Test
    public void shouldPrefetchDependenciesAheadOfBuild() throws Exception {
        loadDepsAhead = true;
        var core = project("core");
        var app = project("app", core);
        addRemoteDependency(app, "app-lib");
        var report = project("report", app);
        addRemoteDependency(report, "report-lib");
        builds.put(core, project -> {
            // the prefetch iterates the graph independently of the build: even report (two steps ahead) is loaded
            // while core is being built
            await("prefetch:report-lib");
            signal(project);
        });

        var result = build(List.of(core, app, report));

        assertEquals(List.of(), result.getExceptions());
        // reactor modules are excluded from the collection, core has no remote dependencies to prefetch
        assertOrder("start:core", "prefetch:app-lib", "prefetch:report-lib", "end:core");
        assertEquals(List.of(List.of("app-lib"), List.of("report-lib")), prefetchBatches);
    }

    @Test
    public void shouldPrefetchOnlyMissingRemoteArtifacts() throws Exception {
        loadDepsAhead = true;
        var core = project("core");
        var app = project("app", core);
        addRemoteDependency(app, "app-lib");
        addRemoteDependency(app, "local-lib");
        localArtifacts.add("local-lib");
        // reactor module reached via a remote dependency, and a reactor artifactId with another version
        transitiveDependencies.put("app-lib", List.of("com.example:core:1.0", "com.example:core:0.9",
            "org.example:transitive-lib:1.0"));
        builds.put(core, project -> {
            await("resolved:app-lib");
            await("resolved:core");
            await("resolved:transitive-lib");
            signal(project);
        });

        var result = build(List.of(core, app));

        assertEquals(List.of(), result.getExceptions());
        assertEquals(1, prefetchBatches.size(), events::toString);
        assertEquals(Set.of("app-lib", "core", "transitive-lib"), Set.copyOf(prefetchBatches.get(0)));
        assertEquals(3, prefetchBatches.get(0).size(), "core:0.9 only, core:1.0 is a reactor module");
    }

    @Test
    public void shouldNotPrefetchNonSelectedModules() throws Exception {
        loadDepsAhead = true;
        // a module of the multi-module project not selected via "-pl"
        var resources = project("resources");
        var core = project("core");
        var app = project("app", core, resources);
        addRemoteDependency(app, "app-lib");
        // the non-selected module reached via a remote dependency
        transitiveDependencies.put("app-lib", List.of("com.example:resources:1.0", "org.example:transitive-lib:1.0"));
        builds.put(core, project -> {
            await("resolved:transitive-lib");
            signal(project);
        });

        var result = build(List.of(core, app), List.of(resources, core, app));

        assertEquals(List.of(), result.getExceptions());
        assertEquals(List.of(List.of("app-lib")), collectedDependencies, events::toString);
        assertEquals(1, prefetchBatches.size(), events::toString);
        assertEquals(Set.of("app-lib", "transitive-lib"), Set.copyOf(prefetchBatches.get(0)));
    }

    @Test
    public void shouldApplyRepositorySessionDecorators() throws Exception {
        loadDepsAhead = true;
        var core = project("core");
        var app = project("app", core);
        // a module of the multi-module project not selected via "-pl" is not a reactor module, but it's provided by
        // a decorating workspace reader (e.g. maven-local-workspace-reader), so it should not be resolved remotely
        addRemoteDependency(app, "not-selected");
        transitiveDependencies.put("not-selected", List.of("org.example:transitive-lib:1.0"));
        WorkspaceReader workspaceReader = new WorkspaceReader() {
            private final WorkspaceRepository repository = new WorkspaceRepository("test");

            @Override
            public WorkspaceRepository getRepository() {
                return repository;
            }

            @Override
            public File findArtifact(org.eclipse.aether.artifact.Artifact artifact) {
                return "not-selected".equals(artifact.getArtifactId()) ? new File("not-selected.jar") : null;
            }

            @Override
            public List<String> findVersions(org.eclipse.aether.artifact.Artifact artifact) {
                return List.of();
            }
        };
        repositorySessionDecorators.add((project, session) -> null);
        repositorySessionDecorators.add((project, session) -> {
            var decorated = new DefaultRepositorySystemSession(session);
            decorated.setWorkspaceReader(workspaceReader);
            return decorated;
        });
        builds.put(core, project -> {
            await("resolved:transitive-lib");
            signal(project);
        });

        var result = build(List.of(core, app));

        assertEquals(List.of(), result.getExceptions());
        assertEquals(List.of(List.of("transitive-lib")), prefetchBatches, events::toString);
        assertEquals(1, collectSessions.size());
        assertEquals(workspaceReader, collectSessions.get(0).getWorkspaceReader());
    }

    @Test
    public void shouldPrefetchInConnectorSizedBatches() throws Exception {
        loadDepsAhead = true;
        connectorThreads = "2";
        var core = project("core");
        var app = project("app", core);
        addRemoteDependency(app, "lib1");
        addRemoteDependency(app, "lib2");
        addRemoteDependency(app, "lib3");
        builds.put(core, project -> {
            await("resolved:lib1");
            await("resolved:lib2");
            await("resolved:lib3");
            signal(project);
        });

        var result = build(List.of(core, app));

        assertEquals(List.of(), result.getExceptions());
        assertEquals(List.of(2, 1), prefetchBatches.stream().map(List::size).collect(Collectors.toList()),
            events::toString);
    }

    @Test
    public void shouldContinuePrefetchingAfterPrefetchFailure() throws Exception {
        loadDepsAhead = true;
        var core = project("core");
        var app = project("app", core);
        addRemoteDependency(app, "app-lib");
        var report = project("report", app);
        addRemoteDependency(report, "report-lib");
        prefetches.put("app-lib", () -> {
            throw new IllegalStateException("app-lib is not available");
        });
        builds.put(core, project -> {
            await("prefetch:report-lib");
            signal(project);
        });

        var result = build(List.of(core, app, report));

        // the regular dependency resolution of the module reports the failure, not the prefetch
        assertEquals(List.of(), result.getExceptions());
        assertOrder("prefetch:app-lib", "prefetch:report-lib", "end:report");
    }

    @Test
    public void shouldCancelPrefetchingOnBuildFailure() throws Exception {
        loadDepsAhead = true;
        var core = project("core");
        var app = project("app", core);
        addRemoteDependency(app, "app-lib");
        var report = project("report", app);
        addRemoteDependency(report, "report-lib");
        prefetches.put("app-lib", () -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                record("interrupted:app-lib");
                throw e;
            }
        });
        builds.put(core, project -> {
            await("prefetch:app-lib");
            throw new IllegalStateException("core failure");
        });

        var result = build(List.of(core, app, report));

        assertEquals(1, result.getExceptions().size());
        await("interrupted:app-lib");
        assertAbsent("prefetch:report-lib");
    }

    @Test
    public void shouldPrefetchDependenciesInParallel() throws Exception {
        loadDepsAhead = true;
        loadDepsAheadThreads = "2";
        var core = project("core");
        var app1 = project("app1", core);
        addRemoteDependency(app1, "app1-lib");
        var app2 = project("app2", core);
        addRemoteDependency(app2, "app2-lib");
        // each prefetch completes only when the other one is started
        prefetches.put("app1-lib", () -> await("prefetch:app2-lib"));
        prefetches.put("app2-lib", () -> await("prefetch:app1-lib"));
        builds.put(core, project -> {
            await("prefetched:app1-lib");
            await("prefetched:app2-lib");
            signal(project);
        });

        var result = build(List.of(core, app1, app2));

        assertEquals(List.of(), result.getExceptions());
    }

    @Test
    public void shouldPrefetchExecutedPluginsOnce() throws Exception {
        loadDepsAhead = true;
        var core = project("core");
        var buildPlugin = project("build-plugin");
        var app = project("app", core);
        addRemoteDependency(app, "app-lib");
        addPlugin(app, "org.example", "compiler-plugin", "compile");
        // not executed in "mvn install"
        addPlugin(app, "org.example", "deploy-plugin", "deploy");
        // reactor module
        addPlugin(app, "com.example", "build-plugin", "compile");
        var report = project("report", app);
        addRemoteDependency(report, "report-lib");
        addPlugin(report, "org.example", "compiler-plugin", "compile");
        // provided dependencies of plugins are not resolved by Maven
        transitiveDependencies.put("compiler-plugin", List.of("org.example:plexus-compiler:1.0",
            "org.apache.maven:maven-plugin-api:3.0@provided"));
        builds.put(core, project -> {
            await("resolved:report-lib");
            signal(project);
        });

        var result = build(List.of(core, buildPlugin, app, report));

        assertEquals(List.of(), result.getExceptions());
        var prefetched = prefetchBatches.stream().flatMap(List::stream).sorted().collect(Collectors.toList());
        assertEquals(List.of("app-lib", "compiler-plugin", "plexus-compiler", "report-lib"), prefetched);
        // the plugins of a project are prefetched before its dependencies
        assertOrder("resolved:compiler-plugin", "resolved:app-lib");
    }

    @Test
    public void shouldNotPrefetchDependenciesByDefault() throws Exception {
        var core = project("core");
        var app = project("app", core);

        var result = build(List.of(core, app));

        assertEquals(List.of(), result.getExceptions());
        assertOrder("end:core", "end:app");
        assertTrue(prefetchBatches.isEmpty());
    }

    @Test
    public void shouldScheduleWaitingProjectAfterFullUpstreamCompletion() throws Exception {
        var core = project("core");
        var app = project("app", core);
        var report = waitingProject("report", core);
        builds.put(core, project -> {
            signal(project);
            // app is scheduled by the signal and fully built while core still runs its tests
            await("end:app");
            assertAbsent("start:report");
        });

        var result = build(List.of(core, app, report));

        assertEquals(List.of(), result.getExceptions());
        assertOrder("end:app", "end:core", "start:report", "end:report");
    }

    @Test
    public void shouldWaitForTransitiveUpstreamCompletion() throws Exception {
        var lib = project("lib");
        var core = project("core", lib);
        var report = waitingProject("report", core);
        builds.put(lib, project -> {
            signal(project);
            // core is fully built while lib still runs its tests
            await("end:core");
            assertAbsent("start:report");
        });

        var result = build(List.of(lib, core, report));

        assertEquals(List.of(), result.getExceptions());
        assertOrder("end:core", "end:lib", "start:report", "end:report");
    }

    @Test
    public void shouldWaitForUpstreamWithoutTurboSignal() throws Exception {
        var core = project("core");
        var report = waitingProject("report", core);
        // e.g. skipTurboSignal or no package phase
        builds.put(core, project -> {
        });

        var result = build(List.of(core, report));

        assertEquals(List.of(), result.getExceptions());
        assertOrder("start:core", "end:core", "start:report", "end:report");
    }

    @Test
    public void shouldSkipWaitingProjectOnUpstreamFailureAtEnd() throws Exception {
        var core = project("core");
        var app = project("app", core);
        var report = waitingProject("report", core);
        var other = project("other");
        builds.put(core, project -> {
            signal(project);
            await("end:app");
            // test failure with --fail-at-end, the way LifecycleModuleBuilder handles it
            reactorBuildStatus.blackList(project);
            record("fail:core");
        });

        var result = build(List.of(core, app, report, other));

        assertEquals(List.of(), result.getExceptions());
        assertOrder("end:app", "fail:core", "skip:report");
        assertTrue(events.contains("end:other"), events::toString);
        assertFalse(events.contains("start:report"), events::toString);
    }

    @Test
    public void shouldNotScheduleWaitingProjectOnUpstreamFailFast() throws Exception {
        var core = project("core");
        var app = project("app", core);
        var report = waitingProject("report", core);
        builds.put(core, project -> {
            signal(project);
            await("end:app");
            // test failure with --fail-fast, the way LifecycleModuleBuilder handles it
            reactorBuildStatus.halt();
            record("fail:core");
        });

        var result = build(List.of(core, app, report));

        assertEquals(List.of(), result.getExceptions());
        assertOrder("end:app", "fail:core");
        assertFalse(events.stream().anyMatch(event -> event.endsWith(":report")), events::toString);
    }

    @Test
    public void shouldNotScheduleWaitingProjectOnUpstreamException() throws Exception {
        var core = project("core");
        var report = waitingProject("report", core);
        builds.put(core, project -> {
            signal(project);
            throw new IllegalStateException("core failure");
        });

        var result = build(List.of(core, report));

        assertEquals(1, result.getExceptions().size());
        assertFalse(events.stream().anyMatch(event -> event.endsWith(":report")), events::toString);
    }

    private DefaultMavenExecutionResult build(List<MavenProject> projects) throws Exception {
        return build(projects, projects);
    }

    private DefaultMavenExecutionResult build(
        List<MavenProject> projects,
        List<MavenProject> allProjects
    ) throws Exception {
        var request = new DefaultMavenExecutionRequest();
        request.setDegreeOfConcurrency(4);
        var userProperties = new Properties();
        if (loadDepsAhead) {
            userProperties.setProperty("turboLoadDepsAhead", "true");
        }
        if (loadDepsAheadThreads != null) {
            userProperties.setProperty("turboLoadDepsAheadThreads", loadDepsAheadThreads);
        }
        request.setUserProperties(userProperties);
        var result = new DefaultMavenExecutionResult();
        var repositorySession = new DefaultRepositorySystemSession(h -> false);
        repositorySession.setLocalRepositoryManager((LocalRepositoryManager) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{LocalRepositoryManager.class}, (proxy, method, args) -> {
                if (!method.getName().equals("find") || !(args[1] instanceof LocalArtifactRequest)) {
                    throw new UnsupportedOperationException(method.toString());
                }
                var localArtifactRequest = (LocalArtifactRequest) args[1];
                var localArtifactResult = new LocalArtifactResult(localArtifactRequest);
                localArtifactResult.setAvailable(
                    localArtifacts.contains(localArtifactRequest.getArtifact().getArtifactId()));
                return localArtifactResult;
            }));
        if (connectorThreads != null) {
            repositorySession.setConfigProperty("aether.connector.basic.threads", connectorThreads);
        }
        var session = new MavenSession(null, repositorySession, request, result);
        session.setProjects(projects);
        session.setAllProjects(allProjects);
        var graph = new DefaultProjectDependencyGraph(projects);
        session.setProjectDependencyGraph(graph);
        reactorBuildStatus = new ReactorBuildStatus(graph);
        var reactorContext = new ReactorContext(result, getClass().getClassLoader(), reactorBuildStatus);

        // like "mvn install"
        var taskSegment = new TaskSegment(false, new LifecycleTask("install"));
        var projectSegments = new ArrayList<ProjectSegment>();
        for (MavenProject project : projects) {
            projectSegments.add(new ProjectSegment(project, taskSegment, session.clone()));
        }

        var lifecycleModuleBuilder = new LifecycleModuleBuilder(null, null, null, List.of(), null) {
            @Override
            public void buildProject(
                MavenSession session,
                MavenSession rootSession,
                ReactorContext reactorContext,
                MavenProject currentProject,
                TaskSegment taskSegment
            ) {
                String artifactId = currentProject.getArtifactId();
                if (reactorContext.getReactorBuildStatus().isHaltedOrBlacklisted(currentProject)) {
                    record("skip:" + artifactId);
                    return;
                }
                record("start:" + artifactId);
                try {
                    builds.getOrDefault(currentProject, TurboBuilderTest::signal).build(currentProject);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                record("end:" + artifactId);
            }
        };

        var repositorySystem = (RepositorySystem) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{RepositorySystem.class}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "collectDependencies":
                        collectSessions.add((RepositorySystemSession) args[0]);
                        return collectDependencies((CollectRequest) args[1]);
                    case "resolveArtifacts":
                        return resolveArtifacts((Collection<ArtifactRequest>) args[1]);
                    default:
                        throw new UnsupportedOperationException(method.toString());
                }
            });

        new TurboBuilder(lifecycleModuleBuilder, repositorySystem, repositorySessionDecorators,
            PluginPhaseFilterTest.defaultLifecycles()).build(session, reactorContext,
            new ProjectBuildList(projectSegments), List.of(taskSegment), reactorBuildStatus);
        return result;
    }

    private CollectResult collectDependencies(CollectRequest collectRequest) {
        DefaultDependencyNode root;
        if (collectRequest.getRoot() == null) {
            collectedDependencies.add(collectRequest.getDependencies().stream()
                .map(dependency -> dependency.getArtifact().getArtifactId())
                .collect(Collectors.toList()));
            root = new DefaultDependencyNode((org.eclipse.aether.artifact.Artifact) null);
        } else {
            // plugin
            root = new DefaultDependencyNode(collectRequest.getRoot());
            for (String coords : transitiveDependencies.getOrDefault(
                collectRequest.getRoot().getArtifact().getArtifactId(), List.of())) {
                root.getChildren().add(node(coords));
            }
        }
        for (var dependency : collectRequest.getDependencies()) {
            var node = new DefaultDependencyNode(dependency);
            for (String coords : transitiveDependencies.getOrDefault(dependency.getArtifact().getArtifactId(),
                List.of())) {
                node.getChildren().add(node(coords));
            }
            root.getChildren().add(node);
        }
        return new CollectResult(collectRequest).setRoot(root);
    }

    private List<ArtifactResult> resolveArtifacts(Collection<ArtifactRequest> artifactRequests)
        throws InterruptedException {
        var artifactIds = artifactRequests.stream()
            .map(artifactRequest -> artifactRequest.getArtifact().getArtifactId())
            .collect(Collectors.toList());
        prefetchBatches.add(artifactIds);
        String key = String.join(",", artifactIds);
        record("prefetch:" + key);
        prefetches.getOrDefault(key, () -> {
        }).run();
        record("prefetched:" + key);
        artifactIds.forEach(artifactId -> record("resolved:" + artifactId));
        return artifactRequests.stream().map(ArtifactResult::new).collect(Collectors.toList());
    }

    private static MavenProject project(String artifactId, MavenProject... dependencies) {
        var project = new MavenProject();
        project.setGroupId("com.example");
        project.setArtifactId(artifactId);
        project.setVersion("1.0");
        for (MavenProject dependency : dependencies) {
            var modelDependency = new Dependency();
            modelDependency.setGroupId(dependency.getGroupId());
            modelDependency.setArtifactId(dependency.getArtifactId());
            modelDependency.setVersion(dependency.getVersion());
            project.getModel().addDependency(modelDependency);
        }
        return project;
    }

    private static void addRemoteDependency(MavenProject project, String artifactId) {
        var modelDependency = new Dependency();
        modelDependency.setGroupId("org.example");
        modelDependency.setArtifactId(artifactId);
        modelDependency.setVersion("1.0");
        project.getModel().addDependency(modelDependency);
    }

    /**
     * @param coords "groupId:artifactId:version" with optional "@scope" suffix
     */
    private static DefaultDependencyNode node(String coords) {
        int at = coords.indexOf('@');
        String scope = at < 0 ? "compile" : coords.substring(at + 1);
        var artifact = new DefaultArtifact(at < 0 ? coords : coords.substring(0, at));
        return new DefaultDependencyNode(new org.eclipse.aether.graph.Dependency(artifact, scope));
    }

    private static void addPlugin(MavenProject project, String groupId, String artifactId, String phase) {
        if (project.getModel().getBuild() == null) {
            project.getModel().setBuild(new Build());
        }
        var plugin = new Plugin();
        plugin.setGroupId(groupId);
        plugin.setArtifactId(artifactId);
        plugin.setVersion("1.0");
        var execution = new PluginExecution();
        execution.setId("default");
        execution.setPhase(phase);
        execution.addGoal("run");
        plugin.addExecution(execution);
        project.getModel().getBuild().addPlugin(plugin);
    }

    private static MavenProject waitingProject(String artifactId, MavenProject... dependencies) {
        var project = project(artifactId, dependencies);
        project.getProperties().setProperty("turboWaitFullUpstream", "true");
        return project;
    }

    private static void signal(MavenProject project) {
        SignalingExecutorCompletionService.signal(project);
    }

    private void record(String event) {
        events.add(event);
        latch(event).countDown();
    }

    private CountDownLatch latch(String event) {
        return latches.computeIfAbsent(event, e -> new CountDownLatch(1));
    }

    private void await(String event) throws InterruptedException {
        assertTrue(latch(event).await(AWAIT_SECONDS, TimeUnit.SECONDS), () -> "Timeout waiting for " + event
            + ", events: " + events);
    }

    private void assertAbsent(String event) throws InterruptedException {
        assertFalse(latch(event).await(ABSENCE_MILLIS, TimeUnit.MILLISECONDS), () -> "Unexpected " + event
            + ", events: " + events);
    }

    private void assertOrder(String... expectedEvents) {
        var actualEvents = new ArrayList<>(events);
        int previousIndex = -1;
        for (String expectedEvent : expectedEvents) {
            int index = actualEvents.indexOf(expectedEvent);
            assertTrue(index > previousIndex, () -> "Expected order " + List.of(expectedEvents)
                + ", events: " + actualEvents);
            previousIndex = index;
        }
    }

    @FunctionalInterface
    private interface Prefetch {
        void run() throws InterruptedException;
    }

    @FunctionalInterface
    private interface ProjectBuild {
        void build(MavenProject project) throws InterruptedException;
    }
}
