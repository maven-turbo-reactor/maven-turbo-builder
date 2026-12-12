package com.github.seregamorph.maven.turbo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.MojoExecutionEvent;
import org.apache.maven.execution.ProjectExecutionEvent;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.plugin.DefaultMojosExecutionStrategy;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionRunner;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;

/**
 * @author Sergey Chernov
 */
@SuppressWarnings("CodeBlock2Expr")
class TurboMojosExecutionStrategyMaven3Test {

    private static final List<String> MAVEN3_DEFAULT_LIFECYCLE_PHASES = List.of(
        "validate",
        "initialize",
        "generate-sources",
        "process-sources",
        "generate-resources",
        "process-resources",
        "compile",
        "process-classes",
        "generate-test-sources",
        "process-test-sources",
        "generate-test-resources",
        "process-test-resources",
        "test-compile",
        "process-test-classes",
        "test",
        "prepare-package",
        "package",
        "pre-integration-test",
        "integration-test",
        "post-integration-test",
        "verify",
        "install",
        "deploy"
    );

    @Test
    public void shouldReorderAndSignalFullPhasesNoTestJarSupported() throws LifecycleExecutionException {
        var expectedEvents = List.of(
            "exec:validate",
            "exec:initialize",
            "exec:generate-sources",
            "exec:process-sources",
            "exec:generate-resources",
            "exec:process-resources",
            "exec:compile",
            "exec:process-classes",
            "exec:prepare-package",
            "exec:package",
            "signal",
            "exec:generate-test-sources",
            "exec:process-test-sources",
            "exec:generate-test-resources",
            "exec:process-test-resources",
            "exec:test-compile",
            "exec:process-test-classes",
            "exec:test",
            "exec:pre-integration-test",
            "exec:integration-test",
            "exec:post-integration-test",
            "exec:verify",
            "exec:install",
            "exec:deploy"
        );
        shouldReorderAndSignalImpl(false, MAVEN3_DEFAULT_LIFECYCLE_PHASES, expectedEvents);
    }

    @Test
    public void shouldReorderAndSignalFullPhasesTestJarSupported() throws LifecycleExecutionException {
        var expectedEvents = List.of(
            "exec:validate",
            "exec:initialize",
            "exec:generate-sources",
            "exec:process-sources",
            "exec:generate-resources",
            "exec:process-resources",
            "exec:compile",
            "exec:process-classes",
            "exec:generate-test-sources",
            "exec:process-test-sources",
            "exec:generate-test-resources",
            "exec:process-test-resources",
            "exec:test-compile",
            "exec:process-test-classes",
            "exec:prepare-package",
            "exec:package",
            "signal",
            "exec:test",
            "exec:pre-integration-test",
            "exec:integration-test",
            "exec:post-integration-test",
            "exec:verify",
            "exec:install",
            "exec:deploy"
        );
        shouldReorderAndSignalImpl(true, MAVEN3_DEFAULT_LIFECYCLE_PHASES, expectedEvents);
    }

    @Test
    public void shouldReorderAndSignalSubsetPhasesNoTestJarSupported() throws LifecycleExecutionException {
        List<String> phases = List.of(
            "validate",
            "initialize",
            "generate-sources",
            "process-sources",
            "generate-resources",
            "process-resources",
            "compile",
            "process-classes",

            "generate-test-sources",
            "process-test-sources",
            "generate-test-resources",
            "process-test-resources",
            "test-compile",
            "process-test-classes",
            "test"
        );
        var expectedEvents = List.of(
            "exec:validate",
            "exec:initialize",
            "exec:generate-sources",
            "exec:process-sources",
            "exec:generate-resources",
            "exec:process-resources",
            "exec:compile",
            "exec:process-classes",
            "signal",
            "exec:generate-test-sources",
            "exec:process-test-sources",
            "exec:generate-test-resources",
            "exec:process-test-resources",
            "exec:test-compile",
            "exec:process-test-classes",
            "exec:test"
        );

        shouldReorderAndSignalImpl(false, phases, expectedEvents);
    }

