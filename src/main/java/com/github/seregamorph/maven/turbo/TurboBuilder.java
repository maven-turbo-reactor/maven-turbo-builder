package com.github.seregamorph.maven.turbo;

import static com.github.seregamorph.maven.turbo.MavenPropertyUtils.getProperty;
import static com.github.seregamorph.maven.turbo.MavenPropertyUtils.isTrue;

import com.github.seregamorph.maven.turbo.SignalingExecutorCompletionService.ProjectEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.internal.BuildThreadFactory;
import org.apache.maven.lifecycle.internal.LifecycleModuleBuilder;
import org.apache.maven.lifecycle.internal.ProjectBuildList;
import org.apache.maven.lifecycle.internal.ProjectSegment;
import org.apache.maven.lifecycle.internal.ReactorBuildStatus;
import org.apache.maven.lifecycle.internal.ReactorContext;
import org.apache.maven.lifecycle.internal.TaskSegment;
import org.apache.maven.lifecycle.internal.builder.Builder;
import org.apache.maven.lifecycle.internal.builder.multithreaded.ConcurrencyDependencyGraph;
import org.apache.maven.project.MavenProject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Custom maven project builder. It's rewritten from original
 * {@link org.apache.maven.lifecycle.internal.builder.multithreaded.MultiThreadedBuilder}
 * <p>
 * Use "-b turbo" maven parameters like "mvn clean verify -b turbo" to activate. Or specify "-bturbo" in the
 * .mvn/maven.config file to use by default. Schedules downstream dependencies right after the package phase, also it's
 * coupled with {@link TurboProjectExecutionListener} reordering package and test phases.
 *
 * @author Sergey Chernov
 */
@Singleton
@Named(TurboBuilder.BUILDER_TURBO)
public class TurboBuilder implements Builder {

    private static final Logger logger = LoggerFactory.getLogger(TurboBuilder.class);

    public static final String BUILDER_TURBO = "turbo";

    private final LifecycleModuleBuilder lifecycleModuleBuilder;

    @Inject
    public TurboBuilder(
        LifecycleModuleBuilder lifecycleModuleBuilder
    ) {
        this.lifecycleModuleBuilder = lifecycleModuleBuilder;
    }

    static boolean isTurboBuilder(MavenSession session) {
        String builderId = session.getRequest().getBuilderId();
        return BUILDER_TURBO.equals(builderId);
    }

    @Override
    public void build(
        MavenSession session,
        ReactorContext reactorContext,
        ProjectBuildList projectBuilds,
        List<TaskSegment> taskSegments,
        ReactorBuildStatus reactorBuildStatus
    ) throws InterruptedException {
        logger.info("Turbo builder: package and test phases are reordered 🏎");
        buildImpl(session, reactorContext, projectBuilds, taskSegments);
    }

    private void buildImpl(
        MavenSession session,
        ReactorContext reactorContext,
        ProjectBuildList projectBuilds,
        List<TaskSegment> taskSegments
    ) throws InterruptedException {
        int nThreads = Math.min(
            session.getRequest().getDegreeOfConcurrency(),
            session.getProjects().size());
        logger.info("TurboBuilder will use {} threads to build {} modules", nThreads, session.getProjects().size());
        boolean parallel = nThreads > 1;
        // Propagate the parallel flag to the root session and all of the cloned sessions in each project segment
        session.setParallel(parallel);
        for (ProjectSegment segment : projectBuilds) {
            segment.getSession().setParallel(parallel);
        }
        // executor supporting task ordering, prioritize building modules that have more downstream dependencies
        ExecutorService executor = new ThreadPoolExecutor(nThreads, nThreads, 0L, TimeUnit.MILLISECONDS,
            new PriorityBlockingQueue<>(), new BuildThreadFactory()) {
            @Override
            protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                return new OrderedFutureTask<>((OrderedCallable<T>) callable);
            }
        };
        SignalingExecutorCompletionService service = new SignalingExecutorCompletionService(executor);

        for (TaskSegment taskSegment : taskSegments) {
            ProjectBuildList segmentProjectBuilds = projectBuilds.getByTaskSegment(taskSegment);
            Map<MavenProject, ProjectSegment> projectBuildMap = projectBuilds.selectSegment(taskSegment);
            try {
                ConcurrencyDependencyGraph buildGraph =
                    new ConcurrencyDependencyGraph(segmentProjectBuilds, session.getProjectDependencyGraph());
                multiThreadedProjectTaskSegmentBuild(
                    buildGraph, reactorContext, session, service, taskSegment, projectBuildMap);
                if (reactorContext.getReactorBuildStatus().isHalted()) {
                    break;
                }
            } catch (Exception e) {
                session.getResult().addException(e);
                break;
            }
        }

