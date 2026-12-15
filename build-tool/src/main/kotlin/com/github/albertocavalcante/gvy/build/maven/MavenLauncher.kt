// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

private const val CLASSWORLDS_GLOB = "plexus-classworlds-*.jar"
private const val MAVEN_CORE_GLOB = "maven-core*.jar"
private const val MAVEN_CORE_PREFIX = "maven-core-"
private const val UNVERSIONED_MAVEN_CORE = "maven-core.jar"
private const val JAR_SUFFIX = ".jar"
private const val RELEASE_FILE = "release"
private const val JAVA_VERSION_KEY = "JAVA_VERSION="
private const val LEGACY_JAVA_PREFIX = "1."
private const val MAX_CONFIG_BYTES = 64 * 1024
private const val SINGLE_QUOTE = '\''
private const val DOUBLE_QUOTE = '"'
private const val BACKSLASH = '\\'

private val logger = KotlinLogging.logger {}

/**
 * An installed Maven distribution. [directory] and [classworldsJar] are real paths. [version] comes from the name of
 * `lib/maven-core-<version>.jar`, or is null when no such name carries a version. [profile] says how that release's
 * `mvn` script builds the command, from the version and `bin/m2.conf`.
 */
internal data class MavenHome(
    val directory: Path,
    val classworldsJar: Path,
    val version: String?,
    val profile: MavenLaunchProfile,
)

/** Why a candidate was not accepted as an installed Maven home; [text] is what a warning says. */
internal enum class HomeRejection(val text: String) {
    NOT_ABSOLUTE("not an absolute path"),
    INSIDE_WORKSPACE("inside the workspace or its Maven base directory"),
    NOT_A_MAVEN_HOME("not a Maven home"),
}

/** The outcome of checking a candidate directory: a usable [Valid] home, or the [Rejected] reason. */
internal sealed interface HomeCheck {
    data class Valid(val home: MavenHome) : HomeCheck

    data class Rejected(val reason: HomeRejection) : HomeCheck
}

/**
 * Remembers which rejected environment homes were already reported in this process, so that a warning is logged once
 * per variable, value and reason although dependencies are resolved again and again.
 */
internal object EnvironmentHomeWarnings {
    private val reported = ConcurrentHashMap.newKeySet<Triple<String, String, HomeRejection>>()

    /** Whether this variable, value and reason are reported for the first time; later calls say false. */
    fun isNew(variable: String, value: String, reason: HomeRejection): Boolean =
        reported.add(Triple(variable, value, reason))

    /** Forgets everything reported; for tests. */
    fun reset() = reported.clear()
}

/**
 * What the `mvn` script adds around its fixed arguments, each list already split into arguments. [baseDirectory] is
 * the script's `MAVEN_PROJECTBASEDIR`. [windows] says which system's script order applies, and [javaMajorVersion] is
 * the Java major version of [javaExecutable], or null when unknown.
 */
internal data class MavenLaunchOptions(
    val javaExecutable: Path,
    val baseDirectory: Path,
    val jvmConfigArguments: List<String> = emptyList(),
    val mavenOptsArguments: List<String> = emptyList(),
    val mavenArgsArguments: List<String> = emptyList(),
    val windows: Boolean = false,
    val javaMajorVersion: Int? = null,
)

/**
 * Starts an installed Maven the way its `mvn` script would, but without the script: the script is a Windows batch file
 * on Windows, and the server never starts one. [command], [tokenize] and [javaMajorVersionOf] are pure; the others
 * read the file system. `MAVEN_DEBUG_OPTS` and `MAVEN_BASEDIR` are never read.
 */
internal object MavenLauncher {
    private const val CLASSWORLDS_LAUNCHER = "org.codehaus.plexus.classworlds.launcher.Launcher"
    private const val MAVEN_4_MAIN_CLASS = "org.apache.maven.cling.MavenCling"
    private const val NATIVE_ACCESS = "--enable-native-access=ALL-UNNAMED"
    private val HOME_VARIABLES = listOf("MAVEN_HOME", "M2_HOME")

