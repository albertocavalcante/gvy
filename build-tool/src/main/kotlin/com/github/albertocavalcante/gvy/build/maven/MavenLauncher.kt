// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

private const val CLASSWORLDS_PREFIX = "plexus-classworlds-"
private const val MAVEN_CORE_PREFIX = "maven-core-"
private const val JAR_SUFFIX = ".jar"
private const val SINGLE_QUOTE = '\''
private const val DOUBLE_QUOTE = '"'
private const val BACKSLASH = '\\'

private val logger = KotlinLogging.logger {}

/**
 * An installed Maven distribution. [directory] and [classworldsJar] are real paths, and [version] comes from the name
 * of the distribution's `lib/maven-core-<version>.jar`.
 */
internal data class MavenHome(val directory: Path, val classworldsJar: Path, val version: String) {
    /** The leading number of [version]; a found distribution always has one. */
    val majorVersion: Int
        get() = version.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
}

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
 * on Windows, and the server never starts one. Everything here is pure except [findMavenHome], [baseDirectory] and
 * [readJvmConfig], which read the file system.
 */
internal object MavenLauncher {
    private const val CLASSWORLDS_LAUNCHER = "org.codehaus.plexus.classworlds.launcher.Launcher"
    private const val MAVEN_4_MAIN_CLASS = "org.apache.maven.cling.MavenCling"
    private const val MAVEN_4_MAJOR = 4
    private const val PROJECT_BASEDIR_VARIABLE = "\${MAVEN_PROJECTBASEDIR}"

    /**
     * The first valid Maven home reached from a `PATH` entry, in order. [pathValue] is split with the separator of the
     * system [windows] describes. Blank and relative entries are skipped, and so is [workingDirectory], so a workspace
     * cannot stand in for an installed Maven. In each directory only the existence of `mvn` (`mvn.cmd` on Windows)
     * matters; the script is never started. An invalid home is skipped and the walk continues.
     */
    fun findMavenHome(pathValue: String?, workingDirectory: Path, windows: Boolean): MavenHome? {
        val separator = if (windows) ';' else ':'
        val scriptName = if (windows) "mvn.cmd" else "mvn"
        for (entry in pathValue.orEmpty().split(separator)) {
            val directory = pathEntryDirectory(entry) ?: continue
            val script = directory.resolve(scriptName)
            val isCandidate = !isWorkingDirectory(directory, workingDirectory) && Files.isRegularFile(script)
            val home = if (isCandidate) homeOfScript(script) else null
            if (home != null) return home
        }
        return null
    }

