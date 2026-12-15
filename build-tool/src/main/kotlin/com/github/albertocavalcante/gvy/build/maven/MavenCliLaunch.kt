// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BoundedProcessRunner
import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.exists
import kotlin.time.Duration.Companion.minutes

/** How long the Maven CLI fallback may run before it is killed. */
internal val MAVEN_CLI_TIMEOUT = 5.minutes

private const val WRAPPER_UNSUPPORTED_NOTICE = "Maven wrapper not supported on Windows yet."
private const val UNKNOWN_WRAPPER_VERSION = "an unknown version"
private const val DISTRIBUTION_PREFIX = "apache-maven-"
private const val DISTRIBUTION_SUFFIX = "-bin.zip"

private val logger = KotlinLogging.logger {}

/**
 * The facts about the running system that the Maven CLI fallback reads. The defaults describe this process; a test
 * passes its own to force another system's behaviour, such as Windows on a Linux runner, or to record the command.
 * [javaExecutable] is this server's own Java: `JAVA_HOME` does not choose the JVM that runs an installed Maven.
 */
internal class MavenCliSystem(
    val windows: Boolean = BuildExecutableResolver.isWindows,
    val pathValue: String? = System.getenv("PATH"),
    val environment: Map<String, String> = System.getenv(),
    val javaExecutable: Path = serverJavaExecutable(),
    val runCommand: (List<String>, Path) -> BoundedProcessRunner.Result = { command, directory ->
        BoundedProcessRunner.run(command, directory, MAVEN_CLI_TIMEOUT)
    },
) {
    /** What the `mvn` script would add for [workspaceRoot]: `.mvn/jvm.config`, `MAVEN_OPTS` and `MAVEN_ARGS`. */
    fun launchOptions(workspaceRoot: Path): MavenLaunchOptions {
        val baseDirectory = MavenLauncher.baseDirectory(workspaceRoot)
        val jvmConfigArguments = MavenLauncher.readJvmConfig(baseDirectory)
            ?.let { content -> MavenLauncher.jvmConfigArguments(content, baseDirectory, windows) }
            .orEmpty()
        return MavenLaunchOptions(
            javaExecutable = javaExecutable,
            baseDirectory = baseDirectory,
            jvmConfigArguments = jvmConfigArguments,
            mavenOptsArguments = MavenLauncher.tokenize(environment["MAVEN_OPTS"].orEmpty(), windows),
            mavenArgsArguments = MavenLauncher.tokenize(environment["MAVEN_ARGS"].orEmpty(), windows),
        )
    }
}

/** A way the Maven CLI fallback starts Maven. */
internal sealed interface MavenCliLaunch {
    /** The workspace's own POSIX `mvnw`, started as before. */
    data class Wrapper(val script: Path) : MavenCliLaunch

    /** An installed Maven, started with this server's Java and without its `mvn` script. */
    data class Installed(val home: MavenHome) : MavenCliLaunch
}

/** The [launch] to start, or null when nothing may be started, and the notices that tell the user about the choice. */
internal data class MavenCliPlan(val launch: MavenCliLaunch?, val notices: List<String> = emptyList())

/** The classpath the Maven CLI fallback produced, with the notices of its [MavenCliPlan]. */
internal data class MavenCliResult(val classpath: List<Path>, val notices: List<String>)

/**
 * Chooses how the Maven CLI fallback runs Maven in [workspaceRoot]. Only an executable POSIX `mvnw` is ever started as
 * a script. On Windows the wrapper is never started, because it is a batch file: an installed Maven stands in for it,
 * and a notice names the version that runs instead of the one the wrapper requests.
 */
internal fun planMavenCli(workspaceRoot: Path, system: MavenCliSystem): MavenCliPlan {
    val posixWrapper = workspaceRoot.resolve("mvnw")
    if (!system.windows && isRunnableWrapper(posixWrapper)) {
        return MavenCliPlan(MavenCliLaunch.Wrapper(posixWrapper.toAbsolutePath()))
    }
    val home = MavenLauncher.findMavenHome(system.pathValue, workspaceRoot, system.windows)
    val wrapperSkipped = system.windows && hasWrapper(workspaceRoot)
    if (home == null) {
        val notices = if (wrapperSkipped) listOf(WRAPPER_UNSUPPORTED_NOTICE) else emptyList()
        return MavenCliPlan(launch = null, notices = notices)
    }
    val notices = if (wrapperSkipped) listOf(wrapperReplacedNotice(home, workspaceRoot)) else emptyList()
    return MavenCliPlan(MavenCliLaunch.Installed(home), notices)
}

/**
 * The version in the `distributionUrl` of [workspaceRoot]`/.mvn/wrapper/maven-wrapper.properties`
 * (`.../apache-maven-<version>-bin.zip`), or null when it cannot be read.
 */
internal fun requestedWrapperVersion(workspaceRoot: Path): String? {
    val file = workspaceRoot.resolve(".mvn").resolve("wrapper").resolve("maven-wrapper.properties")
    val properties = Properties()
    try {
        Files.newInputStream(file).use { input -> properties.load(input) }
    } catch (e: IOException) {
        logger.debug(e) { "Cannot read the Maven wrapper properties $file" }
        return null
    }
    val fileName = properties.getProperty("distributionUrl").orEmpty().substringAfterLast('/')
    val isDistribution =
        fileName.length > DISTRIBUTION_PREFIX.length + DISTRIBUTION_SUFFIX.length &&
            fileName.startsWith(DISTRIBUTION_PREFIX) &&
            fileName.endsWith(DISTRIBUTION_SUFFIX)
    val version = fileName.removePrefix(DISTRIBUTION_PREFIX).removeSuffix(DISTRIBUTION_SUFFIX)
    // The version is shown to the user, so only a plain version string is accepted.
    val isPlainVersion = version.all { it.isLetterOrDigit() || it in "._-" }
    return version.takeIf { isDistribution && isPlainVersion }
}

/** Whether the POSIX wrapper can run; a wrapper without its executable bit is reported, as before. */
private fun isRunnableWrapper(wrapper: Path): Boolean {
    if (!wrapper.exists()) return false
    val executable = Files.isExecutable(wrapper)
    if (!executable) {
        logger.warn {
            "Build wrapper exists but is not executable: $wrapper. " +
                "Fix with 'chmod +x mvnw' or 'git update-index --chmod=+x mvnw'. " +
                "Falling back to an installed Maven."
        }
    }
    return executable
}

private fun hasWrapper(workspaceRoot: Path): Boolean =
    workspaceRoot.resolve("mvnw.cmd").exists() || workspaceRoot.resolve("mvnw").exists()

private fun wrapperReplacedNotice(home: MavenHome, workspaceRoot: Path): String {
    val requested = requestedWrapperVersion(workspaceRoot) ?: UNKNOWN_WRAPPER_VERSION
    return "Maven wrapper is not run on Windows yet: using installed Maven ${home.version} " +
        "(the wrapper requests $requested)."
}

private fun serverJavaExecutable(): Path =
    MavenLauncher.javaExecutable(Path.of(System.getProperty("java.home")), BuildExecutableResolver.isWindows)
