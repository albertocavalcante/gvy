// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import java.nio.file.Path

private const val JAVA_7 = 7
private const val JAVA_8 = 8
private const val JAVA_17 = 17
private const val FIRST_JAVA_WITH_NATIVE_ACCESS = 17
private const val MAIN_CLASS_PROPERTY = "maven.mainClass"
private const val CLING_PACKAGE = "org.apache.maven.cling."
private const val BRACED_BASEDIR_VARIABLE = "\${MAVEN_PROJECTBASEDIR}"
private const val PLAIN_BASEDIR_VARIABLE = "\$MAVEN_PROJECTBASEDIR"
private const val JVM_CONFIG_SEPARATORS = " \t\r\n"
private const val ENVIRONMENT_SEPARATORS = " \t\n"
private const val MAVEN_4_MAJOR = 4
private const val WINDOWS_COMMENT_START = ';'
private const val MAVEN_4_COMMENT_START = '#'
private const val MAVEN_4_SEPARATOR = ' '
private const val SINGLE_QUOTE = '\''
private const val DOUBLE_QUOTE = '"'
private const val LAST_CONTROL_OR_SPACE = ' '
private val UNKNOWN_VERSION = MavenVersion(major = 3, minor = 9, patch = 0)
private val VERSION_3_5_0 = MavenVersion(major = 3, minor = 5, patch = 0)
private val VERSION_3_5_1 = MavenVersion(major = 3, minor = 5, patch = 1)
private val VERSION_3_9_0 = MavenVersion(major = 3, minor = 9, patch = 0)
private val VERSION_3_9_10 = MavenVersion(major = 3, minor = 9, patch = 10)
private val VERSION_3_10_0 = MavenVersion(major = 3, minor = 10, patch = 0)
private val VERSION_3_10_1 = MavenVersion(major = 3, minor = 10, patch = 1)
private val VERSION_PATTERN = Regex("""^(\d+)\.(\d+)(?:\.(\d+))?""")
private val JVM_CONFIG_SEPARATOR = Regex("[$JVM_CONFIG_SEPARATORS]+")
private val ENVIRONMENT_SEPARATOR = Regex("[$ENVIRONMENT_SEPARATORS]+")

/**
 * The Maven release lines whose `mvn` scripts differ in the command they build. [displayName] names the line for
 * people, and [minimumJava] is the lowest Java major version the line runs on.
 */
internal enum class MavenReleaseLine(val displayName: String, val minimumJava: Int) {
    MAVEN_3_3("3.3", JAVA_7),
    MAVEN_3_5("3.5-3.8", JAVA_7),
    MAVEN_3_9("3.9", JAVA_8),
    MAVEN_3_10("3.10", JAVA_8),
    MAVEN_4("4.0", JAVA_17),
}

/** The native-library system properties a release's script passes after `-Dmaven.home`. */
internal enum class NativeLibrary {
    /** None: Maven 3.3 and 3.5.0, and 3.10.1 and later. */
    NONE,

    /** `-Dlibrary.jansi.path`. */
    JANSI,

    /** `-Dlibrary.jline.path`. */
    JLINE,

    /** `-Dlibrary.jline.path` and the pipe creation mode of Maven 3.10.0. */
    JLINE_WITH_PIPE_MODE,
}

/** When a release's script adds `--enable-native-access=ALL-UNNAMED`. */
internal enum class NativeAccess {
    NEVER,

    /** Only when the JVM accepts the flag: the scripts probe it, and the launcher goes by the Java version. */
    WHEN_SUPPORTED,
    ALWAYS,
}

/** How a release's script reads `MAVEN_ARGS` on POSIX systems. */
internal enum class MavenArgsSyntax {
    /** The release does not read `MAVEN_ARGS`. */
    IGNORED,

    /** An unquoted shell expansion: split on white space, quotes stay literal. */
    WHITESPACE,

    /** The script's own word parser of Maven 3.10.1 and later: single and double quotes group a word. */
    SCRIPT_QUOTES,
}

/** A Maven version's leading `major.minor.patch` numbers; a qualifier such as `-rc-7` is ignored. */
private data class MavenVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<MavenVersion> {
    override fun compareTo(other: MavenVersion): Int =
        compareValuesBy(this, other, MavenVersion::major, MavenVersion::minor, MavenVersion::patch)
}

/** What a `.mvn/jvm.config` holds that a newer release line would treat specially but this line passes literally. */
internal enum class LiteralJvmConfig {
    /** Comment lines, and `${MAVEN_PROJECTBASEDIR}` or `$MAVEN_PROJECTBASEDIR`: only Maven 4 supports both. */
    COMMENTS_AND_VARIABLE,

