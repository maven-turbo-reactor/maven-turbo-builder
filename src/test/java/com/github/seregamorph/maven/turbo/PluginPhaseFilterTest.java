package com.github.seregamorph.maven.turbo;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.apache.maven.lifecycle.DefaultLifecycles;
import org.apache.maven.lifecycle.Lifecycle;
import org.apache.maven.lifecycle.internal.GoalTask;
import org.apache.maven.lifecycle.internal.LifecycleTask;
import org.apache.maven.lifecycle.internal.TaskSegment;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.junit.jupiter.api.Test;

class PluginPhaseFilterTest {

    static DefaultLifecycles defaultLifecycles() {
        return new DefaultLifecycles(Map.of(
            "clean", new Lifecycle("clean", List.of("pre-clean", "clean", "post-clean"), Map.of()),
            "default", new Lifecycle("default",
                List.of("validate", "compile", "test", "package", "install", "deploy"), Map.of())
        ), null);
    }

    @Test
    public void shouldIncludePluginsBoundToExecutedPhases() {
        var filter = PluginPhaseFilter.of(defaultLifecycles(),
            new TaskSegment(false, new LifecycleTask("clean"), new LifecycleTask("install")));

        assertTrue(filter.isExecuted(plugin("clean")));
        assertTrue(filter.isExecuted(plugin("compile")));
        assertTrue(filter.isExecuted(plugin("install")));
        assertTrue(filter.isExecuted(plugin("after:install")), "Maven 4 phase");
        assertTrue(filter.isExecuted(plugin("deploy", "compile")), "one of the executions is executed");
        assertTrue(filter.isExecuted(plugin((String) null)), "default phase of the goal");

        assertFalse(filter.isExecuted(plugin("deploy")));
        assertFalse(filter.isExecuted(plugin("post-clean")));
        assertFalse(filter.isExecuted(plugin("none")));
        assertFalse(filter.isExecuted(plugin()), "no executions");
    }

    @Test
    public void shouldIncludeOnlyPluginsWithoutPhaseForGoalTasks() {
        var filter = PluginPhaseFilter.of(defaultLifecycles(),
            new TaskSegment(true, new GoalTask("dependency:tree")));

        assertTrue(filter.isExecuted(plugin((String) null)));
        assertFalse(filter.isExecuted(plugin("compile")));
    }

    @Test
    public void shouldNotFilterUnknownPhases() {
        var filter = PluginPhaseFilter.of(defaultLifecycles(),
            new TaskSegment(false, new LifecycleTask("custom-phase")));

        assertTrue(filter.isExecuted(plugin("deploy")));
        assertTrue(filter.isExecuted(plugin((String) null)));
        assertFalse(filter.isExecuted(plugin("none")));
        assertFalse(filter.isExecuted(plugin()), "no executions");
    }

    private static Plugin plugin(String... phases) {
        var plugin = new Plugin();
        plugin.setGroupId("org.example");
        plugin.setArtifactId("example-maven-plugin");
        plugin.setVersion("1.0");
        for (String phase : phases) {
            var execution = new PluginExecution();
            execution.setId("execution-" + phase);
            execution.setPhase(phase);
            execution.addGoal("run");
            plugin.addExecution(execution);
        }
        return plugin;
    }
}
