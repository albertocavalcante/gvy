// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import com.diffplug.gradle.spotless.SpotlessTask
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektCreateBaselineTask
import dev.detekt.gradle.extensions.FailOnSeverity
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.compile.GroovyCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.shadow) apply false
    alias(libs.plugins.dependency.analysis) apply false
    alias(libs.plugins.detekt)
    alias(libs.plugins.spotless)
    alias(libs.plugins.kover)
    alias(libs.plugins.sonarqube)
    alias(libs.plugins.gradle.versions)
    application
}

tasks.withType<org.gradle.api.tasks.compile.GroovyCompile>().configureEach {
    // Keep Groovy sources aligned with the Java 17 toolchain
    groovyOptions.encoding = "UTF-8"
}

group = "com.github.albertocavalcante"
// x-release-please-start-version
val baseVersion = "0.5.4"
// x-release-please-end

version =
    when {
        System.getenv("GITHUB_REF_TYPE") == "tag" -> baseVersion
        System.getenv("GITHUB_HEAD_REF")?.contains("release-please") == true -> baseVersion
        else -> "$baseVersion-SNAPSHOT"
    }

extra["baseVersion"] = baseVersion

val testJavaVersion = providers.gradleProperty("testJavaVersion").orElse("17").map { JavaLanguageVersion.of(it) }
val testJavaLauncher =
    extensions.getByType<JavaToolchainService>().launcherFor {
        languageVersion.set(testJavaVersion)
    }
