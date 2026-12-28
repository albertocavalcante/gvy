// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import org.gradle.process.CommandLineArgumentProvider
import java.util.UUID

plugins {
    id("gvy.kotlin-library")
    alias(libs.plugins.kotlin.serialization)
    groovy
}

tasks.withType<Test>().configureEach {
    val outcomeRoot = layout.buildDirectory.dir("test-results/$name/scenario-outcomes")
    doFirst {
        val invocationDirectory = outcomeRoot.get().asFile.resolve(UUID.randomUUID().toString())
        systemProperty("groovy.lsp.e2e.outcomeDir", invocationDirectory.absolutePath)
        logger.lifecycle("Named scenario outcomes: {}", invocationDirectory)
    }
}

// Ensure gls is evaluated so we can access its tasks
evaluationDependsOn(":gls")

// Keep harness and protocol checks outside production coverage collection.
// Root coverage reports must not trigger either task.
// Reference: https://kotlin.github.io/kotlinx-kover/gradle-plugin/#exclusion-of-test-tasks
kover {
    currentProject {
        instrumentation {
            disabledForTestTasks.add("e2eTest")
            disabledForTestTasks.add("harnessTest")
        }
    }
}

// Disable koverVerify for this module - it only contains e2e test code, no production code to cover
tasks.matching { it.name == "koverVerify" }.configureEach {
    enabled = false
}