    /** Comment lines: Maven 3.10 replaces the variable but still passes comments to Java. */
    COMMENTS,
}

/**
 * What differs between the `mvn` scripts of the Maven release lines, read from the scripts and `m2.conf` files of the
 * releases themselves. [select] chooses the profile of an installed Maven; the other functions split the launch
 * options the way that release's script does. [MavenLauncher.command] is the only place that orders arguments.
 * `MAVEN_DEBUG_OPTS` and `MAVEN_BASEDIR` are never read.
 *
 * Pre-releases are started as their final release. The 4.0 profile follows 4.0.0-rc-6 and rc-7, whose scripts and
 * `JvmConfigParser` are identical; earlier 4.0 pre-releases (rc-3 to rc-5) read `jvm.config` and `MAVEN_ARGS`
 * differently and are started the same way, which is approximate. The same goes for 3.10.0-rc-1, which does not yet
 * replace the base directory in `jvm.config`.
 *
 * Maven 3.3.x to 3.5.2 keep a carriage return of a CRLF `jvm.config` inside the last argument of a line; this profile
 * separates arguments at it on every release, a deliberate deviation for those old releases.
 *
 * Not reproduced: pathname expansion of the unquoted `MAVEN_OPTS`, `MAVEN_ARGS` and `jvm.config` text on POSIX; `$`
 * expansion in Maven 4's `eval` (its arguments are used as the parser returns them); `cmd.exe` special characters and
 * delayed-expansion `!` in `mvn.cmd`; sed metacharacters (`&`, `|`, `\`) in a Maven 3.10 base directory.
 */
internal data class MavenLaunchProfile(
    val line: MavenReleaseLine,
    val nativeLibrary: NativeLibrary,
    val nativeAccess: NativeAccess,
    val mavenArgs: MavenArgsSyntax,
) {
    /**
     * What [content] holds that this profile passes to Java literally although a newer line treats it specially, or
     * null: Maven 4 never; Maven 3.10 for a comment line; Maven 3.3 to 3.9 for a comment line or a base directory
     * variable. A comment line is one whose first non-blank character is `#`.
     */
    fun literalJvmConfig(content: String): LiteralJvmConfig? {
        val hasComment = content.lines().any { line -> line.trimStart().startsWith(MAVEN_4_COMMENT_START) }
        val hasVariable = BRACED_BASEDIR_VARIABLE in content || PLAIN_BASEDIR_VARIABLE in content
        return when {
            line == MavenReleaseLine.MAVEN_4 -> null
            line == MavenReleaseLine.MAVEN_3_10 -> LiteralJvmConfig.COMMENTS.takeIf { hasComment }
            hasComment || hasVariable -> LiteralJvmConfig.COMMENTS_AND_VARIABLE
            else -> null
        }
    }

    /** Whether the script puts `MAVEN_OPTS` before `.mvn/jvm.config`, as Maven 4's does. */
    val mavenOptsFirst: Boolean get() = line == MavenReleaseLine.MAVEN_4

    /** Whether the script names the main class with `-Dmaven.mainClass`, as Maven 4's does. */
    val namesMainClass: Boolean get() = line == MavenReleaseLine.MAVEN_4

    /** Whether the script adds `--enable-native-access=ALL-UNNAMED` for a JVM of [javaMajorVersion] (null: unknown). */
    fun addsNativeAccess(javaMajorVersion: Int?): Boolean = when (nativeAccess) {
        NativeAccess.NEVER -> false
        NativeAccess.ALWAYS -> true
        NativeAccess.WHEN_SUPPORTED -> javaMajorVersion != null && javaMajorVersion >= FIRST_JAVA_WITH_NATIVE_ACCESS
    }

    /** The native-library system properties for the Maven `lib` directory [lib]. */
    fun nativeLibraryArguments(lib: Path): List<String> {
        val jansi = "-Dlibrary.jansi.path=${lib.resolve("jansi-native")}"
        val jline = "-Dlibrary.jline.path=${lib.resolve("jline-native")}"
        return when (nativeLibrary) {
            NativeLibrary.NONE -> emptyList()
            NativeLibrary.JANSI -> listOf(jansi)
            NativeLibrary.JLINE -> listOf(jline)
            NativeLibrary.JLINE_WITH_PIPE_MODE ->
                listOf(jline, "-Dorg.jline.terminal.exec.redirectPipeCreationMode=native,reflection")
        }
    }

    /**
     * The JVM arguments in a `.mvn/jvm.config` [content], as this release's script on the given system reads it. For
     * Maven 4 (rule E) this is `JvmConfigParser`'s result used as it is: the script evaluates that output once more,
     * but nothing is expanded here.
     */
    fun jvmConfigArguments(content: String, baseDirectory: Path, windows: Boolean): List<String> = when {
        line == MavenReleaseLine.MAVEN_4 -> maven4JvmConfig(content, baseDirectory)
        windows -> windowsJvmConfig(content, baseDirectory, substitute = line == MavenReleaseLine.MAVEN_3_10)
        line == MavenReleaseLine.MAVEN_3_10 ->
            splitOnSeparators(substituteBaseDirectory(content, baseDirectory), JVM_CONFIG_SEPARATOR)
        else -> splitOnSeparators(content, JVM_CONFIG_SEPARATOR)
    }

    /** The arguments in the `MAVEN_OPTS` [value]: shell quoting for Maven 4 on POSIX, else as the script splits it. */
    fun mavenOptsArguments(value: String, windows: Boolean): List<String> = when {
        windows -> MavenLauncher.tokenize(value, windows = true)
        line == MavenReleaseLine.MAVEN_4 -> MavenLauncher.tokenize(value, windows = false)
        else -> splitOnSeparators(value, ENVIRONMENT_SEPARATOR)
    }

    /** The arguments in the `MAVEN_ARGS` [value], none when this release does not read it. */
    fun mavenArgsArguments(value: String, windows: Boolean): List<String> = when {
        mavenArgs == MavenArgsSyntax.IGNORED -> emptyList()
        windows -> MavenLauncher.tokenize(value, windows = true)
        mavenArgs == MavenArgsSyntax.SCRIPT_QUOTES -> ScriptWordSplitter(value).split()
        else -> splitOnSeparators(value, ENVIRONMENT_SEPARATOR)
    }

    companion object {
        /**
         * The profile of the Maven with core jar [version] (null when unknown) and `bin/m2.conf` text [m2Conf]. Maven 4
         * is recognised by a major version of 4 or more, or by its launcher class in `m2.conf`: the release candidates
         * before rc-7 name the class through `maven.mainClass`, later ones name `org.apache.maven.cling` directly. An
         * unknown version of a Maven 3 is treated as 3.9.0. A qualifier is ignored, so a pre-release is started as its
         * final release.
         */
        fun select(version: String?, m2Conf: String): MavenLaunchProfile {
            val parsed = parseVersion(version)
            val maven4 = (parsed != null && parsed.major >= MAVEN_4_MAJOR) ||
                MAIN_CLASS_PROPERTY in m2Conf ||
                CLING_PACKAGE in m2Conf
            return if (maven4) maven4Profile() else maven3Profile(parsed ?: UNKNOWN_VERSION)
        }
    }
}