    /**
     * The first usable Maven home reached from a `PATH` entry, in order. [pathValue] is split with the separator of the
     * system [windows] describes, and blank and relative entries are skipped. In each directory only the existence of
     * `mvn` (`mvn.cmd` on Windows) matters; the script is never started. The home is the parent of the `bin` directory
     * holding the script's real path, or the `libexec` directory below it (Homebrew's layout). It needs one
     * `boot/plexus-classworlds-*.jar`, a `bin/m2.conf` and a `lib/maven-core*.jar`, each a regular file after links,
     * which may point elsewhere (Debian links them into `/usr/share/java`). Only `PATH` is searched here; see
     * [findEnvironmentHome] for the environment fallback.
     *
     * A workspace cannot stand in for an installed Maven: a candidate is rejected when the real path of its `PATH`
     * entry, script, home, classworlds jar, `m2.conf` or `maven-core` jar equals or lies under the real path of
     * [workingDirectory] or of its [baseDirectory]. A rejected candidate is skipped and the walk continues.
     */
    fun findMavenHome(pathValue: String?, workingDirectory: Path, windows: Boolean): MavenHome? {
        val separator = if (windows) ';' else ':'
        val scriptName = if (windows) "mvn.cmd" else "mvn"
        val excluded = excludedRoots(workingDirectory)
        for (entry in pathValue.orEmpty().split(separator)) {
            val script = pathEntryScript(entry, scriptName, excluded) ?: continue
            val home = homeOfScript(script, excluded)
            if (home != null) return home
        }
        return null
    }

    /**
     * The installed Maven named by the environment, for when [findMavenHome] finds none: the value of `MAVEN_HOME`,
     * else of `M2_HOME`, read from [environment]. The value itself is the home, with no `bin` or `libexec`
     * derivation. It is used only when it is an absolute path that passes the same validation as a `PATH` candidate,
     * including the rule that nothing may lie in [workingDirectory] or its [baseDirectory]. An unset or blank value is
     * skipped silently; a rejected one is skipped with one warning per process for its variable, value and reason, and
     * the next variable is tried.
     */
    fun findEnvironmentHome(environment: Map<String, String>, workingDirectory: Path): MavenHome? {
        val excluded = excludedRoots(workingDirectory)
        for (variable in HOME_VARIABLES) {
            val value = environment[variable]?.takeIf { text -> text.isNotBlank() } ?: continue
            when (val check = checkEnvironmentHome(value, excluded)) {
                is HomeCheck.Valid -> return check.home
                is HomeCheck.Rejected -> warnOnce(variable, value, check.reason)
            }
        }
        return null
    }

    /** Checks the environment [value] as a Maven home, with the rules of [findEnvironmentHome]. */
    fun checkEnvironmentHome(value: String, workingDirectory: Path): HomeCheck =
        checkEnvironmentHome(value, excludedRoots(workingDirectory))

    private fun checkEnvironmentHome(value: String, excluded: List<Path>): HomeCheck {
        val path = absolutePathOrNull(value) ?: return HomeCheck.Rejected(HomeRejection.NOT_ABSOLUTE)
        return checkHome(path, excluded)
    }

    private fun warnOnce(variable: String, value: String, reason: HomeRejection) {
        if (EnvironmentHomeWarnings.isNew(variable, value, reason)) {
            logger.warn { "Ignoring $variable=$value: ${reason.text}" }
        }
    }

    /**
     * The `java` that runs Maven: the one in [javaHome] (the `JAVA_HOME` value) when that is an absolute path to an
     * installation that has it, as Maven's script does, and otherwise the one in [serverJavaHome]. A relative
     * `JAVA_HOME` is never used, and neither is one whose installation or `java` resolves into [workingDirectory] or
     * its [baseDirectory], by the same rule as for a Maven home. The file is named for the system this server runs on
     * (`java.exe` on Windows).
     */
    fun javaExecutable(javaHome: String?, serverJavaHome: Path, workingDirectory: Path): Path {
        val excluded = excludedRoots(workingDirectory)
        val fromJavaHome = javaHome
            ?.let { value -> absolutePathOrNull(value) }
            ?.takeIf { home -> realPathOutside(home, excluded) != null }
            ?.let { home -> javaIn(home) }
            ?.takeIf { java -> realPathOutside(java, excluded)?.let { real -> Files.isRegularFile(real) } == true }
        return fromJavaHome ?: javaIn(serverJavaHome)
    }

    /**
     * The script's `MAVEN_PROJECTBASEDIR`: the nearest directory, from [workingDirectory] up to but not including the
     * file system root, that contains a `.mvn` directory, or else [workingDirectory] itself.
     */
    fun baseDirectory(workingDirectory: Path): Path {
        val start = workingDirectory.toAbsolutePath().normalize()
        return generateSequence(start) { it.parent }
            .takeWhile { it.parent != null }
            .firstOrNull { Files.isDirectory(it.resolve(".mvn")) }
            ?: start
    }

