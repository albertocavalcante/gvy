// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.launcher

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LaunchPlanTest {
    @Test
    fun `Windows selects java exe and preserves a home ending in backslash`() {
        assertEquals(
            listOf("C:\\Java Home\\bin\\java.exe", "-Xmx2g", "-jar", "gvy.jar"),
            javaCommand(emptyList(), "C:\\Java Home\\", "gvy.jar", windows = true),
        )
    }

    @Test
    fun `Windows quoting escapes empty arguments quotes and trailing backslashes`() {
        assertEquals("\"\"", quoteWindowsArgument(""))
        assertEquals("\"a b\"", quoteWindowsArgument("a b"))
        assertEquals("\"a\\\"b\"", quoteWindowsArgument("a\"b"))
        assertEquals("\"C:\\a b\\\\\"", quoteWindowsArgument("C:\\a b\\"))
        assertEquals("\"\\\\\\\"\"", quoteWindowsArgument("\\\""))
        assertEquals("\"λ-世界-😀\"", quoteWindowsArgument("λ-世界-😀"))
    }

    @Test
    fun `no application arguments preserves the stdio LSP entry point`() {
        assertEquals(
            listOf("java", "-Xmx2g", "-jar", "/opt/gvy/gvy.jar"),
            javaCommand(emptyList(), null, "/opt/gvy/gvy.jar"),
        )
    }

    @Test
    fun `arguments remain separate and unchanged`() {
        val arguments = listOf("check", "", "a b", "groovy-λ-世界", "a\"b\\c", "$(touch sentinel);*")
        assertEquals(
            listOf("/Java Home/bin/java", "-Xmx2g", "-jar", "/my app/gvy.jar") + arguments,
            javaCommand(arguments, "/Java Home/", "/my app/gvy.jar"),
        )
    }

    @Test
    fun `an ANSI-representable path is passed unchanged without a short-name lookup`() {
        assertEquals(
            "C:\\Program Files\\gvy\\gvy.jar",
            javaDecodablePath("C:\\Program Files\\gvy\\gvy.jar", { true }) { error("unexpected lookup") },
        )
    }

    @Test
    fun `a path outside the ANSI code page is passed as its representable short alias`() {
        val short = "C:\\Users\\5A3F~1\\gvy.jar"
        assertEquals(short, javaDecodablePath(UNICODE_JAR, ::ascii) { if (it == UNICODE_JAR) short else null })
    }

    @Test
    fun `a missing or unrepresentable short alias is unavailable rather than corrupted`() {
        assertNull(javaDecodablePath(UNICODE_JAR, ::ascii) { null })
        // With 8.3 generation disabled, GetShortPathNameW returns the long component unchanged.
        assertNull(javaDecodablePath(UNICODE_JAR, ::ascii) { it })
    }

    private fun ascii(path: String): Boolean = path.all { it.code < ASCII_LIMIT }

    private companion object {
        const val ASCII_LIMIT = 0x80
        const val UNICODE_JAR = "C:\\Users\\世界 λ\\gvy.jar"
    }
}