/** The leading `major.minor[.patch]` numbers of [version], or null when there are none. */
private fun parseVersion(version: String?): MavenVersion? {
    val match = version?.let { text -> VERSION_PATTERN.find(text) } ?: return null
    val (major, minor, patch) = match.groupValues.drop(1).map { digits ->
        digits.ifEmpty { "0" }.toIntOrNull() ?: return null
    }
    return MavenVersion(major, minor, patch)
}

/** [text] with `${MAVEN_PROJECTBASEDIR}` and then `$MAVEN_PROJECTBASEDIR` replaced by [baseDirectory]. */
private fun substituteBaseDirectory(text: String, baseDirectory: Path): String =
    text.replace(BRACED_BASEDIR_VARIABLE, baseDirectory.toString())
        .replace(PLAIN_BASEDIR_VARIABLE, baseDirectory.toString())

/** [text] split at each run of [separator] characters, without empty words and with every quote kept. */
private fun splitOnSeparators(text: String, separator: Regex): List<String> =
    text.split(separator).filter { word -> word.isNotEmpty() }

/**
 * `mvn.cmd` of Maven 3 reads each line with `for /F`: empty lines and lines starting with `;` are dropped, the rest
 * are joined with spaces and split like a Windows command line. Maven 3.10 first replaces the base directory variable
 * in each line ([substitute]).
 */
private fun windowsJvmConfig(content: String, baseDirectory: Path, substitute: Boolean): List<String> {
    val lines = content.lines()
        .filterNot { line -> line.startsWith(WINDOWS_COMMENT_START) }
        .map { line -> if (substitute) substituteBaseDirectory(line, baseDirectory) else line }
    return MavenLauncher.tokenize(lines.joinToString(" "), windows = true)
}