val detektJavaLauncher =
    extensions.getByType<JavaToolchainService>().launcherFor {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
val detektLanguageVersion = libs.versions.kotlin.map { it.substringBeforeLast(".") }
val analysisHealthProjectPath = ":tools:lint:analysis-health"

tasks.named<Test>("test") {
    javaLauncher.set(testJavaLauncher)
    dependsOn(
        subprojects.map { project ->
            project.tasks.withType<Test>().matching { it.name == "test" || it.name == "jvmTest" }
        },
    )
}

// Parent project formatters include nested project sources. Finish every scheduled correction
// before typed checks, even when lintFix executes projects in parallel.
val kotlinFormattingTasks = allprojects.map { owner -> owner.tasks.matching { it.name == "spotlessApply" } }
val kotlinCorrectionTasks =
    allprojects.map { owner ->
        owner.tasks.matching { it.name == "spotlessApply" || it.name == "detektAutoCorrect" }
    }

subprojects {
    val isAnalysisHealthFixture = path == analysisHealthProjectPath
    apply(plugin = "com.autonomousapps.dependency-analysis")
    apply(plugin = "dev.detekt")
    apply(plugin = "com.diffplug.spotless")
    if (!isAnalysisHealthFixture) {
        apply(plugin = "org.jetbrains.kotlinx.kover")
    }

    repositories {
        mavenCentral()
        mavenLocal()
        google()
        maven { url = uri("https://repo.gradle.org/gradle/libs-releases") }
    }

    val libs = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")
    dependencies {
        detektPlugins(libs.findLibrary("detekt-formatting").get())
    }

    val detektTyped =
        tasks.register("detektTyped") {
            description = "Check every JVM Kotlin compilation with its actual analysis classpath"
            group = "verification"
        }

    fun requireTypedDetektCheck(taskName: String) {
        // This deliberately failing compilation is exercised only by the analysis-health oracle.
        if (isAnalysisHealthFixture && taskName == "detektViolations") return
        detektTyped.configure { dependsOn(taskName) }
        tasks.withType<Detekt>().matching { it.name == taskName }.configureEach {
            mustRunAfter(kotlinCorrectionTasks)
        }
    }

    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.getByType<KotlinJvmProjectExtension>().target.compilations.configureEach {
            requireTypedDetektCheck("detekt${name.replaceFirstChar { it.uppercaseChar() }}")
        }
    }

    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.getByType<KotlinMultiplatformExtension>().targets.withType<KotlinJvmTarget>().configureEach {
            val targetName = name.replaceFirstChar { it.uppercaseChar() }
            compilations.configureEach {
                requireTypedDetektCheck("detekt${name.replaceFirstChar { it.uppercaseChar() }}$targetName")
            }
        }
    }

    // Configure Java Toolchain for all subprojects to ensure hermetic builds
    // Only apply to projects that have the 'java' plugin (or derived plugins like 'groovy', 'kotlin-jvm')
    pluginManager.withPlugin("java") {
        configure<JavaPluginExtension> {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of(21))
            }
        }
    }

    // Ensure bytecode compatibility is limited to Java 17 despite using JDK 21 toolchain
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(17)
    }

    tasks.withType<GroovyCompile>().configureEach {
        options.release.set(17)
    }

    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    // Code Quality Configuration
    detekt {
        config.setFrom(rootProject.files("tools/lint/detekt.yml"))
        buildUponDefaultConfig.set(true)
        basePath.set(rootProject.layout.projectDirectory)
        failOnSeverity.set(FailOnSeverity.Info)
        ignoreFailures.set(false)
        // Use per-module baseline if it exists, otherwise no baseline
        val moduleBaseline = file("detekt-baseline.xml")
        if (moduleBaseline.exists()) {
            baseline.set(moduleBaseline)
        }
    }

    tasks.withType<Detekt>().configureEach {
        val reportName = name
        val writeReports = reportName != "detektAutoCorrect"
        reports {
            html {
                required.set(writeReports)
                outputLocation.set(layout.buildDirectory.file("reports/detekt/$reportName.html"))
            }
            checkstyle {
                required.set(writeReports)
                outputLocation.set(layout.buildDirectory.file("reports/detekt/$reportName.xml"))
            }
            sarif {
                required.set(writeReports)
                outputLocation.set(layout.buildDirectory.file("reports/detekt/$reportName.sarif"))
            }
            markdown {
                required.set(false)
                outputLocation.set(layout.buildDirectory.file("reports/detekt/$reportName.md"))
            }
        }
    }

    val generatedKotlin =
        rootProject.files(
            rootProject.allprojects.map { owner ->
                fileTree(owner.layout.buildDirectory) { include("**/*.kt") }
            },
        )
    spotless {
        val ktlintVersion = "1.7.1"
        kotlin {
            target("**/*.kt")
            // Parent projects also target child sources. Exclude every actual Gradle output tree.
            targetExclude(generatedKotlin)
            ktlint(ktlintVersion)
                .editorConfigOverride(
                    mapOf(
                        "max_line_length" to "120",
                        "indent_size" to "4",
                        "ij_kotlin_packages_to_use_import_on_demand" to "unset",
                    ),
                )
        }
        kotlinGradle {
            target("*.gradle.kts")
            ktlint(ktlintVersion)
        }
        // NOTE: Markdown formatting disabled - requires npm which is not available on self-hosted runner
        // To re-enable, install npm on the runner and uncomment this block
        // format("markdown") {
        //     target("**/*.md")
        //     targetExclude(
        //         "**/build/**/*.md",
        //         "**/target/**/*.md",
        //         "**/src/test/resources/**/*.md",
        //         "**/BUNDLED_STUBS_TODO.md",
        //     )
        //     prettier()
        //         .config(
        //             mapOf(
        //                 "parser" to "markdown",
        //                 "printWidth" to 120,
        //                 "tabWidth" to 2,
        //                 "useTabs" to false,
        //                 "proseWrap" to "always",
        //             ),
        //         )
        // }

        groovy {
            target("src/**/*.groovy")
            targetExclude("**/build/**/*.groovy", "src/test/resources/**/*.groovy")
            // Use simple indentation-based formatting for Groovy
            leadingTabsToSpaces()
            trimTrailingWhitespace()
            endWithNewline()
        }
    }

    // These deliberately unexecuted source fixtures are verified by analyzer controls. They are
    // outside production runtime coverage; every production project retains its existing bound.
    if (!isAnalysisHealthFixture) {
        kover {
            reports {
                verify {
                    rule {
                        minBound(if (project.path == ":viz:desktop") 70 else 54)
                    }
                }
            }
        }
    }

    // Code Quality Convenience Tasks
    tasks.register("lint") {
        description = "Run all linting tasks"
        group = "verification"
        dependsOn("detekt", detektTyped, "spotlessCheck", ":verifyKotlinFormattingTargets")
    }

    tasks.register<Detekt>("detektAutoCorrect") {
        description = "Run detekt with auto-correct enabled"
        parallel.set(true)
        config.setFrom(rootProject.files("tools/lint/detekt.yml"))
        buildUponDefaultConfig.set(true)
        // Same per-module baseline as the `detekt` check; without it lintFix fails on findings
        // that `lint` deliberately tolerates.
        file("detekt-baseline.xml").takeIf { it.exists() }?.let { baseline.set(it) }
        // Fix exactly what `detekt` checks (its configured source dirs), not all of src/ (e.g. jmh).
        setSource(detekt.source)
        autoCorrect.set(true)
    }

    tasks.register("lintFix") {
        description = "Fix all auto-correctable lint and formatting issues"
        group = "formatting"
        dependsOn("spotlessApply", "detektAutoCorrect", detektTyped, ":verifyKotlinFormattingTargets")
    }

    tasks.named("detektAutoCorrect").configure { mustRunAfter(kotlinFormattingTasks) }

    tasks.register("format") {
        description = "Format all source code"
        group = "formatting"
        dependsOn("spotlessApply")
    }

    tasks.register("quality") {
        description = "Run source quality checks and applicable runtime coverage"
        group = "verification"
        dependsOn("lint")
        if (!isAnalysisHealthFixture) {
            dependsOn("koverVerify")
        }
    }

    // Check source analysis and formatting; Kover wires coverage for production projects.
    tasks.check {
        dependsOn("detekt", detektTyped, "spotlessCheck", ":verifyKotlinFormattingTargets")
    }

    // On GitHub Actions: two test JVMs with modest heaps (runner-sized)
    // Otherwise, use parallel execution and generous memory locally
    afterEvaluate {
        tasks.withType<Test>().configureEach {
            javaLauncher.set(testJavaLauncher)
            if (System.getenv("GITHUB_ACTIONS") == "true") {
                // Hosted runners have 4 vCPUs and 16 GB; two 1 GB test JVMs fit. Forks are separate
                // JVMs, so they share no static state.
                maxParallelForks = 2
                minHeapSize = "256m"
                maxHeapSize = "1g"
            } else {
                // Local development optimization
                maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
                minHeapSize = "512m"
                maxHeapSize = "4g"

                // Improve console output
                testLogging {
                    events("passed", "skipped", "failed")
                    showStandardStreams = false // Reduce noise, only show failures usually
                    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                }
            }

            // Shared JVM args for better test performance
            jvmArgs("-XX:+UseG1GC", "-XX:MaxMetaspaceSize=512m")

            // MockK also attaches bootstrap dispatchers in other modules' tests. Select a shared
            // non-sharing test JVM policy instead of mapping a CDS archive that attachment invalidates.
            // This changes archive reuse, not instrumentation or warning reporting.
            // https://github.com/mockk/mockk/blob/1.14.12/doc/md/jep451-dynamic-agent-loading.md
            jvmArgs("-Xshare:off")

            // Fail on discovery warnings. JUnit silently skips a @Test that returns a value (e.g. a Kotlin
            // `fun x() = runBlocking { ...; assertNotNull(y) }`); this turns that into a build failure.
            systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")

            // Keep generated Jenkins stubs out of the real ~/.groovy-lsp cache during tests.
            // Mirrors JenkinsStubsLocation.CACHE_ROOT_PROPERTY.
            systemProperty(
                "groovy.lsp.jenkins.stubsCacheRoot",
                layout.buildDirectory
                    .dir("tmp/jenkins-stubs-cache")
                    .get()
                    .asFile.absolutePath,
            )
        }
    }
}