    @Test
    public void shouldNotReorderCommandLineGoal() throws LifecycleExecutionException {
        var phases = List.of("compile", "test", "package", "verify");
        var expectedEvents = List.of(
            "exec:compile",
            "exec:package",
            "signal",
            "exec:test",
            "exec:verify",
            "exec:command-line"
        );
        shouldReorderAndSignalImpl(false, phases, "package", expectedEvents);
    }

    @Test
    public void shouldSignalAfterCommandLinePackageGoalIfNoPackagePhase() throws LifecycleExecutionException {
        var phases = List.of("compile", "test");
        var expectedEvents = List.of(
            "exec:compile",
            "exec:test",
            "exec:command-line",
            "signal"
        );
        shouldReorderAndSignalImpl(false, phases, "package", expectedEvents);
    }

    private static void shouldReorderAndSignalImpl(
        boolean hasTestJar,
        List<String> phases,
        List<String> expectedEvents
    ) throws LifecycleExecutionException {
        shouldReorderAndSignalImpl(hasTestJar, phases, null, expectedEvents);
    }

    private static void shouldReorderAndSignalImpl(
        boolean hasTestJar,
        List<String> phases,
        /*@Nullable*/ String commandLineGoalDefaultPhase,
        List<String> expectedEvents
    ) throws LifecycleExecutionException {
        var executionPlan = phases.stream()
            .map(phase -> {
                var mojoDescriptor = new MojoDescriptor();
                var pluginDescriptor = new PluginDescriptor();
                mojoDescriptor.setPluginDescriptor(pluginDescriptor);
                if (hasTestJar && "package".equals(phase)) {
                    pluginDescriptor.setGroupId("org.apache.maven.plugins");
                    pluginDescriptor.setArtifactId("maven-jar-plugin");
                    mojoDescriptor.setGoal("test-jar");
                }
                var execution = new MojoExecution(mojoDescriptor);
                execution.setLifecyclePhase(phase);
                return execution;
            })
            .collect(Collectors.toList());
        if (commandLineGoalDefaultPhase != null) {
            // goals from the command line have no lifecycle phase, only the default phase of the mojo
            var mojoDescriptor = new MojoDescriptor();
            mojoDescriptor.setPluginDescriptor(new PluginDescriptor());
            mojoDescriptor.setPhase(commandLineGoalDefaultPhase);
            executionPlan.add(new MojoExecution(mojoDescriptor));
        }

        var request = new DefaultMavenExecutionRequest();
        var session = new MavenSession(null, null, request, null);
        var project = new MavenProject();
        session.setCurrentProject(project);

        var strategy = new DefaultMojosExecutionStrategy();
        var eventsList = new ArrayList<String>();
        var turboProjectExecutionListener = new TurboProjectExecutionListener();
        var turboMojoExecutionListener = new TurboMojoExecutionListener();
        var mojoRunner = new MojoExecutionRunner() {
            @Override
            public void run(MojoExecution execution) {
                turboMojoExecutionListener.beforeMojoExecution(new MojoExecutionEvent(session, project, execution, null));
                String phase = execution.getLifecyclePhase();
                eventsList.add("exec:" + (phase == null ? "command-line" : phase));
                turboMojoExecutionListener.afterMojoExecutionSuccess(new MojoExecutionEvent(session, project, execution, null));
            }
        };

        CurrentProjectExecution.doWithCurrentProject(session, project, () -> {
            turboProjectExecutionListener.beforeProjectLifecycleExecution(
                new ProjectExecutionEvent(session, project, executionPlan));
            SignalingExecutorCompletionService.currentSignaler.set(p -> {
                eventsList.add("signal");
            });
            try {
                strategy.execute(executionPlan, session, mojoRunner);
            } catch (LifecycleExecutionException e) {
                throw new RuntimeException(e);
            } finally {
                SignalingExecutorCompletionService.currentSignaler.remove();
            }
        });

        assertEquals(expectedEvents, eventsList);
    }
}
