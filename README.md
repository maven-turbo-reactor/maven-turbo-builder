
[![Maven Central Version](https://img.shields.io/maven-central/v/com.github.seregamorph/maven-turbo-builder?style=flat-square)](https://central.sonatype.com/artifact/com.github.seregamorph/maven-turbo-builder/overview)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

# Maven Turbo Builder

See presentation [board](https://miro.com/app/board/uXjVLYUPRas=/?share_link_id=929861907417)

This extension suggests different Maven reactor scheduler implementation via custom Builder.
By default, to build any module in a multi-module project Maven first resolves and executes all phases of upstream
dependencies. This is a fundamental behaviour which is built-in and strongly enforced because of back compatibility.
This significantly reduces possible concurrency and in a multi-core system CPU cores are loaded unevenly. To enhance
parallelism this extension does these things:
* changes the order of `*test*` phases and `*package*`, `package` is executed before `test` (not after as default)
* schedules module build of downstream dependencies when `package` phase was executed, not waiting for all phases (like
  `test`, `integration-test`, `install`, `deploy`, etc.)
* prioritizes building modules with the maximum number of the downstream dependencies to reduce the chance of
  unloaded worker threads
* optionally (opt-in via `-DturboLoadDepsAhead=true`) loads remote dependencies of modules ahead to unblock worker
  threads, so they don't wait for downloads

As a result, depending on the particular project, this boosts the build and increases CPU utilization to maximum.

See this example of three modules depending on each other: `test-utils`, `core` and `app`. While this project is
multi-module, Maven by default will build it in a single core even with `-T1C` parameter. This extension will
schedule it in a more efficient way:

<img src="doc/timelines.png" alt="Timelines" width="700"/>

The phases are now reordered:

<img src="doc/phases_reordered.png" alt="Timelines" width="700"/>

You can check the order of phases with Turbo builder enabled:
```shell
mvn org.codehaus.mojo:buildplan-maven-plugin:list -b turbo
```
the `package` phase now goes before `test-compile` and `test`:
```
-----------------------------------------------------------------------------------------------------------
PHASE                  | PLUGIN                        | VERSION | GOAL          | EXECUTION ID            
-----------------------------------------------------------------------------------------------------------
validate               | maven-enforcer-plugin         | 3.5.0   | enforce       | enforce-bytecode-version
validate               | maven-enforcer-plugin         | 3.5.0   | enforce       | enforce-maven-version   
validate               | maven-enforcer-plugin         | 3.5.0   | enforce       | enforce-java-version    
initialize             | jacoco-maven-plugin           | 0.8.13  | prepare-agent | jacoco-agent            
process-sources        | spotless-maven-plugin         | 2.44.3  | apply         | default                 
generate-resources     | maven-remote-resources-plugin | 3.3.0   | process       | process-resource-bundles
process-resources      | maven-resources-plugin        | 3.3.1   | resources     | default-resources       
compile                | maven-compiler-plugin         | 3.14.0  | compile       | default-compile         
package                | maven-jar-plugin              | 3.4.2   | jar           | default-jar             
process-test-resources | maven-resources-plugin        | 3.3.1   | testResources | default-testResources   
test-compile           | maven-compiler-plugin         | 3.14.0  | testCompile   | default-testCompile     
test                   | maven-surefire-plugin         | 3.5.2   | test          | default-test            
process-test-classes   | animal-sniffer-maven-plugin   | 1.24    | check         | signature-check         
install                | maven-install-plugin          | 3.1.4   | install       | default-install         
deploy                 | maven-deploy-plugin           | 3.1.4   | deploy        | default-deploy          
```

To set up the extension add to `.mvn/extensions.xml` in the root of the project
```xml
<extensions>
    <extension>
        <!-- https://github.com/maven-turbo-reactor/maven-turbo-builder -->
        <groupId>com.github.seregamorph</groupId>
        <artifactId>maven-turbo-builder</artifactId>
        <version>1.7</version>
    </extension>
</extensions>
```

To run build with custom Builder:
```shell
mvn clean verify -b turbo -T1C
```
To enable this extension by default, add line to `.mvn/maven.config` under root of your project:
```
-bturbo
-T1C
```
Note, that for many setups, e.g. Apple MacBook Pro, `-T0.5C` can be more efficient and faster than `-T1C` (as only half
of the CPU cores are powerful).

Also note, that `mvnd` (Maven Daemon) has an [issue](https://github.com/apache/maven-mvnd/issues/1439) with processing mentioned `.mvn/maven.config` parameters. To use
the Turbo builder with `mvnd`, use CLI parameter `-Dmvnd.builder=turbo`, e.g.
```shell
mvnd clean verify -Dmvnd.builder=turbo
```

To adjust the scheduling of a module, set these properties in the `<properties>` section of the module `pom.xml`
(a `-D` parameter with the same name applies to all modules):
* `skipTurboSignal`: when `true`, the downstream dependencies of this module start only after all phases of this module
  are completed
* `turboWaitFullUpstream`: when `true`, this module starts only after all phases of all its upstream dependencies
  (transitive dependencies too) are completed. The other modules keep the turbo scheduling. Use it for a module that
  reads files that the upstream modules write after the `package` phase. For example, `jacoco:report-aggregate` reads
  the `jacoco.exec` file that the tests of each upstream module write, so set it in the module that makes the
  aggregated coverage report:
```xml
<properties>
    <turboWaitFullUpstream>true</turboWaitFullUpstream>
</properties>
```

To load the remote dependencies of the modules ahead, pass `-DturboLoadDepsAhead=true` (or add it to
`.mvn/maven.config`). By default, Maven resolves the dependencies of a module only when the module starts building.
With this option, a background thread pool walks the module dependency graph on its own, independently of the
build: it starts with the modules that have no upstream modules, and once a module's remote (non-reactor)
dependencies are downloaded to the local repository, it moves on to the modules whose upstream modules are all done.
The build plugins executed in the build (bound to the executed lifecycle phases, e.g. up to `install` for
`mvn clean install`) are prefetched too, each one once.
So the downloads usually run well ahead of the build. Reactor modules are never resolved ahead. The pool size is 1
by default, set `-DturboLoadDepsAheadThreads=N` to change it. Prefetching stops as soon as the build fails. This is
best-effort: if prefetching fails, the error is only logged at debug level, and the regular dependency resolution of
the module reports it as usual.

Example adoption:
* [Maven Surefire, in combination with Maven Surefire Cached extension](https://github.com/seregamorph/maven-surefire/pull/2) (20% faster build + cache complementary)
* [Maven Surefire, in combination with Develocity Extension](https://github.com/seregamorph/maven-surefire/pull/1) (20% faster build + cache complementary)

Compatibility:
* this extension can be used with [Maven Surefire Cached Extension](https://github.com/seregamorph/maven-surefire-cached)
* this extension can be used with [Apache Maven Build Cache Extension](https://maven.apache.org/extensions/maven-build-cache-extension/)
* this extension can be used with [Develocity Maven Extension](https://gradle.com/help/maven-extension/)
* this extension can be used with [Dynamic Test Distribution for Maven](https://github.com/seregamorph/test-distribution)
* IDEA can work in "delegate to Maven" build and run tests
* extension supports `-am` (`--also-make`) and `-rf` (`--resume-from`) build flags

Supported versions:
* `Java` 8+
* `Maven` 3.6.x-3.10.x, 4.0.x (now RC)
* all standard plugins like `maven-surefire-plugin`, `maven-failsafe-plugin` and other
* plugins like Jacoco are also supported, but potentially may require to change the goal execution phase

Real project optimization example (timelines created via the [maven-timeline-extension](https://github.com/maven-turbo-reactor/maven-timeline-extension)):

<img src="doc/timelines_compared.png" alt="Timelines" width="752"/>

[//]: # (https://lists.apache.org/thread.html/5mnpsmpjpntbp5f556tgzwyyjgx1jkfj)
This project also [inspired](https://www.mail-archive.com/dev@maven.apache.org/msg138807.html) the Maven 4 new 
`concurrent` builder [optimization](https://github.com/apache/maven/pull/14193) of the critical path.

Join discussion:
* discussed in the [Maven Developer Mailing List](https://lists.apache.org/thread/m8yd6zk3pb2k1ptyy5fs97mykzlzof3w)
* share your experience and submit [issue](https://github.com/maven-turbo-reactor/maven-turbo-builder/issues)
* Reddit [r/java post](https://www.reddit.com/r/java/comments/1wxfdju/i_wrote_own_efficient_maven_scheduler_to_build/)