    /** The `java` (`java.exe` on Windows) of the Java installation at [javaHome]. */
    fun javaExecutable(javaHome: Path, windows: Boolean): Path {
        val name = if (windows) "java.exe" else "java"
        return javaHome.resolve("bin").resolve(name)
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

    /** The content of [baseDirectory]`/.mvn/jvm.config`, or null when there is no such file. */
    fun readJvmConfig(baseDirectory: Path): String? {
        val file = baseDirectory.resolve(".mvn").resolve("jvm.config")
        return if (Files.isRegularFile(file)) Files.readString(file) else null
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
     * The command that starts [home] with [arguments], in the order Maven's `mvn` script uses. Maven 4 and later also
     * name their main class, and load JLine's native library instead of Jansi's.
     */
    fun command(home: MavenHome, options: MavenLaunchOptions, arguments: List<String>): List<String> {
        val directory = home.directory
        val lib = directory.resolve("lib")
        val maven4 = home.majorVersion >= MAVEN_4_MAJOR
        val nativeLibraryProperty = if (maven4) {
            "-Dlibrary.jline.path=${lib.resolve("jline-native")}"
        } else {
            "-Dlibrary.jansi.path=${lib.resolve("jansi-native")}"
        }
        return buildList {
            add(options.javaExecutable.toString())
            addAll(options.jvmConfigArguments)
            addAll(options.mavenOptsArguments)
            add("-classpath")
            add(home.classworldsJar.toString())
            add("-Dclassworlds.conf=${directory.resolve("bin").resolve("m2.conf")}")
            add("-Dmaven.home=$directory")
            if (maven4) add("-Dmaven.mainClass=$MAVEN_4_MAIN_CLASS")
            add(nativeLibraryProperty)
            add("-Dmaven.multiModuleProjectDirectory=${options.baseDirectory}")
            add(CLASSWORLDS_LAUNCHER)
            addAll(options.mavenArgsArguments)
            addAll(arguments)
        }
    }
}

/** The absolute directory a `PATH` entry names, or null for a blank, relative or malformed entry. */
private fun pathEntryDirectory(entry: String): Path? {
    val trimmed = entry.trim().removeSurrounding("\"")
    if (trimmed.isEmpty()) return null
    val path = try {
        Path.of(trimmed)
    } catch (ignored: InvalidPathException) {
        return null
    }
    return path.takeIf { it.isAbsolute }
}

private fun isWorkingDirectory(directory: Path, workingDirectory: Path): Boolean {
    val working = workingDirectory.toAbsolutePath().normalize()
    if (directory.normalize() == working) return true
    return try {
        Files.isSameFile(directory, working)
    } catch (ignored: IOException) {
        false
    }
}

/**
 * The Maven home a found `mvn` script belongs to: the parent of the `bin` directory that holds its real path, or the
 * `libexec` directory below that parent (Homebrew's layout).
 */
private fun homeOfScript(script: Path): MavenHome? {
    val distribution = realPathOrNull(script)?.parent?.parent ?: return null
    for (candidate in listOf(distribution, distribution.resolve("libexec"))) {
        val home = validHome(candidate)
        if (home != null) return home
        logger.debug { "Skipping $candidate: not a complete Maven installation" }
    }
    return null
}

/**
 * [candidate] as a Maven home, when it holds exactly one `boot/plexus-classworlds-*.jar`, a `bin/m2.conf` and one
 * `lib/maven-core-<version>.jar`, each a regular file whose real path stays inside the home.
 */
private fun validHome(candidate: Path): MavenHome? {
    val home = realPathOrNull(candidate)?.takeIf { Files.isDirectory(it) } ?: return null
    val classworldsJar = singleJarInside(home.resolve("boot"), CLASSWORLDS_PREFIX, home)
    val hasM2Conf = regularFileInside(home.resolve("bin").resolve("m2.conf"), home) != null
    val version = mavenCoreVersion(home)
    if (classworldsJar == null || !hasM2Conf || version == null) return null
    return MavenHome(home, classworldsJar, version)
}

private fun mavenCoreVersion(home: Path): String? {
    val jar = singleJarInside(home.resolve("lib"), MAVEN_CORE_PREFIX, home) ?: return null
    val version = jar.fileName.toString().removePrefix(MAVEN_CORE_PREFIX).removeSuffix(JAR_SUFFIX)
    return version.takeIf { it.firstOrNull()?.isDigit() == true }
}

/** The real path of the only regular file named `<prefix>*.jar` in [directory], when it stays inside [home]. */
private fun singleJarInside(directory: Path, prefix: String, home: Path): Path? {
    if (!Files.isDirectory(directory)) return null
    val matches = try {
        Files.newDirectoryStream(directory, "$prefix*$JAR_SUFFIX").use { entries ->
            entries.filter { Files.isRegularFile(it) }
        }
    } catch (e: IOException) {
        logger.debug(e) { "Cannot list $directory" }
        return null
    }
    return matches.singleOrNull()?.let { jar -> regularFileInside(jar, home) }
}

/** The real path of [path] when it is a regular file inside [home], itself a real path. */
private fun regularFileInside(path: Path, home: Path): Path? {
    val real = realPathOrNull(path) ?: return null
    return real.takeIf { Files.isRegularFile(it) && it.startsWith(home) }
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
