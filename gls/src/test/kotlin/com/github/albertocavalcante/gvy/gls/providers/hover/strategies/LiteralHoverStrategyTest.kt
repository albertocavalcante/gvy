// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.strategies

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContentGenerator
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Tests for contextual literal hover behavior via [LiteralHoverStrategy].
 *
 * Plain literals stay quiet (return null), while contextual literals (hex/binary/octal integers,
 * Unicode escapes, slashy/dollar-slashy regexes, and GString map keys) surface useful cards.
 */
class LiteralHoverStrategyTest {

    private val compilationService = GroovyCompilationService()
    private val documentProvider = DocumentProvider()

    private val semantics = GroovySemantics(
        compilationService.classpathService.getTypeLookup(),
    )
    private val contentGenerator = HoverContentGenerator(semantics)
    private val hoverProvider = HoverProvider(compilationService, documentProvider, contentGenerator)

    private suspend fun hoverAt(name: String, code: String, position: Position) = run {
        val uri = URI.create("file:///$name.groovy")
        documentProvider.put(uri, code)
        compilationService.compile(uri, code)
        hoverProvider.provideHover(uri.toString(), position)
    }

    @Test
    fun `plain string, integer, decimal, boolean, null, list, map, and GString literals return null`(): Unit = runTest {
        assertNull(hoverAt("plain-string", "def message = \"Hello, World!\"", Position(0, 18)))
        assertNull(hoverAt("plain-int", "def count = 42", Position(0, 13)))
        assertNull(hoverAt("plain-decimal", "def pi = 3.14159", Position(0, 11)))
        assertNull(hoverAt("plain-bool-true", "def enabled = true", Position(0, 15)))
        assertNull(hoverAt("plain-bool-false", "def disabled = false", Position(0, 16)))
        assertNull(hoverAt("plain-null", "def nothing = null", Position(0, 15)))
        assertNull(hoverAt("plain-list", "def numbers = [1, 2, 3]", Position(0, 15)))
        assertNull(hoverAt("plain-map", "def person = [name: \"Alice\"]", Position(0, 14)))
        assertNull(hoverAt("plain-gstring", "def name = 'Alice'\ndef g = \"Hello \${name}!\"", Position(1, 10)))
    }

    @Test
    fun `hex, binary, and octal integer literals surface base-converted values`(): Unit = runTest {
        val hex = assertNotNull(hoverAt("hex-lit", "def mask = 0xFF", Position(0, 12)))
        assertEquals(MarkupKind.MARKDOWN, hex.contents.right.kind)
        assertContains(hex.contents.right.value, "hex literal")
        assertContains(hex.contents.right.value, "0xFF")
        assertContains(hex.contents.right.value, "255")

        val bin = assertNotNull(hoverAt("bin-lit", "def bits = 0b1010", Position(0, 12)))
        assertContains(bin.contents.right.value, "binary literal")
        assertContains(bin.contents.right.value, "0b1010")
        assertContains(bin.contents.right.value, "10")
        assertContains(bin.contents.right.value, "0xA")

        val oct = assertNotNull(hoverAt("oct-lit", "def mode = 0755", Position(0, 12)))
        assertContains(oct.contents.right.value, "octal literal")
        assertContains(oct.contents.right.value, "0755")
        assertContains(oct.contents.right.value, "493")
    }

    @Test
    fun `string literal with Unicode escape decodes code points`(): Unit = runTest {
        val code = """def word = "caf\u00E9""""
        val hover = assertNotNull(hoverAt("unicode-lit", code, Position(0, 15)))

        assertContains(hover.contents.right.value, "unicode escape")
        assertContains(hover.contents.right.value, "U+00E9")
        assertContains(hover.contents.right.value, "é")
    }

    @Test
    fun `slashy and dollar-slashy regex literals surface regex card`(): Unit = runTest {
        val slashy = assertNotNull(hoverAt("slashy-lit", """def p = /\d+/""", Position(0, 10)))
        assertContains(slashy.contents.right.value, "regex")
        assertContains(slashy.contents.right.value, "Valid regex")
        assertContains(slashy.contents.right.value, """/\d+/""")

        val dollarSlashy = assertNotNull(hoverAt("dollar-slashy-lit", """def p = $/a/b/$""", Position(0, 11)))
        assertContains(dollarSlashy.contents.right.value, "regex")
        assertContains(dollarSlashy.contents.right.value, "Valid regex")
        assertContains(dollarSlashy.contents.right.value, """$/a/b/$""")
    }

    @Test
    fun `GString map key surfaces equality hazard warning`(): Unit = runTest {
        val code = "def k = 'id'\ndef m = [\"key_\$k\": 1]"
        val hover = assertNotNull(hoverAt("gstring-key", code, Position(1, 10)))

        assertContains(hover.contents.right.value, "GString map key")
        assertContains(hover.contents.right.value, ".toString()")
    }

