package com.github.seregamorph.maven.turbo;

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
     * Order of the project task: projects with more downstream dependencies (including transitive) go first.
     */
    static int getProjectOrder(ProjectDependencyGraph projectDependencyGraph, MavenProject project) {
        // negate size for descending order
        return -projectDependencyGraph.getDownstreamProjects(project, true).size();
    }

    private OrderedExecutorUtils() {
    }
}