    /**
     * The Java major version of the installation at [javaHome], read from its `release` file, or null when the file is
     * missing, cannot be read or has no version this function understands.
     */
    fun javaMajorVersion(javaHome: Path): Int? {
        val file = javaHome.resolve(RELEASE_FILE)
        if (!Files.isRegularFile(file)) return null
        return readSmallText(file)?.let { content -> javaMajorVersionOf(content) }
    }

    /**
     * The major version in the `JAVA_VERSION="..."` line of a `release` file [content]: `1.8.0_392` is 8, `17.0.9`
     * is 17 and `21` is 21. Null when there is no such line or its value does not start with a version.
     */
    fun javaMajorVersionOf(content: String): Int? {
        val value = content.lineSequence()
            .map { line -> line.trim() }
            .firstOrNull { line -> line.startsWith(JAVA_VERSION_KEY) }
            ?.removePrefix(JAVA_VERSION_KEY)
            ?.trim()
            ?.removeSurrounding("\"")
            ?: return null
        val numbers = if (value.startsWith(LEGACY_JAVA_PREFIX)) value.removePrefix(LEGACY_JAVA_PREFIX) else value
        return numbers.takeWhile { char -> char.isDigit() }.toIntOrNull()?.takeIf { major -> major > 0 }
    }

    /**
     * The content of [baseDirectory]`/.mvn/jvm.config`, or null when there is none. A file that cannot be read, is not
     * UTF-8 or is larger than 64 KiB is ignored with a warning instead of failing the resolution.
     */
    fun readJvmConfig(baseDirectory: Path): String? {
        val file = baseDirectory.resolve(".mvn").resolve("jvm.config")
        if (!Files.isRegularFile(file)) return null
        val content = readSmallText(file)
        if (content == null) {
            logger.warn { "Ignoring $file: it cannot be read, is not UTF-8 or is larger than $MAX_CONFIG_BYTES bytes" }
        }
        return content
    }

    /**
     * Splits [value] into arguments on whitespace. Double quotes group text. On POSIX systems single quotes group text
     * literally and a backslash escapes the next character, as in a shell. On Windows a backslash is a path separator
     * and a single quote is an ordinary character, as for `mvn.cmd`.
     */
    fun tokenize(value: String, windows: Boolean): List<String> = ArgumentSplitter(value, posix = !windows).split()

    /**
     * The command that starts [home] with [arguments], in the order the `mvn` script of its release line uses: see
     * [MavenLaunchProfile]. Maven 4 also enables native access, names its main class, and loads JLine's native library
     * instead of Jansi's.
     */
    fun command(home: MavenHome, options: MavenLaunchOptions, arguments: List<String>): List<String> {
        val profile = home.profile
        val directory = home.directory
        return buildList {
            add(options.javaExecutable.toString())
            addAll(jvmOptionArguments(profile, options))
            add("-classpath")
            add(home.classworldsJar.toString())
            add("-Dclassworlds.conf=${directory.resolve("bin").resolve("m2.conf")}")
            add("-Dmaven.home=$directory")
            if (profile.namesMainClass) add("-Dmaven.mainClass=$MAVEN_4_MAIN_CLASS")
            addAll(profile.nativeLibraryArguments(directory.resolve("lib")))
            add("-Dmaven.multiModuleProjectDirectory=${options.baseDirectory}")
            add(CLASSWORLDS_LAUNCHER)
            addAll(options.mavenArgsArguments)
            addAll(arguments)
        }
    }

    /**
     * The JVM options in front of `-classpath`: Maven 4 puts `MAVEN_OPTS` first and always enables native access. For
     * Maven 3 the POSIX script puts native access in front of `.mvn/jvm.config`, and `mvn.cmd` between it and
     * `MAVEN_OPTS`.
     */
    private fun jvmOptionArguments(profile: MavenLaunchProfile, options: MavenLaunchOptions): List<String> {
        val addsNativeAccess = profile.addsNativeAccess(options.javaMajorVersion)
        val nativeAccess = if (addsNativeAccess) listOf(NATIVE_ACCESS) else emptyList()
        return when {
            profile.mavenOptsFirst -> options.mavenOptsArguments + options.jvmConfigArguments + nativeAccess
            options.windows -> options.jvmConfigArguments + nativeAccess + options.mavenOptsArguments
            else -> nativeAccess + options.jvmConfigArguments + options.mavenOptsArguments
        }
    }
}

private fun javaIn(javaHome: Path): Path {
    val name = if (BuildExecutableResolver.isWindows) "java.exe" else "java"
    return javaHome.resolve("bin").resolve(name)
}