allprojects {
    val buildOutputDirectories = rootProject.allprojects.map { it.layout.buildDirectory }
    tasks.withType<Detekt>().configureEach {
        basePath.set(rootProject.layout.projectDirectory.asFile.absolutePath)
        jdkHome.set(detektJavaLauncher.map { it.metadata.installationPath })
        jvmTarget.set("17")
        languageVersion.set(detektLanguageVersion)
        apiVersion.set(detektLanguageVersion)
        failOnSeverity.set(FailOnSeverity.Info)
        ignoreFailures.set(false)
        exclude { element ->
            buildOutputDirectories.any { element.file.toPath().startsWith(it.get().asFile.toPath()) }
        }
    }
    tasks.withType<DetektCreateBaselineTask>().configureEach {
        basePath.set(rootProject.layout.projectDirectory.asFile.absolutePath)
        jdkHome.set(detektJavaLauncher.map { it.metadata.installationPath })
        jvmTarget.set("17")
        languageVersion.set(detektLanguageVersion)
        apiVersion.set(detektLanguageVersion)
        exclude { element ->
            buildOutputDirectories.any { element.file.toPath().startsWith(it.get().asFile.toPath()) }
        }
    }
}

spotless {
    kotlinGradle {
        target("*.gradle.kts")
        ktlint("1.7.1")
    }
}

