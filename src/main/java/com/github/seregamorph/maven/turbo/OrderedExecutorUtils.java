package com.github.seregamorph.maven.turbo;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.maven.execution.ProjectDependencyGraph;
import org.apache.maven.project.MavenProject;

/**
 * @author Sergey Chernov
 */
final class OrderedExecutorUtils {

    /**
     * Fixed thread pool executing the queued tasks in the order of their priority (lower first). Tasks must be
     * submitted only as {@link OrderedCallable} via {@link java.util.concurrent.ExecutorService#submit(Callable)}.
     */
    static ThreadPoolExecutor newFixedOrderedThreadPool(int nThreads, ThreadFactory threadFactory) {
        return new ThreadPoolExecutor(nThreads, nThreads, 0L, TimeUnit.MILLISECONDS,
            new PriorityBlockingQueue<>(), threadFactory) {
            @Override
            protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                return new OrderedFutureTask<>((OrderedCallable<T>) callable);
            }
        };
    }

    /**
     * Order of the project task: projects with the longer critical path (the longest chain of downstream
     * dependencies) go first. A project without downstream projects has order 0.
     */
    static int getProjectOrder(ProjectDependencyGraph projectDependencyGraph, MavenProject project) {
        // negate depth for descending order
        return -getDownstreamDepth(projectDependencyGraph, project, new HashMap<>());
    }

    private static int getDownstreamDepth(
        ProjectDependencyGraph projectDependencyGraph,
        MavenProject project,
        Map<MavenProject, Integer> depths
    ) {
        // memoized, otherwise the number of visited paths can grow exponentially
        Integer cached = depths.get(project);
        if (cached != null) {
            return cached;
        }
        int depth = 0;
        for (MavenProject downstream : projectDependencyGraph.getDownstreamProjects(project, false)) {
            depth = Math.max(depth, 1 + getDownstreamDepth(projectDependencyGraph, downstream, depths));
        }
        depths.put(project, depth);
        return depth;
    }

    private OrderedExecutorUtils() {
    }
}