/** The absolute path an environment value names, without surrounding spaces and double quotes, or null. */
private fun absolutePathOrNull(value: String): Path? {
    val trimmed = value.trim().removeSurrounding("\"")
    if (trimmed.isEmpty()) return null
    val path = try {
        Path.of(trimmed)
    } catch (ignored: InvalidPathException) {
        return null
    }
    return path.takeIf { it.isAbsolute }
}

/** The real paths under which no part of a usable Maven installation may lie: the workspace and its base directory. */
private fun excludedRoots(workingDirectory: Path): List<Path> =
    listOf(workingDirectory, MavenLauncher.baseDirectory(workingDirectory))
        .map { root -> realPathOrNull(root) ?: root.toAbsolutePath().normalize() }
        .distinct()

private fun isExcluded(realPath: Path, excluded: List<Path>): Boolean =
    excluded.any { root -> realPath.startsWith(root) }

/** The real path of [path] unless it equals or lies under one of the [excluded] roots. */
private fun realPathOutside(path: Path, excluded: List<Path>): Path? =
    realPathOrNull(path)?.takeUnless { real -> isExcluded(real, excluded) }

/** The real path of [scriptName] in the directory a `PATH` entry names, when neither lies in an excluded root. */
private fun pathEntryScript(entry: String, scriptName: String, excluded: List<Path>): Path? {
    val directory = absolutePathOrNull(entry)?.let { path -> realPathOutside(path, excluded) } ?: return null
    val script = realPathOutside(directory.resolve(scriptName), excluded)
    return script?.takeIf { Files.isRegularFile(it) }
}

private fun homeOfScript(script: Path, excluded: List<Path>): MavenHome? {
    val distribution = script.parent?.parent ?: return null
    for (candidate in listOf(distribution, distribution.resolve("libexec"))) {
        val check = checkHome(candidate, excluded)
        if (check is HomeCheck.Valid) return check.home
        logger.debug { "Skipping $candidate: not a usable Maven installation" }
    }
    return null
}

/** One step of [checkHome]: a [value], or the [reason] the candidate is rejected. */
private sealed interface Step<out T> {
    data class Ok<T>(val value: T) : Step<T>

    data class No(val reason: HomeRejection) : Step<Nothing>
}

private inline fun <T> Step<T>.orReject(reject: (HomeRejection) -> Nothing): T = when (this) {
    is Step.Ok -> value
    is Step.No -> reject(reason)
}

/**
 * The one validation of a Maven home, for a `PATH` candidate and an environment value alike: [candidate] must be a
 * directory with exactly one `boot/plexus-classworlds-*.jar`, a `bin/m2.conf` and a `lib/maven-core*.jar`, each a
 * regular file after links, and neither it nor any of those files may lie under an [excluded] root.
 */
private fun checkHome(candidate: Path, excluded: List<Path>): HomeCheck {
    val reject = { reason: HomeRejection -> HomeCheck.Rejected(reason) }
    val home = outside(candidate, excluded).orReject { return reject(it) }
    val classworldsJar = classworldsJar(home, excluded).orReject { return reject(it) }
    val m2Conf = m2ConfText(home, excluded).orReject { return reject(it) }
    val mavenCoreNames = mavenCoreJarNames(home, excluded).orReject { return reject(it) }
    val version = versionOf(mavenCoreNames)
    return HomeCheck.Valid(MavenHome(home, classworldsJar, version, MavenLaunchProfile.select(version, m2Conf)))
}

/** The real path of [path], or why it does not count: it does not exist, or it lies under an excluded root. */
private fun outside(path: Path, excluded: List<Path>): Step<Path> {
    val real = realPathOrNull(path) ?: return Step.No(HomeRejection.NOT_A_MAVEN_HOME)
    return if (isExcluded(real, excluded)) Step.No(HomeRejection.INSIDE_WORKSPACE) else Step.Ok(real)
}

private fun classworldsJar(home: Path, excluded: List<Path>): Step<Path> {
    val jar = listRegularFiles(home.resolve("boot"), CLASSWORLDS_GLOB).singleOrNull()
    return if (jar == null) Step.No(HomeRejection.NOT_A_MAVEN_HOME) else outside(jar, excluded)
}

private fun m2ConfText(home: Path, excluded: List<Path>): Step<String> {
    val file = outside(home.resolve("bin").resolve("m2.conf"), excluded).orReject { return Step.No(it) }
    val text = file.takeIf { Files.isRegularFile(it) }?.let { regular -> readSmallText(regular) }
    return if (text == null) Step.No(HomeRejection.NOT_A_MAVEN_HOME) else Step.Ok(text)
}

