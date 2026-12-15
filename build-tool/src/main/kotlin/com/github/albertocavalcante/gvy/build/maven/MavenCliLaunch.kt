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

/** The Java installation at [home] that runs this server, and its [majorVersion]. */
internal data class ServerJava(
    val home: Path = Path.of(System.getProperty("java.home")),
    val majorVersion: Int = Runtime.version().feature(),
)

/**
 * The facts about the running system that the Maven CLI fallback reads. The defaults describe this process; a test
 * passes its own to force another system's behaviour, such as Windows on a Linux runner, or to record the command
 * through [runCommand] (null means the command really runs).
 * [serverJava] is the Java installation used when [environment] has no usable `JAVA_HOME`. The installed Maven is
 * searched in [pathValue], and then in the `MAVEN_HOME` and `M2_HOME` values of [environment].
 */
internal class MavenCliSystem(
    val windows: Boolean = BuildExecutableResolver.isWindows,
    val pathValue: String? = System.getenv("PATH"),
    val environment: Map<String, String> = System.getenv(),
    val serverJava: ServerJava = ServerJava(),
    val timeout: Duration = MAVEN_CLI_TIMEOUT,
    val runCommand: ((List<String>, Path) -> BoundedProcessRunner.Result)? = null,
) {
    /** The `java` that runs Maven for [workspaceRoot]: see [MavenLauncher.javaExecutable]. */
    fun javaExecutable(workspaceRoot: Path): Path =
        MavenLauncher.javaExecutable(environment["JAVA_HOME"], serverJava.home, workspaceRoot)

    /**
     * The Java major version of [javaExecutable], or null when unknown: that of this server's Java when it is
     * [serverJava]'s, else the one in the `release` file of its installation.
     */
    fun javaMajorVersion(javaExecutable: Path): Int? {
        val installation = javaExecutable.parent?.parent
        return when (installation) {
            null -> null
            serverJava.home -> serverJava.majorVersion
            else -> MavenLauncher.javaMajorVersion(installation)
        }
    }

    /**
     * What the `mvn` script of [home] would add for [workspaceRoot]: the [jvmConfig] text of `.mvn/jvm.config` that
     * the plan read, `MAVEN_OPTS` and `MAVEN_ARGS`, each split as that release's script does.
     */
    fun launchOptions(workspaceRoot: Path, home: MavenHome, jvmConfig: String?): MavenLaunchOptions {
        val profile = home.profile
        val baseDirectory = MavenLauncher.baseDirectory(workspaceRoot)
        val jvmConfigArguments = jvmConfig
            ?.let { content -> profile.jvmConfigArguments(content, baseDirectory, windows) }
            .orEmpty()
        val javaExecutable = javaExecutable(workspaceRoot)
        return MavenLaunchOptions(
            javaExecutable = javaExecutable,
            baseDirectory = baseDirectory,
            jvmConfigArguments = jvmConfigArguments,
            mavenOptsArguments = profile.mavenOptsArguments(environment["MAVEN_OPTS"].orEmpty(), windows),
            mavenArgsArguments = profile.mavenArgsArguments(environment["MAVEN_ARGS"].orEmpty(), windows),
            windows = windows,
            javaMajorVersion = javaMajorVersion(javaExecutable),
        )
    }
}

/** A way the Maven CLI fallback starts Maven. */
internal sealed interface MavenCliLaunch {
    /** The workspace's own POSIX `mvnw`, started as before. */
    data class Wrapper(val script: Path) : MavenCliLaunch

    /** An installed Maven, started without its `mvn` script, with the `.mvn/jvm.config` text the plan read, if any. */
    data class Installed(val home: MavenHome, val jvmConfig: String?) : MavenCliLaunch
}

/** The [launch] to start, or null when nothing may be started, and the notices that tell the user about the choice. */
internal data class MavenCliPlan(val launch: MavenCliLaunch?, val notices: List<String> = emptyList())

/** The classpath the Maven CLI fallback produced, with the notices of its [MavenCliPlan]. */
internal data class MavenCliResult(val classpath: List<Path>, val notices: List<String>)