        executor.shutdown();
        executor.awaitTermination(Long.MAX_VALUE, TimeUnit.MILLISECONDS);
    }

    private void multiThreadedProjectTaskSegmentBuild(
        ConcurrencyDependencyGraph buildGraph,
        ReactorContext reactorContext,
        MavenSession rootSession,
        SignalingExecutorCompletionService service,
        TaskSegment taskSegment,
        Map<MavenProject, ProjectSegment> projectBuildList
    ) {
        // gather artifactIds which are not unique so that the respective thread names can be extended with the groupId
        Set<String> duplicateArtifactIds = gatherDuplicateArtifactIds(projectBuildList.keySet());

        // collect all submitted tasks to join them at the end
        List<Future<MavenProject>> tasks = new ArrayList<>();
        // schedule independent projects
        for (MavenProject mavenProject : buildGraph.getRootSchedulableBuilds()) {
            ProjectSegment projectSegment = projectBuildList.get(mavenProject);
            logger.debug("Scheduling: {}", projectSegment.getProject());
            Callable<MavenProject> cb = createBuildCallable(
                rootSession, projectSegment, reactorContext, taskSegment, duplicateArtifactIds);
            List<MavenProject> downstreamDependencies = rootSession.getProjectDependencyGraph()
                .getDownstreamProjects(mavenProject, false);
            // negate size for descending order
            tasks.add(service.submit(-downstreamDependencies.size(), cb));
        }

        Set<MavenProject> completedProjects = new HashSet<>();
        // turboWaitFullUpstream projects, which wait until all upstream dependencies (incl. transitive) are completed
        Map<MavenProject, List<MavenProject>> waitingProjects = new LinkedHashMap<>();
        // for each signaled or completed project
        while (completedProjects.size() < buildGraph.getNumberOfBuilds()) {
            try {
                ProjectEvent event = service.takeEvent();
                if (reactorContext.getReactorBuildStatus().isHalted()) {
                    return;
                }

                List<MavenProject> newItemsThatCanBeBuilt = new ArrayList<>();
                if (event.isCompleted()) {
                    completedProjects.add(event.getProject());
                } else if (buildGraph.getNumberOfBuilds() > 1) {
                    // MNG-6170: Only schedule other modules from reactor if we have more modules to build than one.
                    for (MavenProject mavenProject : buildGraph.markAsFinished(event.getProject())) {
                        if (isWaitFullUpstream(rootSession, mavenProject)) {
                            logger.debug("Waiting for full completion of upstream dependencies: {}", mavenProject);
                            waitingProjects.put(mavenProject, rootSession.getProjectDependencyGraph()
                                .getUpstreamProjects(mavenProject, true));
                        } else {
                            newItemsThatCanBeBuilt.add(mavenProject);
                        }
                    }
                }
                Iterator<Map.Entry<MavenProject, List<MavenProject>>> waiting = waitingProjects.entrySet().iterator();
                while (waiting.hasNext()) {
                    Map.Entry<MavenProject, List<MavenProject>> entry = waiting.next();
                    if (completedProjects.containsAll(entry.getValue())) {
                        newItemsThatCanBeBuilt.add(entry.getKey());
                        waiting.remove();
                    }
                }

                for (MavenProject mavenProject : newItemsThatCanBeBuilt) {
                    ProjectSegment scheduledDependent = projectBuildList.get(mavenProject);
                    logger.debug("Scheduling: {}", scheduledDependent);
                    Callable<MavenProject> cb = createBuildCallable(
                        rootSession,
                        scheduledDependent,
                        reactorContext,
                        taskSegment,
                        duplicateArtifactIds);
                    List<MavenProject> downstreamDependencies = rootSession.getProjectDependencyGraph()
                        .getDownstreamProjects(mavenProject, false);
                    tasks.add(service.submit(-downstreamDependencies.size(), cb));
                }
            } catch (InterruptedException | ExecutionException e) {
                rootSession.getResult().addException(e);
                return;
            }
        }

        for (Future<MavenProject> task : tasks) {
            try {
                task.get();
            } catch (InterruptedException | ExecutionException e) {
                rootSession.getResult().addException(e);
                return;
            }
        }
    }

    private Callable<MavenProject> createBuildCallable(
        MavenSession rootSession,
        ProjectSegment projectBuild,
        ReactorContext reactorContext,
        TaskSegment taskSegment,
        Set<String> duplicateArtifactIds
    ) {
        return () -> {
            final Thread currentThread = Thread.currentThread();
            final String originalThreadName = currentThread.getName();
            final MavenProject project = projectBuild.getProject();

            final String threadNameSuffix = duplicateArtifactIds.contains(project.getArtifactId())
                ? project.getGroupId() + ":" + project.getArtifactId()
                : project.getArtifactId();
            currentThread.setName("mvn-turbo-builder-" + threadNameSuffix);

            try {
                CurrentProjectExecution.doWithCurrentProject(projectBuild.getSession(), project, () ->
                    lifecycleModuleBuilder.buildProject(projectBuild.getSession(), rootSession, reactorContext,
                            project, taskSegment));

                return projectBuild.getProject();
            } finally {
                currentThread.setName(originalThreadName);
            }
        };
    }

    private static boolean isWaitFullUpstream(MavenSession session, MavenProject project) {
        // Opt-in for projects that read results of upstream phases after "package" (like jacoco.exec files written by
        // tests): schedule them only after all upstream dependencies are fully built, like the default Maven builder.
        return isTrue(getProperty(session, project, "turboWaitFullUpstream"));
    }

    private static Set<String> gatherDuplicateArtifactIds(Set<MavenProject> projects) {
        Set<String> artifactIds = new HashSet<>(projects.size());
        Set<String> duplicateArtifactIds = new HashSet<>();
        for (MavenProject project : projects) {
            if (!artifactIds.add(project.getArtifactId())) {
                duplicateArtifactIds.add(project.getArtifactId());
            }
        }
        return duplicateArtifactIds;
    }
}
