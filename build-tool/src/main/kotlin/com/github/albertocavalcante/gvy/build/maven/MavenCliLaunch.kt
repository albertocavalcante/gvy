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
import kotlin.time.Duration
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
 * [serverJavaHome] is the Java installation used when [environment] has no usable `JAVA_HOME`.
 */
internal class MavenCliSystem(
    val windows: Boolean = BuildExecutableResolver.isWindows,
    val pathValue: String? = System.getenv("PATH"),
    val environment: Map<String, String> = System.getenv(),
    val serverJavaHome: Path = Path.of(System.getProperty("java.home")),
    val timeout: Duration = MAVEN_CLI_TIMEOUT,
    val runCommand: (List<String>, Path) -> BoundedProcessRunner.Result = { command, directory ->
        BoundedProcessRunner.run(command, directory, timeout)
    },
) {
    /** The `java` that runs Maven for [workspaceRoot]: see [MavenLauncher.javaExecutable]. */
    fun javaExecutable(workspaceRoot: Path): Path =
        MavenLauncher.javaExecutable(environment["JAVA_HOME"], serverJavaHome, workspaceRoot)

    /** What the `mvn` script would add for [workspaceRoot]: `.mvn/jvm.config`, `MAVEN_OPTS` and `MAVEN_ARGS`. */
    fun launchOptions(workspaceRoot: Path): MavenLaunchOptions {
        val baseDirectory = MavenLauncher.baseDirectory(workspaceRoot)
        val jvmConfigArguments = MavenLauncher.readJvmConfig(baseDirectory)
            ?.let { content -> MavenLauncher.jvmConfigArguments(content, baseDirectory, windows) }
            .orEmpty()
        return MavenLaunchOptions(
            javaExecutable = javaExecutable(workspaceRoot),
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

    /** An installed Maven, started without its `mvn` script. */
    data class Installed(val home: MavenHome) : MavenCliLaunch
}

/** The [launch] to start, or null when nothing may be started, and the notices that tell the user about the choice. */
internal data class MavenCliPlan(val launch: MavenCliLaunch?, val notices: List<String> = emptyList())

/** The classpath the Maven CLI fallback produced, with the notices of its [MavenCliPlan]. */
internal data class MavenCliResult(val classpath: List<Path>, val notices: List<String>)

/**
 * Chooses how the Maven CLI fallback runs Maven in [workspaceRoot]. Only an executable POSIX `mvnw` is ever started as
 * a script. On Windows no wrapper is started: `mvnw.cmd` is a batch file, so an installed Maven stands in for it and a
 * notice names the version that runs instead of the one the wrapper requests. A Windows workspace with only a POSIX
 * `mvnw` uses the installed Maven without a notice.
 */
internal fun planMavenCli(workspaceRoot: Path, system: MavenCliSystem): MavenCliPlan {
    val posixWrapper = workspaceRoot.resolve("mvnw")
    if (!system.windows && isRunnableWrapper(posixWrapper)) {
        return MavenCliPlan(MavenCliLaunch.Wrapper(posixWrapper.toAbsolutePath()))
    }
    val home = MavenLauncher.findMavenHome(system.pathValue, workspaceRoot, system.windows)
    val wrapperSkipped = system.windows && workspaceRoot.resolve("mvnw.cmd").exists()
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
    } catch (e: IllegalArgumentException) {
        // Properties.load reports a malformed Unicode escape this way.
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

private fun wrapperReplacedNotice(home: MavenHome, workspaceRoot: Path): String {
    val installed = home.version
        ?.let { version -> "installed Maven $version" }
        ?: "an installed Maven of unknown version"
    val requested = requestedWrapperVersion(workspaceRoot) ?: UNKNOWN_WRAPPER_VERSION
    return "Maven wrapper is not run on Windows yet: using $installed (the wrapper requests $requested)."
}
