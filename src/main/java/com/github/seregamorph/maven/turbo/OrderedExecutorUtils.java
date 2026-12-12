package com.github.seregamorph.maven.turbo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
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
     * Order of the project task: projects with more direct downstream dependencies go first.
     */
    static int getProjectOrder(ProjectDependencyGraph projectDependencyGraph, MavenProject project) {
        // negate size for descending order
        return -projectDependencyGraph.getDownstreamProjects(project, true).size();
    }

    /**
     * Sort projects to be submitted at once by their priority. The queue of the pool cannot do it: a task goes to an
     * idle (or not yet started) thread directly, in the order of submission.
     */
    static List<MavenProject> sortByProjectOrder(
        ProjectDependencyGraph projectDependencyGraph,
        List<MavenProject> projects
    ) {
        List<MavenProject> sortedProjects = new ArrayList<>(projects);
        sortedProjects.sort(Comparator.comparingInt(project -> getProjectOrder(projectDependencyGraph, project)));
        return sortedProjects;
    }

    private OrderedExecutorUtils() {
    }
}
