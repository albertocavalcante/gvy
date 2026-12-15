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

private const val CLASSWORLDS_GLOB = "plexus-classworlds-*.jar"
private const val MAVEN_CORE_GLOB = "maven-core*.jar"
private const val MAVEN_CORE_PREFIX = "maven-core-"
private const val UNVERSIONED_MAVEN_CORE = "maven-core.jar"
private const val JAR_SUFFIX = ".jar"
private const val MAIN_CLASS_PROPERTY = "maven.mainClass"
private const val MAX_CONFIG_BYTES = 64 * 1024
private const val SINGLE_QUOTE = '\''
private const val DOUBLE_QUOTE = '"'
private const val BACKSLASH = '\\'

private val logger = KotlinLogging.logger {}

/**
 * An installed Maven distribution. [directory] and [classworldsJar] are real paths. [version] comes from the name of
 * `lib/maven-core-<version>.jar`, or is null when no such name carries a version. [isMaven4] says whether `bin/m2.conf`
 * takes the main class from the `maven.mainClass` property, as Maven 4 does.
 */
internal data class MavenHome(
    val directory: Path,
    val classworldsJar: Path,
    val version: String?,
    val isMaven4: Boolean,
)

/**
 * What the `mvn` script adds around its fixed arguments, each list already split into arguments. [baseDirectory] is
 * the script's `MAVEN_PROJECTBASEDIR`.
 */
internal data class MavenLaunchOptions(
    val javaExecutable: Path,
    val baseDirectory: Path,
    val jvmConfigArguments: List<String> = emptyList(),
    val mavenOptsArguments: List<String> = emptyList(),
    val mavenArgsArguments: List<String> = emptyList(),
)

/**
 * Starts an installed Maven the way its `mvn` script would, but without the script: the script is a Windows batch file
 * on Windows, and the server never starts one. [command], [jvmConfigArguments] and [tokenize] are pure; the others
 * read the file system.
 */
internal object MavenLauncher {
    private const val CLASSWORLDS_LAUNCHER = "org.codehaus.plexus.classworlds.launcher.Launcher"
    private const val MAVEN_4_MAIN_CLASS = "org.apache.maven.cling.MavenCling"
    private const val NATIVE_ACCESS = "--enable-native-access=ALL-UNNAMED"
    private const val PROJECT_BASEDIR_VARIABLE = "\${MAVEN_PROJECTBASEDIR}"

    /**
     * The first usable Maven home reached from a `PATH` entry, in order. [pathValue] is split with the separator of the
     * system [windows] describes, and blank and relative entries are skipped. In each directory only the existence of
     * `mvn` (`mvn.cmd` on Windows) matters; the script is never started. The home is the parent of the `bin` directory
     * holding the script's real path, or the `libexec` directory below it (Homebrew's layout). It needs one
     * `boot/plexus-classworlds-*.jar`, a `bin/m2.conf` and a `lib/maven-core*.jar`, each a regular file after links,
     * which may point elsewhere (Debian links them into `/usr/share/java`).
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
     * The JVM arguments in a `.mvn/jvm.config` [content]: lines whose first non-blank character is `#` are dropped, the
     * rest are joined with spaces and split by [tokenize], and `${MAVEN_PROJECTBASEDIR}` in an argument becomes
     * [baseDirectory]. Replacing after splitting keeps a base directory with spaces in one argument.
     */
    fun jvmConfigArguments(content: String, baseDirectory: Path, windows: Boolean): List<String> {
        val joined = content
            .lines()
            .filterNot { line -> line.trimStart().startsWith("#") }
            .joinToString(" ")
        return tokenize(joined, windows).map { argument ->
            argument.replace(PROJECT_BASEDIR_VARIABLE, baseDirectory.toString())
        }
    }

    /**
     * Splits [value] into arguments on whitespace. Double quotes group text. On POSIX systems single quotes group text
     * literally and a backslash escapes the next character, as in a shell. On Windows a backslash is a path separator
     * and a single quote is an ordinary character, as for `mvn.cmd`.
     */
    fun tokenize(value: String, windows: Boolean): List<String> = ArgumentSplitter(value, posix = !windows).split()

    /**
     * The command that starts [home] with [arguments], in the order Maven's `mvn` script uses. Maven 4 also enables
     * native access, names its main class, and loads JLine's native library instead of Jansi's.
     */
    fun command(home: MavenHome, options: MavenLaunchOptions, arguments: List<String>): List<String> {
        val directory = home.directory
        val lib = directory.resolve("lib")
        val nativeLibraryProperty = if (home.isMaven4) {
            "-Dlibrary.jline.path=${lib.resolve("jline-native")}"
        } else {
            "-Dlibrary.jansi.path=${lib.resolve("jansi-native")}"
        }
        return buildList {
            add(options.javaExecutable.toString())
            addAll(options.jvmConfigArguments)
            addAll(options.mavenOptsArguments)
            if (home.isMaven4) add(NATIVE_ACCESS)
            add("-classpath")
            add(home.classworldsJar.toString())
            add("-Dclassworlds.conf=${directory.resolve("bin").resolve("m2.conf")}")
            add("-Dmaven.home=$directory")
            if (home.isMaven4) add("-Dmaven.mainClass=$MAVEN_4_MAIN_CLASS")
            add(nativeLibraryProperty)
            add("-Dmaven.multiModuleProjectDirectory=${options.baseDirectory}")
            add(CLASSWORLDS_LAUNCHER)
            addAll(options.mavenArgsArguments)
            addAll(arguments)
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
        val home = validHome(candidate, excluded)
        if (home != null) return home
        logger.debug { "Skipping $candidate: not a usable Maven installation" }
    }
    return null
}

private fun validHome(candidate: Path, excluded: List<Path>): MavenHome? {
    val home = realPathOutside(candidate, excluded)?.takeIf { Files.isDirectory(it) } ?: return null
    val classworldsJar = listRegularFiles(home.resolve("boot"), CLASSWORLDS_GLOB)
        .singleOrNull()
        ?.let { jar -> realPathOutside(jar, excluded) }
    val m2Conf = realPathOutside(home.resolve("bin").resolve("m2.conf"), excluded)
        ?.takeIf { Files.isRegularFile(it) }
        ?.let { file -> readSmallText(file) }
    val mavenCoreNames = mavenCoreJarNames(home, excluded)
    if (classworldsJar == null || m2Conf == null || mavenCoreNames.isEmpty()) return null
    return MavenHome(home, classworldsJar, versionOf(mavenCoreNames), isMaven4 = MAIN_CLASS_PROPERTY in m2Conf)
}

/** The names of the usable `lib/maven-core.jar` and `lib/maven-core-*.jar` files of [home]. */
private fun mavenCoreJarNames(home: Path, excluded: List<Path>): List<String> =
    listRegularFiles(home.resolve("lib"), MAVEN_CORE_GLOB)
        .filter { jar -> realPathOutside(jar, excluded) != null }
        .map { jar -> jar.fileName.toString() }
        .filter { name -> name == UNVERSIONED_MAVEN_CORE || name.startsWith(MAVEN_CORE_PREFIX) }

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