/** Maven 4's `JvmConfigParser.parseJvmConfig`, which both of its scripts run: line by line, comments cut at `#`. */
private fun maven4JvmConfig(content: String, baseDirectory: Path): List<String> = content.lines().flatMap { line ->
    val uncommented = line.substringBefore(MAVEN_4_COMMENT_START).trim { char -> char <= LAST_CONTROL_OR_SPACE }
    splitMaven4Line(substituteBaseDirectory(uncommented, baseDirectory))
}

/**
 * Splits one line of Maven 4's `jvm.config` on spaces outside quotes. Quote characters are dropped, a double quote
 * inside single quotes and a single quote inside double quotes are ordinary, and empty arguments are dropped.
 */
private fun splitMaven4Line(line: String): List<String> {
    val arguments = mutableListOf<String>()
    val current = StringBuilder()
    var inDoubleQuotes = false
    var inSingleQuotes = false
    for (char in line) {
        when {
            char == DOUBLE_QUOTE && !inSingleQuotes -> inDoubleQuotes = !inDoubleQuotes
            char == SINGLE_QUOTE && !inDoubleQuotes -> inSingleQuotes = !inSingleQuotes
            char == MAVEN_4_SEPARATOR && !inDoubleQuotes && !inSingleQuotes -> {
                if (current.isNotEmpty()) arguments += current.toString()
                current.clear()
            }
            else -> current.append(char)
        }
    }
    if (current.isNotEmpty()) arguments += current.toString()
    return arguments
}

/**
 * The `MAVEN_ARGS` parser of the `mvn` script of Maven 3.10.1 and later: words are separated by a space, tab or
 * newline, and a single or double quote opens a group that the same quote closes. Nothing else is interpreted. An empty
 * pair of quotes is an empty word, and an unterminated quote takes the rest of the value into the last word.
 */
private class ScriptWordSplitter(private val value: String) {
    private val words = mutableListOf<String>()
    private val word = StringBuilder()
    private var inWord = false
    private var quote: Char? = null

    fun split(): List<String> {
        for (char in value) {
            if (quote != null) readQuoted(char) else readUnquoted(char)
        }
        endWord()
        return words
    }

    private fun readQuoted(char: Char) {
        if (char == quote) quote = null else word.append(char)
    }

    private fun readUnquoted(char: Char) {
        when {
            char == DOUBLE_QUOTE || char == SINGLE_QUOTE -> {
                quote = char
                inWord = true
            }
            char in ENVIRONMENT_SEPARATORS -> endWord()
            else -> {
                word.append(char)
                inWord = true
            }
        }
    }

    private fun endWord() {
        if (inWord) words += word.toString()
        word.clear()
        inWord = false
    }
}

/** The profile of every Maven 4. */
private fun maven4Profile() = MavenLaunchProfile(
    MavenReleaseLine.MAVEN_4,
    NativeLibrary.JLINE,
    NativeAccess.ALWAYS,
    MavenArgsSyntax.WHITESPACE,
)

/** The profile of a Maven 3 release [version]. */
private fun maven3Profile(version: MavenVersion): MavenLaunchProfile = when {
    version < VERSION_3_5_0 -> MavenLaunchProfile(
        MavenReleaseLine.MAVEN_3_3,
        NativeLibrary.NONE,
        NativeAccess.NEVER,
        MavenArgsSyntax.IGNORED,
    )
    version < VERSION_3_9_0 -> MavenLaunchProfile(
        MavenReleaseLine.MAVEN_3_5,
        if (version >= VERSION_3_5_1) NativeLibrary.JANSI else NativeLibrary.NONE,
        NativeAccess.NEVER,
        MavenArgsSyntax.IGNORED,
    )
    version < VERSION_3_10_0 -> MavenLaunchProfile(
        MavenReleaseLine.MAVEN_3_9,
        NativeLibrary.JANSI,
        if (version >= VERSION_3_9_10) NativeAccess.WHEN_SUPPORTED else NativeAccess.NEVER,
        MavenArgsSyntax.WHITESPACE,
    )
    else -> maven310Profile(version)
}

/** The profile of a Maven 3.10 release [version]. */
private fun maven310Profile(version: MavenVersion): MavenLaunchProfile = if (version >= VERSION_3_10_1) {
    MavenLaunchProfile(
        MavenReleaseLine.MAVEN_3_10,
        NativeLibrary.NONE,
        NativeAccess.NEVER,
        MavenArgsSyntax.SCRIPT_QUOTES,
    )
} else {
    MavenLaunchProfile(
        MavenReleaseLine.MAVEN_3_10,
        NativeLibrary.JLINE_WITH_PIPE_MODE,
        NativeAccess.WHEN_SUPPORTED,
        MavenArgsSyntax.WHITESPACE,
    )
}