sonar {
    properties {
        property("sonar.projectKey", "albertocavalcante_groovy-lsp")
        property("sonar.organization", "albertocavalcante")
        property("sonar.host.url", "https://sonarcloud.io")
        property("sonar.coverage.jacoco.xmlReportPaths", "build/reports/kover/report.xml")
    }
}

tasks.named("sonar") {
    notCompatibleWithConfigurationCache(
        "SonarQube task resolves configurations outside of configuration cache-safe boundaries",
    )
}

// Root level convenience tasks that trigger subprojects
data class KotlinFormattingTargetCase(
    val name: String,
    val sources: Set<File>,
    val generated: File,
    val targets: FileCollection,
)

data class KotlinFormattingScope(
    val projectPath: String,
    val projectDirectory: File,
    val detektTaskNames: Set<String>,
    val analyzedSources: List<FileCollection>,
    val formatterTargets: List<FileCollection>,
)

val verifyKotlinFormattingTargets =
    tasks.register("verifyKotlinFormattingTargets") {
        description = "Verify Kotlin source layouts are formatted while generated output is excluded"
        group = "verification"
        // Capture input collections, not producers, and enumerate files only in the action. Reading
        // source membership during configuration makes it a build-script input and can prevent cache reuse.
        val scopes =
            rootProject.allprojects.map { owner ->
                // Realizing a task may register adjacent tasks; iterate names instead of the live collection.
                val detektNames =
                    owner.tasks
                        .withType<Detekt>()
                        .names
                        .toSet()
                val registeredNames = owner.tasks.names
                KotlinFormattingScope(
                    owner.path,
                    owner.projectDir,
                    detektNames,
                    detektNames.map {
                        owner.tasks
                            .named<Detekt>(it)
                            .get()
                            .source
                    },
                    listOf("spotlessKotlin", "spotlessKotlinGradle")
                        .filter { it in registeredNames }
                        .map {
                            owner.tasks
                                .named<SpotlessTask>(it)
                                .get()
                                .target
                        },
                )
            }
        for (scope in scopes) {
            check(
                rootProject
                    .project(scope.projectPath)
                    .tasks
                    .withType<Detekt>()
                    .names == scope.detektTaskNames,
            ) {
                "Detekt task registrations changed while collecting formatter coverage for ${scope.projectPath}"
            }
        }
        val cases =
            mapOf(
                ":build-tool" to
                    listOf(
                        "src/main/kotlin/com/github/albertocavalcante/gvy/build/BuildToolManager.kt",
                        "src/test/kotlin/com/github/albertocavalcante/gvy/build/GradleBuildStrategyTest.kt",
                    ),
                ":common" to listOf("src/main/kotlin/com/github/albertocavalcante/gvy/common/text/TextIndex.kt"),
                ":viz:ast-model" to
                    listOf(
                        "src/commonMain/kotlin/com/github/albertocavalcante/gvy/viz/model/AstNodeDto.kt",
                    ),
                ":parser" to
                    listOf(
                        "native/src/main/kotlin/com/github/albertocavalcante/groovyparser/GroovyParserFacade.kt",
                    ),
                ":semantics" to
                    listOf(
                        "native/src/main/kotlin/com/github/albertocavalcante/gvy/semantics/native/NativeScope.kt",
                    ),
                ":viz" to
                    listOf(
                        "ast-model/src/commonMain/kotlin/com/github/albertocavalcante/gvy/viz/model/AstNodeDto.kt",
                    ),
                ":tests" to
                    listOf(
                        "e2e/kotlin/com/github/albertocavalcante/gvy/gls/e2e/JsonBridge.kt",
                        "lsp-client/kotlin/com/github/albertocavalcante/gvy/gls/testing/api/GroovyLspApi.kt",
                    ),
            ).flatMap { (path, sources) ->
                val owner = project(path)
                val targets =
                    owner.tasks
                        .named<SpotlessTask>("spotlessKotlin")
                        .get()
                        .target
                rootProject.allprojects
                    .filter { it.projectDir.toPath().startsWith(owner.projectDir.toPath()) }
                    .map { outputOwner ->
                        KotlinFormattingTargetCase(
                            "$path -> ${outputOwner.path}",
                            sources.map { owner.file(it) }.toSet(),
                            outputOwner.layout.buildDirectory
                                .file("format-target-probe/Generated.kt")
                                .get()
                                .asFile,
                            targets,
                        )
                    }
            }
        doLast {
            for (scope in scopes) {
                val analyzedSources =
                    scope.analyzedSources
                        .flatMap { it.files }
                        .filter { it.extension in setOf("kt", "kts") }
                        .map { it.canonicalFile }
                        .toSet()
                val formatterTargets =
                    scope.formatterTargets
                        .flatMap { it.files }
                        .map { it.canonicalFile }
                        .toSet()
                val uncovered = analyzedSources - formatterTargets
                check(uncovered.isEmpty()) {
                    "Spotless excludes Detekt Kotlin sources in ${scope.projectPath}: " +
                        uncovered.map { it.relativeTo(scope.projectDirectory).invariantSeparatorsPath }.sorted()
                }
            }
            for (case in cases) {
                check(case.sources.all { it.isFile }) { "Missing formatter regression source for ${case.name}" }
                check(!case.generated.exists()) { "Refusing to overwrite formatter probe ${case.generated}" }
                case.generated.parentFile.mkdirs()
                try {
                    case.generated.writeText("val generated=1\n")
                    val targets = case.targets.files
                    check(targets.containsAll(case.sources)) { "Formatter excludes tracked sources for ${case.name}" }
                    check(case.generated !in targets) { "Formatter includes generated output for ${case.name}" }
                } finally {
                    check(case.generated.delete() || !case.generated.exists()) {
                        "Could not remove formatter probe ${case.generated}"
                    }
                    case.generated.parentFile.delete()
                }
            }
            logger.lifecycle("Verified Kotlin formatter source and generated-output targets for ${cases.size} layouts")
            logger.lifecycle("Verified formatter coverage for Detekt Kotlin inputs in ${scopes.size} projects")
        }
    }