private fun isMavenCoreName(jar: Path): Boolean {
    val name = jar.fileName.toString()
    return name == UNVERSIONED_MAVEN_CORE || name.startsWith(MAVEN_CORE_PREFIX)
}

/** The names of the usable `lib/maven-core.jar` and `lib/maven-core-*.jar` files of [home]. */
private fun mavenCoreJarNames(home: Path, excluded: List<Path>): Step<List<String>> {
    val jars = listRegularFiles(home.resolve("lib"), MAVEN_CORE_GLOB).filter { jar -> isMavenCoreName(jar) }
    val usable = jars.filter { jar -> outside(jar, excluded) is Step.Ok }
    return when {
        jars.isEmpty() -> Step.No(HomeRejection.NOT_A_MAVEN_HOME)
        usable.isEmpty() -> Step.No(HomeRejection.INSIDE_WORKSPACE)
        else -> Step.Ok(usable.map { jar -> jar.fileName.toString() })
    }
}

/** The version in a `maven-core-<version>.jar` name, when one starts with a digit. */
private fun versionOf(mavenCoreJarNames: List<String>): String? = mavenCoreJarNames
    .filter { name -> name.startsWith(MAVEN_CORE_PREFIX) }
    .map { name -> name.removePrefix(MAVEN_CORE_PREFIX).removeSuffix(JAR_SUFFIX) }
    .filter { version -> version.firstOrNull()?.isDigit() == true }
    .minOrNull()

/** The regular files (after following links) in [directory] whose names match [glob]; none when it cannot be listed. */
private fun listRegularFiles(directory: Path, glob: String): List<Path> {
    if (!Files.isDirectory(directory)) return emptyList()
    return try {
        Files.newDirectoryStream(directory, glob).use { entries -> entries.filter { Files.isRegularFile(it) } }
    } catch (e: IOException) {
        logger.debug(e) { "Cannot list $directory" }
        emptyList()
    } catch (e: DirectoryIteratorException) {
        logger.debug(e) { "Cannot list $directory" }
        emptyList()
    }
}

/** [file] as UTF-8 text, or null when it cannot be read, is not UTF-8 or is larger than [MAX_CONFIG_BYTES]. */
private fun readSmallText(file: Path): String? = try {
    if (Files.size(file) > MAX_CONFIG_BYTES) null else Files.readString(file)
} catch (e: IOException) {
    logger.debug(e) { "Cannot read $file" }
    null
} catch (e: SecurityException) {
    logger.debug(e) { "Cannot read $file" }
    null
}

private fun realPathOrNull(path: Path): Path? = try {
    path.toRealPath()
} catch (ignored: IOException) {
    null
}

/** Splits one value into arguments; see [MavenLauncher.tokenize]. */
private class ArgumentSplitter(private val value: String, private val posix: Boolean) {
    private val arguments = mutableListOf<String>()
    private val current = StringBuilder()
    private var inArgument = false
    private var index = 0

    fun split(): List<String> {
        while (index < value.length) {
            val char = value[index]
            index++
            when {
                char.isWhitespace() -> endArgument()
                char == DOUBLE_QUOTE -> readQuoted(DOUBLE_QUOTE)
                char == SINGLE_QUOTE && posix -> readQuoted(SINGLE_QUOTE)
                char == BACKSLASH && posix -> appendEscaped()
                else -> append(char)
            }
        }
        endArgument()
        return arguments
    }

    /** Reads up to the closing [quote]. Inside double quotes a POSIX backslash escapes only `"` and itself. */
    private fun readQuoted(quote: Char) {
        inArgument = true
        while (index < value.length) {
            val char = value[index]
            index++
            if (char == quote) return
            val next = value.getOrNull(index)
            val escapesNext = posix && quote == DOUBLE_QUOTE && char == BACKSLASH
            if (escapesNext && (next == DOUBLE_QUOTE || next == BACKSLASH)) {
                appendEscaped()
            } else {
                current.append(char)
            }
        }
    }

    /** Appends the character after a backslash literally; a trailing backslash is dropped, as in a shell. */
    private fun appendEscaped() {
        inArgument = true
        if (index < value.length) {
            current.append(value[index])
            index++
        }
    }

    private fun append(char: Char) {
        inArgument = true
        current.append(char)
    }

    private fun endArgument() {
        if (inArgument) {
            arguments += current.toString()
            current.clear()
            inArgument = false
        }
    }
}
