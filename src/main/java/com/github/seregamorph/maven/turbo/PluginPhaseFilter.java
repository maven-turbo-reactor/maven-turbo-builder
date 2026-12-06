package com.github.seregamorph.maven.turbo;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.maven.lifecycle.DefaultLifecycles;
import org.apache.maven.lifecycle.Lifecycle;
import org.apache.maven.lifecycle.internal.LifecycleTask;
import org.apache.maven.lifecycle.internal.TaskSegment;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;

/**
 * Tells which build plugins are going to be executed in a task segment (approximately, without calculating the
 * execution plan, which requires the plugin descriptors). A plugin is executed if it has an execution bound to one of
 * the lifecycle phases executed in the segment, e.g. up to "install" for "mvn clean install". Executions without
 * a phase (bound to the default phase of the goal) are considered executed.
 *
 * @author Sergey Chernov
 */
final class PluginPhaseFilter {

    // phases executed in the segment, null if unknown (all plugins with executions are considered executed)
    /*@Nullable*/
    private final Set<String> executedPhases;

    private PluginPhaseFilter(/*@Nullable*/ Set<String> executedPhases) {
        this.executedPhases = executedPhases;
    }

    static PluginPhaseFilter of(DefaultLifecycles defaultLifecycles, TaskSegment taskSegment) {
        Set<String> executedPhases = new HashSet<>();
        // TaskSegment.getTasks() returns List<Object> in Maven 3 and List<Task> in Maven 4
        for (Object task : taskSegment.getTasks()) {
            if (task instanceof LifecycleTask) {
                // the lifecycle phase in both Maven 3 and Maven 4
                String phase = task.toString();
                List<String> lifecyclePhases = findLifecyclePhases(defaultLifecycles, phase);
                if (lifecyclePhases == null) {
                    // unknown phase, don't filter
                    return new PluginPhaseFilter(null);
                }
                executedPhases.addAll(lifecyclePhases.subList(0, lifecyclePhases.indexOf(phase) + 1));
            }
        }
        return new PluginPhaseFilter(executedPhases);
    }

    /*@Nullable*/
    private static List<String> findLifecyclePhases(DefaultLifecycles defaultLifecycles, String phase) {
        for (Lifecycle lifecycle : defaultLifecycles.getLifeCycles()) {
            List<String> phases = lifecycle.getPhases();
            if (phases != null && phases.contains(phase)) {
                return phases;
            }
        }
        return null;
    }

    boolean isExecuted(Plugin plugin) {
        for (PluginExecution execution : plugin.getExecutions()) {
            if (isExecuted(execution.getPhase())) {
                return true;
            }
        }
        return false;
    }

    private boolean isExecuted(/*@Nullable*/ String phase) {
        if (phase == null || phase.isEmpty()) {
            return true;
        }
        if (executedPhases == null) {
            return !"none".equals(phase);
        }
        // Maven 4 "before:" and "after:" phases
        int colon = phase.indexOf(':');
        return executedPhases.contains(colon < 0 ? phase : phase.substring(colon + 1));
    }
}