dependencies {
    testImplementation(libs.groovy.core)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

testing {
    suites {
        register<JvmTestSuite>("e2eTest") {
            useJUnitJupiter()

            sources {
                kotlin {
                    setSrcDirs(listOf("e2e/kotlin", "lsp-client/kotlin", "shadow-e2e/kotlin"))
                }
                resources {
                    setSrcDirs(listOf("e2e/resources", "lsp-client/resources"))
                }
            }

            dependencies {
                implementation(project(":gls"))
                implementation(project(":source"))
                implementation(project(":fmt"))
                implementation(project(":jenkins"))

                implementation(libs.lsp4j)
                implementation(libs.groovy.core)
                implementation(libs.jna)
                implementation(platform(libs.jackson.bom))
                implementation(libs.jackson.dataformat.yaml)
                implementation(libs.jackson.databind)
                implementation(libs.jackson.module.kotlin)
                implementation(libs.json.path)
                implementation(libs.kotlin.coroutines.core)
                implementation(libs.kotlin.logging)
                implementation(libs.logback.classic)

                implementation(libs.kotlin.test)
                implementation(libs.junit.jupiter)
                implementation(libs.assertj.core)
                implementation(libs.kotlin.coroutines.test)
                implementation(libs.mockk)
                implementation(libs.spock.core)

                // Jackson for YAML parsing (via ScenarioParser abstraction)
                // TODO: Replace Jackson with kotlinx.serialization when official YAML support is added
                // Track: https://github.com/Kotlin/kotlinx.serialization/issues/1836

                // kotlinx.serialization-json for runtime JSON operations (multiplatform, stable)
                // This is kept separate from YAML parsing and can remain even after YAML migration
                implementation(libs.kotlin.serialization.json)
            }

            targets {
                all {
                    testTask.configure {
                        description = "Runs end-to-end LSP scenarios."
                        shouldRunAfter(tasks.test)

                        // Cached test results cannot verify the current server process or host tooling.
                        // Compile and distribution tasks still reuse their own caches.
                        outputs.upToDateWhen { false }
                        outputs.doNotCacheIf("Protocol checks require a fresh test process") { true }

                        val glsProject = project(":gls")
                        val shadowJarFileProvider =
                            glsProject.tasks
                                .named(
                                    "shadowJar",
                                ).map { it.outputs.files.singleFile }

                        val highlightCorpus =
                            rootProject.layout.projectDirectory.file(
                                "tools/perf/bench/corpus/highlighting.json",
                            )
                        inputs.file(highlightCorpus).withPathSensitivity(PathSensitivity.RELATIVE)
                        systemProperty("groovy.lsp.e2e.highlightCorpus", highlightCorpus.asFile.absolutePath)
                        val scenarioDirPath =
                            layout.projectDirectory
                                .dir("e2e/resources/scenarios")
                                .asFile.absolutePath
                        val e2eSourceSet = sourceSets.named("e2eTest")
                        val runtimeClasspath = e2eSourceSet.map { it.runtimeClasspath }

                        jvmArgumentProviders.add(
                            object : CommandLineArgumentProvider {
                                @get:InputFile
                                @get:PathSensitive(PathSensitivity.NAME_ONLY)
                                val jarFileProvider = shadowJarFileProvider

                                @get:Input
                                val scenarios = scenarioDirPath

                                @get:Input
                                val installDistBin =
                                    glsProject.layout.buildDirectory
                                        .dir("install/gls/bin/gls")
                                        .map { it.asFile.absolutePath }

                                override fun asArguments() =
                                    listOf(
                                        "-Dgroovy.lsp.e2e.execJar=${jarFileProvider.get().absolutePath}",
                                        "-Dgroovy.lsp.e2e.scenarioDir=$scenarios",
                                        "-Dgroovy.lsp.binary=${installDistBin.get()}",
                                    )
                            },
                        )

                        dependsOn(glsProject.tasks.named("shadowJar"))
                        dependsOn(glsProject.tasks.named("installDist"))

                        // E2E tests are heavy, give them more memory
                        maxHeapSize = "2G"

                        // Run sequentially by default to avoid memory exhaustion on CI runners.
                        // Each test spawns a separate LSP server JVM (~512MB-2GB each).
                        // Override via: ./gradlew e2eTest -Pe2eParallelForks=4
                        // NOTE: Uses stdio (not ports), so no port conflicts. Memory is the constraint.
                        val isCi = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
                        val runnerOs = providers.environmentVariable("RUNNER_OS").orNull
                        val parallelForks =
                            providers.gradleProperty("e2eParallelForks").orNull?.toIntOrNull()
                                ?: if (isCi) {
                                    // GitHub Actions runners: Linux and Windows have ~16GB RAM, while macOS varies—
                                    // ARM64 (M1/M-style) runners ≈7GB, Intel macOS (macos-13/macos-15-intel) ≈14GB.
                                    // Each fork uses ~1-1.5GB, so the fork counts (2 on macOS/Windows, 3 on Ubuntu) remain conservative.
                                    when (runnerOs) {
                                        "macOS" -> 2
                                        "Linux" -> 3
                                        "Windows" -> 2 // Windows runners have ~16GB
                                        else -> 1
                                    }
                                } else {
                                    // Local development: default to 1 to avoid OOM on smaller machines
                                    1
                                }
                        maxParallelForks = parallelForks

                        // JUnit bounds factories and ordinary tests; ScenarioExecutor owns each dynamic test deadline.
                        systemProperty("junit.jupiter.execution.timeout.default", "300s")
                        System.getProperty("groovy.lsp.e2e.scenarioTimeoutMs")?.let { timeout ->
                            systemProperty("groovy.lsp.e2e.scenarioTimeoutMs", timeout)
                        }
                        System.getProperty("groovy.lsp.e2e.cliOutputLimitBytes")?.let { limit ->
                            systemProperty("groovy.lsp.e2e.cliOutputLimitBytes", limit)
                        }
                        systemProperty("groovy.lsp.e2e.filter", System.getProperty("groovy.lsp.e2e.filter"))
                        systemProperty("groovy.lsp.e2e.shard", System.getProperty("groovy.lsp.e2e.shard"))
                        // Shards split only the scenario suite; the other e2e classes run once, in shard 0.
                        val shardIndex = System.getProperty("groovy.lsp.e2e.shard")?.substringBefore('/')?.trim()
                        val scenariosOnlyShard = shardIndex != null && shardIndex != "0"
                        if (scenariosOnlyShard) {
                            filter.includeTestsMatching("*.ScenarioRunnerTest")
                        }
                        // ScenarioRunnerTest is a single @TestFactory class, so maxParallelForks alone runs all
                        // scenarios sequentially in one thread. Enable intra-class JUnit concurrency for it on CI
                        // while keeping every other E2E test class strictly sequential (same_thread).
                        val scenarioConcurrency =
                            providers.gradleProperty("e2eScenarioConcurrency").orNull?.let { value ->
                                value.toIntOrNull()?.takeIf { it > 0 }
                                    ?: throw GradleException("e2eScenarioConcurrency must be a positive integer")
                            } ?: if (isCi) {
                                when (runnerOs) {
                                    "Linux" -> if (scenariosOnlyShard) 3 else 2
                                    "Windows" -> 2
                                    else -> 1
                                }
                            } else {
                                1
                            }
                        if (scenarioConcurrency > 1) {
                            systemProperty("junit.jupiter.execution.parallel.enabled", "true")
                            systemProperty("junit.jupiter.execution.parallel.mode.default", "same_thread")
                            systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "same_thread")
                            systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
                            systemProperty(
                                "junit.jupiter.execution.parallel.config.fixed.parallelism",
                                scenarioConcurrency.toString(),
                            )
                        }
                        systemProperty("groovy.lsp.e2e.updateGolden", System.getProperty("groovy.lsp.e2e.updateGolden"))
                        // Local-only: rewrites snapshot files (refused on CI and under Bazel).
                        systemProperty(
                            "groovy.lsp.e2e.updateSnapshots",
                            System.getProperty("groovy.lsp.e2e.updateSnapshots"),
                        )
                        // Lets the isolated E2E Gradle home link fixture distributions this build installed.
                        systemProperty("groovy.lsp.e2e.hostGradleUserHome", gradle.gradleUserHomeDir.absolutePath)
                        systemProperty(
                            "groovy.lsp.e2e.repoWrapperProperties",
                            rootProject.layout.projectDirectory
                                .file("gradle/wrapper/gradle-wrapper.properties")
                                .asFile.absolutePath,
                        )
                        systemProperty(
                            "groovy.lsp.e2e.goldenDir",
                            layout.projectDirectory
                                .dir("e2e/resources/golden")
                                .asFile.absolutePath,
                        )

                        systemProperty(
                            "groovy.lsp.e2e.snapshotDir",
                            layout.projectDirectory
                                .dir("e2e/resources/snapshots")
                                .asFile.absolutePath,
                        )

                        testLogging {
                            showStandardStreams = true
                            events("passed", "skipped", "failed")
                            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                            showStackTraces = true
                        }
                    }
                }
            }
        }
    }
}

