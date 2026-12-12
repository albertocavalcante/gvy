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

/**
 * Select the form of a Windows path that Java can decode.
 *
 * OpenJDK's Windows launcher converts its UTF-16 command line with the ANSI code page, so a path containing other
 * characters reaches Java corrupted (#1817). Such a path is passed as its 8.3 alias instead. Returns null when neither
 * form is representable; the caller must then fail rather than pass a path Java would corrupt.
 */
internal fun javaDecodablePath(
    path: String,
    representable: (String) -> Boolean,
    shortPath: (String) -> String?,
): String? = if (representable(path)) path else shortPath(path)?.takeIf(representable)
