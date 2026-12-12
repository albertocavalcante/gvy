// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.launcher

/** The JVM owns all application command parsing, including the no-argument LSP mode. */
internal fun javaCommand(
    arguments: List<String>,
    javaHome: String?,
    jar: String,
    windows: Boolean = false,
): List<String> {
    val name = if (windows) "java.exe" else "java"
    val java = javaHome?.let {
        if (windows) "${it.trimEnd('/', '\\')}\\bin\\$name" else "${it.trimEnd('/')}/bin/$name"
    } ?: name
    return listOf(java, "-Xmx2g", "-jar", jar) + arguments
}

/** Quote one argument for the Windows C runtime / Java launcher, without invoking a shell. */
internal fun quoteWindowsArgument(argument: String): String = buildString {
    append('"')
    var backslashes = 0
    for (character in argument) {
        when (character) {
            '\\' -> backslashes++
            '"' -> {
                repeat(backslashes * 2 + 1) { append('\\') }
                append('"')
                backslashes = 0
            }
            else -> {
                repeat(backslashes) { append('\\') }
                append(character)
                backslashes = 0
            }
        }
    }
    repeat(backslashes * 2) { append('\\') }
    append('"')
}

/** Index of the JAR path in [javaCommand]. */
internal const val JAR_ARGUMENT_INDEX = 3

/** Outcome of asking the file system for the 8.3 alias of a path. */
internal sealed interface ShortPathLookup {
    /** [absolute] is the full long path that was looked up; [short] is what Windows returned for it. */
    data class Found(val absolute: String, val short: String) : ShortPathLookup

    /** The lookup itself failed with Win32 error [error]. */
    data class Failed(val error: UInt) : ShortPathLookup
}

/** Why no form of a path is decodable by Java. */
internal sealed interface JavaPathRefusal {
    /** The volume stores no 8.3 alias for some component outside the code page. */
    data object NoAlias : JavaPathRefusal

    /** An alias exists, but it still contains characters outside the code page. */
    data class AliasNotRepresentable(val alias: String) : JavaPathRefusal

    data class LookupFailed(val error: UInt) : JavaPathRefusal
}

internal sealed interface JavaPathSelection {
    data class Use(val path: String) : JavaPathSelection

    data class Refuse(val reason: JavaPathRefusal) : JavaPathSelection
}

/**
 * Select the form of a Windows path that Java can decode.
 *
 * OpenJDK's Windows launcher converts its UTF-16 command line with the ANSI code page, so a path containing other
 * characters reaches Java corrupted (#1817). Such a path is passed as its 8.3 alias instead. When neither form is
 * representable the caller must fail rather than pass a path Java would corrupt, and the refusal says why.
 */
internal fun javaDecodablePath(
    path: String,
    representable: (String) -> Boolean,
    shortPath: (String) -> ShortPathLookup,
): JavaPathSelection {
    if (representable(path)) return JavaPathSelection.Use(path)
    return when (val lookup = shortPath(path)) {
        is ShortPathLookup.Failed -> JavaPathSelection.Refuse(JavaPathRefusal.LookupFailed(lookup.error))
        is ShortPathLookup.Found ->
            if (representable(lookup.short)) {
                JavaPathSelection.Use(lookup.short)
            } else {
                JavaPathSelection.Refuse(refusalFor(lookup, representable))
            }
    }
}

/**
 * Windows keeps a long component unchanged when it has no alias, so an unrepresentable component of the result that
 * differs from the original is a real alias that the code page still cannot hold.
 */
private fun refusalFor(lookup: ShortPathLookup.Found, representable: (String) -> Boolean): JavaPathRefusal {
    val absolute = withoutExtendedPrefix(lookup.absolute)
    val short = withoutExtendedPrefix(lookup.short)
    val longParts = absolute.split('\\')
    val shortParts = short.split('\\')
    val aliased = if (longParts.size == shortParts.size) {
        shortParts.indices.any { !representable(shortParts[it]) && !shortParts[it].equals(longParts[it], true) }
    } else {
        !short.equals(absolute, ignoreCase = true)
    }
    return if (aliased) JavaPathRefusal.AliasNotRepresentable(lookup.short) else JavaPathRefusal.NoAlias
}

/** A 260+ character path keeps its `\\?\` prefix while its short form may drop it; compare without either. */
private fun withoutExtendedPrefix(path: String): String = when {
    path.startsWith("\\\\?\\UNC\\") -> "\\\\" + path.removePrefix("\\\\?\\UNC\\")
    path.startsWith("\\\\?\\") -> path.removePrefix("\\\\?\\")
    else -> path
}

/** The failure text for a path that [javaDecodablePath] refused, with a remedy matching the actual cause. */
internal fun javaPathFailureMessage(
    subject: String,
    path: String,
    codePage: UInt,
    remedy: String,
    reason: JavaPathRefusal,
): String {
    val issue = "See https://github.com/albertocavalcante/gvy/issues/1817"
    val prefix = "$subject path has characters outside the Windows ANSI code page $codePage"
    return when (reason) {
        JavaPathRefusal.NoAlias ->
            "$prefix and no 8.3 short name, so Java cannot open it: $path. $remedy, or enable 8.3 names on that " +
                "volume (fsutil 8dot3name) and recreate the directory. $issue"
        is JavaPathRefusal.AliasNotRepresentable ->
            "$prefix, and its 8.3 short name ${reason.alias} is outside that code page too, so Java cannot open " +
                "it: $path. $remedy, or switch Windows to a UTF-8 system code page (Region settings, Administrative " +
                "language settings, Change system locale, Use Unicode UTF-8), or use a gvy-bundled runtime once " +
                "available (#1741). $issue"
        is JavaPathRefusal.LookupFailed ->
            "$prefix and looking up its 8.3 short name failed with Windows error ${reason.error}, so Java cannot " +
                "open it: $path. Resolve that error (for example, 5 is access denied) or $remedy. $issue"
    }
}

/**
 * The warning for a Java runtime whose long path is outside the ANSI code page, or null when there is none.
 *
 * The 8.3 alias lets java.exe start, but the JVM derives java.home from the long path the Windows loader reports for
 * jvm.dll and decodes it with the ANSI code page, so loading its own libraries can still fail (#1817). The launcher
 * warns and still starts Java: some setups work, and the JVM's own error stays visible.
 */
internal fun javaRuntimeWarning(longPath: String, codePage: UInt, representable: (String) -> Boolean): String? =
    if (representable(longPath)) {
        null
    } else {
        "Java runtime path $longPath has characters outside the Windows ANSI code page $codePage. The JVM derives " +
            "java.home from that long path, so it can fail with UnsatisfiedLinkError (for example net.dll). Install " +
            "the JDK, or point GVY_JAVA_HOME at one, under a path using only characters from that code page; or use " +
            "a UTF-8 system code page; or use a gvy-bundled runtime once available (#1741). " +
            "See https://github.com/albertocavalcante/gvy/issues/1817"
    }