val harnessSuite = testing.suites.named<JvmTestSuite>("e2eTest")

val harnessTest =
    tasks.register<Test>("harnessTest") {
        description = "Runs focused harness controls without assembling the fat server JAR or distribution."
        group = "verification"
        testClassesDirs = files(harnessSuite.map { it.sources.output.classesDirs })
        classpath = files(harnessSuite.map { it.sources.runtimeClasspath })
        systemProperty("junit.jupiter.execution.timeout.default", "300s")

        // GradleDependencyScenarioTest reads the checked-in workspace next to the scenario directory.
        inputs
            .dir(layout.projectDirectory.dir("e2e/resources/workspaces/gradle-dependency"))
            .withPathSensitivity(PathSensitivity.RELATIVE)

        // This allowlist keeps new artifact-dependent tests in the full suite until explicitly inspected.
        listOf(
            "BazelRunfilesTest",
            "RunfilesResolverTest",
            "XfailOutcomeTest",
            "ScenarioExecutorResourcesTest",
            "SessionResourcesTest",
            "ScenarioExecutionTest",
            "HarnessApplyEditTruthTest",
            "ScenarioDeadlineTest",
            "EditorTextEditsTest",
            "EditorWorkspacePlanTest",
            "ScenarioContextTest",
            "ScenarioShardTest",
            "ScenarioValidationTest",
            "StepExecutorsTest",
            "StrictWaitPredicateTest",
            "HarnessLanguageClientTest",
            "ScenarioOutcomeTest",
            "NamedObservationExecutionTest",
            "NamedObservationRecorderTest",
            "PrivateStderrCaptureTest",
            "ScenarioOutcomeJUnitTest",
            "ScenarioOutcomeReportTest",
            "SemanticTokenDecoderTest",
            "ColdRecoveryWireTest",
            "HighlightWireTest",
            "HighlightTimelineTest",
            "HighlightReportTest",
            "ColdRecoveryAssertionsTest",
            "NamedScenarioRunnerTest",
            "PackagedLaunchTest",
            "PackagedSessionFactoryTest",
            "NamedHighLevelChecksTest",
            "BoundedFailureEvidenceTest",
            "ScenarioDslTest",
            "ScenarioParserTest",
            "ScenarioSchemaTest",
            "ScenarioCatalogTest",
            "ScenarioInitializationOptionsTest",
            "InitializeCapabilitiesTest",
            "InitializeCapabilitiesDslTest",
            "InitializeCapabilitiesSchemaTest",
            "BoundedWireCaptureTest",
            "SdkResponseProjectionTest",
            "ClientRepliesParserTest",
            "ScriptedClientRepliesTest",
            "ClientProfileTest",
            "LanguageServerSessionTest",
            "CompletionScenarioAssertionsTest",
            "DiagnosticScenarioAssertionsTest",
            "DiscoveryScenarioAssertionsTest",
            "FormattingScenarioAssertionsTest",
            "GradleDependencyScenarioTest",
            "JenkinsScenarioAssertionsTest",
            "NavigationScenarioAssertionsTest",
            "RenameScenarioAssertionsTest",
            "SymbolSignatureScenarioAssertionsTest",
        ).forEach { filter.includeTestsMatching("*.$it") }

        jvmArgumentProviders.add(
            object : CommandLineArgumentProvider {
                @get:InputDirectory
                @get:PathSensitive(PathSensitivity.RELATIVE)
                val scenarios = layout.projectDirectory.dir("e2e/resources/scenarios")

                @get:InputDirectory
                @get:PathSensitive(PathSensitivity.RELATIVE)
                val snapshots = layout.projectDirectory.dir("e2e/resources/snapshots")

                override fun asArguments() =
                    listOf(
                        "-Dgroovy.lsp.e2e.scenarioDir=${scenarios.asFile.absolutePath}",
                        "-Dgroovy.lsp.e2e.snapshotDir=${snapshots.asFile.absolutePath}",
                    )
            },
        )
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }

// Apply the focused-task limits after the root project's general test defaults.
afterEvaluate {
    harnessTest.configure {
        minHeapSize = "128m"
        maxHeapSize = "1g"
        maxParallelForks = 1
    }
}
