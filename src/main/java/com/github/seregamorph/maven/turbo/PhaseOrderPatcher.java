package com.github.seregamorph.maven.turbo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.apache.maven.plugin.MojoExecution;

/**
 * @author Sergey Chernov
 */
class PhaseOrderPatcher {
/*
    If test-jar is not supported:
    original phases of the default lifecycle [
        "validate",
        "initialize",
        "generate-sources",
        "process-sources",
        "generate-resources",
        "process-resources",
        "compile",
        "process-classes",

     |==>
     |  "generate-test-sources",
     |  "process-test-sources",
     |  "generate-test-resources",
     |  "process-test-resources",
     |  "test-compile",
     |  "process-test-classes",
     |  "test",
     |
     |  // moved before "*test*" phases
     |= "prepare-package",
     |= "package",

        "pre-integration-test",
        "integration-test",
        "post-integration-test",
        "verify",
        "install",
        "deploy"
    ]

    If test-jar is supported
    original phases of the default lifecycle [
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
     |==>
     |  "test",
     |
     |  // moved before "test" phase
     |= "prepare-package",
     |= "package",

        "pre-integration-test",
        "integration-test",
        "post-integration-test",
        "verify",
        "install",
        "deploy"
    ]
*/

    /**
     * Reorders the mojo executions of a project according to the configuration
     */
    static void reorderMojoExecutions(TurboBuilderConfig config, List<MojoExecution> mojoExecutions) {
        boolean compileTestsBeforePackage = config.isTurboTestCompile()
            || TestJarSupport.hasTestJar(mojoExecutions);
        // Only the lifecycle phase matters here, not the default phase of the mojo: goals from the command line have no
        // lifecycle phase and should be executed in the order specified by the user.
        reorderPhases(compileTestsBeforePackage, mojoExecutions,
            mojoExecution -> Objects.toString(mojoExecution.getLifecyclePhase(), "none"));
    }

    /**
     * Reorders the List of MojoExecution
     *
     * @return the original list before reordering
     */
    static <T> List<String> reorderPhases(
        boolean compileTestsBeforePackage,
        List<T> phaseItems,
        Function<T, String> phaseExtractor
    ) {
        int lastPackageItem = -1;
        List<T> packageItems = new ArrayList<>();
        List<String> originalPhases = new ArrayList<>();
        int firstTestItemIndex = -1;
        for (int i = 0; i < phaseItems.size(); i++) {
            T lifecycleItem = phaseItems.get(i);
            String lifecyclePhase = phaseExtractor.apply(lifecycleItem);
            originalPhases.add(lifecyclePhase);
            if (firstTestItemIndex < 0
                && (compileTestsBeforePackage ? isTest(lifecyclePhase) : isAnyTest(lifecyclePhase))) {
                firstTestItemIndex = i;
            }
            if (isAnyPackage(lifecyclePhase)) {
                packageItems.add(lifecycleItem);
                lastPackageItem = i;
            }
        }
        // the list of MojoExecution may miss package items
        if (firstTestItemIndex > -1 && firstTestItemIndex < lastPackageItem) {
            phaseItems.removeAll(packageItems);
            phaseItems.addAll(firstTestItemIndex, packageItems);
        }
        return originalPhases;
    }

    static boolean isAnyPackage(String phase) {
        // maven 3: "prepare-package"
        // maven 3 and 4: "package"
        // maven 4: "before:package", "after:package"
        return Arrays.asList("prepare-package", "package", "before:package", "after:package")
            .contains(phase);
    }

    private static boolean isTest(String phase) {
        // maven 3 and 4: "test"
        // maven 4: "before:test", "after:test"
        return Arrays.asList("before:test", "test", "after:test").contains(phase);
    }

    static boolean isAnyTest(String phase) {
        // Before Maven 4
        // "generate-test-sources", "process-test-sources", "generate-test-resources", "process-test-resources",
        // "test-compile", "process-test-classes", "test", "pre-integration-test", "integration-test",
        // "post-integration-test"
        // Since Maven 4 also:
        // "before:test-sources",
        // "test-sources",
        // "after:test-sources",
        // "before:test-resources",
        // "test-resources",
        // "after:test-resources",
        // "before:test-compile",
        // "after:test-compile",
        // "before:test"
        // "after:test"
        return "test".equals(phase)
            || phase.contains(":test") // since maven 4
            || phase.contains("-test-")
            || phase.startsWith("test-")
            || phase.endsWith("-test");
    }

    private PhaseOrderPatcher() {
    }
}
