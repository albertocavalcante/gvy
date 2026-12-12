// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.launcher

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun `the JAR index addresses the JAR in the Java command`() {
        assertEquals("/app/gvy.jar", javaCommand(listOf("x"), null, "/app/gvy.jar")[JAR_ARGUMENT_INDEX])
    }

    @Test
    fun `an ANSI-representable path is passed unchanged without a short-name lookup`() {
        val path = "C:\\Program Files\\gvy\\gvy.jar"
        assertEquals(JavaPathSelection.Use(path), javaDecodablePath(path, { true }) { error("unexpected lookup") })
    }

    @Test
    fun `a path outside the ANSI code page is passed as its representable short alias`() {
        val short = "C:\\Users\\5A3F~1\\gvy.jar"
        assertEquals(
            JavaPathSelection.Use(short),
            javaDecodablePath(UNICODE_JAR, ::ascii) { ShortPathLookup.Found(UNICODE_JAR, short) },
        )
    }

    @Test
    fun `a volume without 8_3 names is refused as having no alias`() {
        // GetShortPathNameW returns the long component unchanged when no alias is stored.
        assertEquals(
            NO_ALIAS,
            javaDecodablePath(UNICODE_JAR, ::ascii) { ShortPathLookup.Found(UNICODE_JAR, UNICODE_JAR) },
        )
        // A case-only difference is not an alias, and a partial alias still leaves the unrepresentable parent.
        assertEquals(
            NO_ALIAS,
            javaDecodablePath(UNICODE_JAR, ::ascii) {
                ShortPathLookup.Found(UNICODE_JAR, "C:\\USERS\\\u4e16\u754c \u03bb\\GVY~1.JAR")
            },
        )
    }

    @Test
    fun `an extended prefix on only one side does not hide a missing alias`() {
        val extended = "\\\\?\\$UNICODE_JAR"
        assertEquals(NO_ALIAS, javaDecodablePath(extended, ::ascii) { ShortPathLookup.Found(extended, UNICODE_JAR) })
        val unc = "\\\\?\\UNC\\server\\share\\\u4e16\u754c\\gvy.jar"
        assertEquals(
            NO_ALIAS,
            javaDecodablePath(unc, ::ascii) {
                ShortPathLookup.Found(unc, "\\\\server\\share\\\u4e16\u754c\\gvy.jar")
            },
        )
        val alias = "C:\\Users\\\u03a3~1\\gvy.jar"
        assertEquals(
            JavaPathSelection.Refuse(JavaPathRefusal.AliasNotRepresentable(alias)),
            javaDecodablePath("\\\\?\\$GREEK_JAR", ::ascii) { ShortPathLookup.Found("\\\\?\\$GREEK_JAR", alias) },
        )
    }

    @Test
    fun `an alias that is still outside the code page is refused as not representable`() {
        // A Greek user name on cp1252: the OEM-generated alias keeps a character cp1252 cannot hold.
        val alias = "C:\\Users\\\u03a3~1\\gvy.jar"
        assertEquals(
            JavaPathSelection.Refuse(JavaPathRefusal.AliasNotRepresentable(alias)),
            javaDecodablePath(GREEK_JAR, ::ascii) { ShortPathLookup.Found(GREEK_JAR, alias) },
        )
    }

    @Test
    fun `a failed lookup reports the Win32 error`() {
        assertEquals(
            JavaPathSelection.Refuse(JavaPathRefusal.LookupFailed(5u)),
            javaDecodablePath(UNICODE_JAR, ::ascii) { ShortPathLookup.Failed(5u) },
        )
    }

    @Test
    fun `each refusal names its own remedy`() {
        fun message(reason: JavaPathRefusal) =
            javaPathFailureMessage("Server JAR", UNICODE_JAR, 1252u, "Move it", reason)

        val noAlias = message(JavaPathRefusal.NoAlias)
        assertTrue("no 8.3 short name, so Java cannot open it: $UNICODE_JAR" in noAlias, noAlias)
        assertTrue("fsutil 8dot3name" in noAlias, noAlias)

        val unrepresentable = message(JavaPathRefusal.AliasNotRepresentable("C:\\\u03a3~1\\gvy.jar"))
        assertTrue("is outside that code page too" in unrepresentable, unrepresentable)
        assertTrue("\u03a3~1" in unrepresentable, unrepresentable)
        assertTrue("UTF-8 system code page" in unrepresentable && "#1741" in unrepresentable, unrepresentable)
        assertFalse("fsutil" in unrepresentable, unrepresentable)
        assertFalse("no 8.3 short name" in unrepresentable, unrepresentable)

        val failed = message(JavaPathRefusal.LookupFailed(5u))
        assertTrue("failed with Windows error 5" in failed, failed)
        assertFalse("fsutil" in failed || "no 8.3 short name" in failed, failed)
        assertTrue(listOf(noAlias, unrepresentable, failed).all { "Move it" in it && "issues/1817" in it })
    }

    @Test
    fun `a runtime path outside the code page warns with every remedy`() {
        val warning = javaRuntimeWarning("C:\\\u4e16\u754c\\jdk\\bin\\java.exe", 1252u, ::ascii)
        requireNotNull(warning)
        assertTrue("\u4e16\u754c" in warning && "code page 1252" in warning, warning)
        assertTrue("UnsatisfiedLinkError" in warning && "net.dll" in warning, warning)
        assertTrue("GVY_JAVA_HOME" in warning && "UTF-8 system code page" in warning && "#1741" in warning, warning)
        assertFalse("fsutil" in warning, warning)
    }

    @Test
    fun `a representable runtime path does not warn`() {
        assertNull(javaRuntimeWarning("C:\\jdk\\bin\\java.exe", 1252u, ::ascii))
    }

    private fun ascii(path: String): Boolean = path.all { it.code < ASCII_LIMIT }

    private companion object {
        const val ASCII_LIMIT = 0x80
        const val UNICODE_JAR = "C:\\Users\\\u4e16\u754c \u03bb\\gvy.jar"
        const val GREEK_JAR = "C:\\Users\\\u03a3\u03bf\u03c6\u03af\u03b1\\gvy.jar"
        val NO_ALIAS = JavaPathSelection.Refuse(JavaPathRefusal.NoAlias)
    }
}