tasks.register("lint") {
    description = "Run all linting tasks"
    group = "verification"
    dependsOn(subprojects.map { it.tasks.named("lint") })
    dependsOn("spotlessCheck")
    dependsOn(verifyKotlinFormattingTargets)
}

tasks.register("lintFix") {
    description = "Fix all auto-correctable lint and formatting issues"
    group = "formatting"
    dependsOn(subprojects.map { it.tasks.named("lintFix") })
    dependsOn("spotlessApply")
}

tasks.register("format") {
    description = "Format all source code"
    group = "formatting"
    dependsOn(subprojects.map { it.tasks.named("format") })
}

tasks.register("quality") {
    description = "Run all code quality checks including coverage"
    group = "verification"
    dependsOn(subprojects.map { it.tasks.named("quality") })
}

tasks.register<Exec>("installLefthook") {
    description = "Install Git hooks using Lefthook"
    group = "help"

    // Use layout to get project directory in a configuration-cache friendly way
    val projectDir = layout.projectDirectory
    onlyIf("Git repository must exist") {
        projectDir.dir(".git").asFile.exists()
    }

    executable = "lefthook"
    args("install", "-f")
    // Build fails if lefthook is not installed - intentional to ensure consistent hooks
}

// Ensure hooks are installed when building or checking
tasks.named("build") { dependsOn("installLefthook") }
tasks.named("check") { dependsOn("installLefthook") }