    @Test
    fun `zero is not treated as octal while negative and underscored radix literals are supported`(): Unit = runTest {
        assertNull(hoverAt("plain-zero", "def z = 0", Position(0, 8)))
        assertNull(hoverAt("plain-zero-long", "def z = 0L", Position(0, 8)))

        val negHex = assertNotNull(hoverAt("neg-hex", "def n = -0xFF", Position(0, 10)))
        assertContains(negHex.contents.right.value, "hex literal")
        assertContains(negHex.contents.right.value, "-255")

        val negBin = assertNotNull(hoverAt("neg-bin", "def n = -0b1010", Position(0, 11)))
        assertContains(negBin.contents.right.value, "binary literal")
        assertContains(negBin.contents.right.value, "-10")

        val negOct = assertNotNull(hoverAt("neg-oct", "def n = -0755", Position(0, 10)))
        assertContains(negOct.contents.right.value, "octal literal")
        assertContains(negOct.contents.right.value, "-493")

        val underscored = assertNotNull(hoverAt("underscore-hex", "def u = 0xFF_FF", Position(0, 10)))
        assertContains(underscored.contents.right.value, "hex literal")
        assertContains(underscored.contents.right.value, "65535")
    }

    @Test
    fun `emoji before hex literal on the same line slices accurately using code points`(): Unit = runTest {
        val code = """def icon = "🚀"; def mask = 0xFF"""
        val hover = assertNotNull(hoverAt("emoji-hex", code, Position(0, code.indexOf("0xFF") + 1)))

        assertContains(hover.contents.right.value, "hex literal")
        assertContains(hover.contents.right.value, "0xFF")
        assertContains(hover.contents.right.value, "255")
    }

    @Test
    fun `interpolated hex literal inside GString and map key shows hex card instead of being swallowed`(): Unit =
        runTest {
            val plainGString = """def s = "mask=${'$'}{0xFF}""""
            val plainHex = assertNotNull(
                hoverAt("gstring-interp-hex", plainGString, Position(0, plainGString.indexOf("0xFF") + 1)),
            )
            assertContains(plainHex.contents.right.value, "hex literal")
            assertContains(plainHex.contents.right.value, "255")

            val mapKeyGString = """def m = ["k_${'$'}{0xFF}": 1]"""
            val mapKeyHex = assertNotNull(
                hoverAt("gstring-key-interp-hex", mapKeyGString, Position(0, mapKeyGString.indexOf("0xFF") + 1)),
            )
            assertContains(mapKeyHex.contents.right.value, "hex literal")
            assertContains(mapKeyHex.contents.right.value, "255")
        }

    @Test
    fun `backtick unicode escape uses safe inline code span and escaped backslash-u is ignored`(): Unit = runTest {
        val backtickCode = """def bt = "\u0060""""
        val backtickHover = assertNotNull(hoverAt("unicode-backtick", backtickCode, Position(0, 12)))
        assertContains(backtickHover.contents.right.value, "unicode escape")
        assertContains(backtickHover.contents.right.value, "`` ` ``")
        assertContains(backtickHover.contents.right.value, "U+0060")

        val escapedBackslash = """def raw = '\\u0041'"""
        assertNull(hoverAt("escaped-backslash-u", escapedBackslash, Position(0, 13)))
    }

    @Test
    fun `multi-line slashy regex longer than 256 chars is still detected as regex`(): Unit = runTest {
        val longBody = "a".repeat(280)
        val code = "def r = /\n$longBody\n/"
        val hover = assertNotNull(hoverAt("long-multiline-regex", code, Position(1, 10)))

        assertContains(hover.contents.right.value, "regex")
        assertContains(hover.contents.right.value, "Valid regex")
        assertContains(hover.contents.right.value, "…")
    }

    @Test
    fun `unicode escape beyond 256-char preview limit is still detected`(): Unit = runTest {
        val longPrefix = "a".repeat(260)
        val singleLine = """def s = "$longPrefix\u00E9""""
        val singleHover = assertNotNull(hoverAt("long-unicode-single", singleLine, Position(0, 12)))
        assertContains(singleHover.contents.right.value, "unicode escape")
        assertContains(singleHover.contents.right.value, "U+00E9")
        assertContains(singleHover.contents.right.value, "é")

        val multiLine = "def m = '''\n$longPrefix\n\\u00E9\n'''"
        val multiHover = assertNotNull(hoverAt("long-unicode-multi", multiLine, Position(1, 12)))
        assertContains(multiHover.contents.right.value, "unicode escape")
        assertContains(multiHover.contents.right.value, "U+00E9")
    }
}