/**
 * Chooses how the Maven CLI fallback runs Maven in [workspaceRoot]. Only an executable POSIX `mvnw` is ever started as
 * a script. On Windows no wrapper is started: `mvnw.cmd` is a batch file, so an installed Maven stands in for it and a
 * notice names the version that runs instead of the one the wrapper requests. A Windows workspace with only a POSIX
 * `mvnw` uses the installed Maven without a notice. An installed Maven is not started on a Java known to be older than
 * its release line supports; a notice says so. The installed Maven is the first usable one on `PATH`, else the one that
 * the `MAVEN_HOME` or `M2_HOME` environment value names; see [MavenLauncher.findEnvironmentHome].
 */
internal fun planMavenCli(workspaceRoot: Path, system: MavenCliSystem): MavenCliPlan {
    val posixWrapper = workspaceRoot.resolve("mvnw")
    if (!system.windows && isRunnableWrapper(posixWrapper)) {
        return MavenCliPlan(MavenCliLaunch.Wrapper(posixWrapper.toAbsolutePath()))
    }
    val home = MavenLauncher.findMavenHome(system.pathValue, workspaceRoot, system.windows)
        ?: MavenLauncher.findEnvironmentHome(system.environment, workspaceRoot)
    val wrapperSkipped = system.windows && workspaceRoot.resolve("mvnw.cmd").exists()
    if (home == null) {
        val notices = if (wrapperSkipped) listOf(WRAPPER_UNSUPPORTED_NOTICE) else emptyList()
        return MavenCliPlan(launch = null, notices = notices)
    }
    val wrapperNotices = if (wrapperSkipped) listOf(wrapperReplacedNotice(home, workspaceRoot)) else emptyList()
    return installedPlan(home, workspaceRoot, system, wrapperNotices)
}

/**
 * The plan that starts [home], unless the Java that would run it is known to be older than its release line supports:
 * then nothing is started and a notice says why. An unknown Java version does not stop it.
 */
private fun installedPlan(
    home: MavenHome,
    workspaceRoot: Path,
    system: MavenCliSystem,
    notices: List<String>,
): MavenCliPlan {
    val java = system.javaExecutable(workspaceRoot)
    val javaMajor = system.javaMajorVersion(java)
    val minimum = home.profile.line.minimumJava
    if (javaMajor == null || javaMajor >= minimum) return launchPlan(home, workspaceRoot, notices)
    val notice = javaTooOldNotice(home, java, javaMajor)
    logger.warn { notice }
    return MavenCliPlan(launch = null, notices = notices + notice)
}

/**
 * The plan that starts [home]. It reads `.mvn/jvm.config` once and hands the text to the launch, so that the notice and
 * the arguments always come from the same content. A notice is added when the file holds something this release
 * passes to Java literally.
 */
private fun launchPlan(home: MavenHome, workspaceRoot: Path, notices: List<String>): MavenCliPlan {
    val baseDirectory = MavenLauncher.baseDirectory(workspaceRoot)
    val jvmConfig = MavenLauncher.readJvmConfig(baseDirectory)
    val literal = jvmConfig?.let { content -> home.profile.literalJvmConfig(content) }
    val file = baseDirectory.resolve(".mvn").resolve("jvm.config")
    val extra = literal?.let { kind -> listOf(literalJvmConfigNotice(home, file, kind)) }.orEmpty()
    return MavenCliPlan(MavenCliLaunch.Installed(home, jvmConfig), notices + extra)
}

/** The notice for a [file] that holds something [kind] names, which Maven passes to Java as arguments. */
private fun literalJvmConfigNotice(home: MavenHome, file: Path, kind: LiteralJvmConfig): String {
    val maven = home.version ?: "of unknown version"
    return when (kind) {
        LiteralJvmConfig.COMMENTS_AND_VARIABLE ->
            "$file has comments or \${MAVEN_PROJECTBASEDIR}, which Maven $maven passes to Java as arguments; " +
                "only Maven 4 supports both."
        LiteralJvmConfig.COMMENTS ->
            "$file has comment lines, which Maven $maven passes to Java as arguments; only Maven 4 supports them."
    }
}

private fun javaTooOldNotice(home: MavenHome, java: Path, javaMajor: Int): String {
    val maven = home.version ?: "of unknown version"
    val minimum = home.profile.line.minimumJava
    return "Maven $maven needs Java $minimum or later, but $java is Java $javaMajor: Maven was not started. " +
        "Point JAVA_HOME at Java $minimum or later."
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
