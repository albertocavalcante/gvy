// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RegexInjectedHoverTest {

    private suspend fun hoverRegex(
        code: String,
        marker: String,
        isInString: Boolean = true,
    ): com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel? {
        val offset = code.indexOf(marker)
        require(offset >= 0) { "Marker '$marker' not found in: $code" }
        val index = TextIndex(code)
        val context = InjectedHoverContext(
            sourceText = code,
            utf16Offset = offset,
            position = index.positionOf(offset),
            isInComment = false,
            isInString = isInString,
            isJenkinsFile = false,
            textIndex = index,
        )
        return RegexInjectedHover.provideHover(context)
    }

    @Test
    fun `valid pattern operator, slashy, dollar-slashy, and regex RHS strings produce valid regex cards`(): Unit =
        runTest {
            val patternOp = assertNotNull(hoverRegex("""def p = ~/(\d{4})-(\d{2})/""", """\d{4}"""))
            assertEquals(HoverSymbolKind.LITERAL_CONTEXTUAL, patternOp.kind)
            assertEquals("regex", patternOp.provenance?.tags?.single()?.label)
            assertEquals(BadgeTone.TYPE_ACCENT, patternOp.provenance?.tags?.single()?.tone)
            assertEquals("regex", patternOp.signature.language)
            assertEquals(
                "Valid regex · 2 capturing groups",
                patternOp.semanticNotes.single { it.label == "Status" }.value,
            )

            val slashy = assertNotNull(hoverRegex("""def p = /\d+/""", """\d+"""))
            assertEquals("Valid regex", slashy.semanticNotes.single { it.label == "Status" }.value)

            val dollarSlashy = assertNotNull(hoverRegex("""def p = $/a/b/$""", "a/b"))
            assertEquals("Valid regex", dollarSlashy.semanticNotes.single { it.label == "Status" }.value)

            val findOp = assertNotNull(hoverRegex("""def ok = text =~ '\\d+'""", """\\d+"""))
            assertEquals("Valid regex", findOp.semanticNotes.single { it.label == "Status" }.value)

            val matchOp = assertNotNull(hoverRegex("""def ok = text ==~ "^[a-z]+$"""", """[a-z]+"""))
            assertEquals("Valid regex", matchOp.semanticNotes.single { it.label == "Status" }.value)
        }

    @Test
    fun `named groups and embedded flags are extracted accurately`(): Unit = runTest {
        val code = """def p = ~/(?im)(?<year>\d{4})-(?<month>\d{2})/"""
        val model = assertNotNull(hoverRegex(code, "year"))

        val status = model.semanticNotes.single { it.label == "Status" }.value
        assertContains(status, "Valid regex")
        assertContains(status, "`year`")
        assertContains(status, "`month`")

        val flags = model.semanticNotes.single { it.label == "Flags" }.value
        assertContains(flags, "case-insensitive")
        assertContains(flags, "multiline")
    }

    @Test
    fun `named groups are capped at six names and lookbehinds are not misclassified as named groups`(): Unit = runTest {
        val code = """def p = ~/(?<=prefix)(?<a>\w)(?<b>\w)(?<c>\w)(?<d>\w)(?<e>\w)(?<f>\w)(?<g>\w)/"""
        val model = assertNotNull(hoverRegex(code, "(?<a>"))

        val status = model.semanticNotes.single { it.label == "Status" }.value
        assertContains(status, "`a`")
        assertContains(status, "`f`")
        assertFalse(status.contains("`g`"), "Expected named group list capped at 6 names: $status")
        assertFalse(status.contains("prefix"), "Lookbehind must not appear as named group: $status")
    }

    @Test
    fun `invalid regex returns warning tag and concise single-line syntax error`(): Unit = runTest {
        val code = """def p = ~/[unclosed/"""
        val model = assertNotNull(hoverRegex(code, "unclosed"))

        assertEquals("invalid regex", model.provenance?.tags?.single()?.label)
        assertEquals(BadgeTone.WARNING, model.provenance?.tags?.single()?.tone)
        val errorNote = model.semanticNotes.single { it.label == "Syntax error" }.value
        assertContains(errorNote, "Unclosed character class")
        assertFalse(errorNote.contains('\n'), "Syntax error note must be single-line: $errorNote")
    }

    @Test
    fun `pattern exceeding 1024 characters skips Pattern compile cleanly`(): Unit = runTest {
        // Deliberately unclosed `[` at start proves Pattern.compile was NOT called when >1024 chars.
        val longInvalidBody = "[" + "a".repeat(RegexInjectedHover.MAX_REGEX_PATTERN_LENGTH + 5)
        val code = "def p = ~/$longInvalidBody/"
        val model = assertNotNull(hoverRegex(code, "aaa"))

        assertEquals("regex", model.provenance?.tags?.single()?.label)
        val status = model.semanticNotes.single { it.label == "Status" }.value
        assertContains(status, "1024")
    }

    @Test
    fun `slashy and dollar-slashy escapes unescape accurately before compiling`(): Unit = runTest {
        val slashyUrl = """def p = /https?:\/\/example\.com\/(?<path>[a-z]+)/"""
        val slashyModel = assertNotNull(hoverRegex(slashyUrl, "example"))
        assertEquals("regex", slashyModel.provenance?.tags?.single()?.label)
        assertContains(slashyModel.semanticNotes.single { it.label == "Status" }.value, "`path`")

        val dollarSlashy = """def p = $/price: $$\d+$/end/$"""
        val dsModel = assertNotNull(hoverRegex(dollarSlashy, "price"))
        assertEquals("regex", dsModel.provenance?.tags?.single()?.label)
        assertEquals("Valid regex", dsModel.semanticNotes.single { it.label == "Status" }.value)

        // Verify tight range covers the regex literal
        val start = dollarSlashy.indexOf("$/")
        val end = dollarSlashy.length
        assertEquals(Range(Position(0, start), Position(0, end)), dsModel.range)
    }

    @Test
    fun `plain string literals and comments do not trigger regex hover`(): Unit = runTest {
        assertNull(hoverRegex("""def msg = "hello world"""", "hello"))
        assertNull(hoverRegex("""def msg = 'hello world'""", "hello"))

        val commentCode = """// ~/\d+/"""
        val index = TextIndex(commentCode)
        val offset = commentCode.indexOf("""\d+""")
        val result = RegexInjectedHover.provideHover(
            InjectedHoverContext(
                sourceText = commentCode,
                utf16Offset = offset,
                position = index.positionOf(offset),
                isInComment = true,
                isInString = false,
                isJenkinsFile = false,
                textIndex = index,
            ),
        )
        assertNull(result)
    }

    @Test
    fun `slashy double-backslash before slash, double-quoted dollar anchor, and nested char classes work`(): Unit =
        runTest {
            val slashyBackslash = assertNotNull(hoverRegex("""def p = ~/a\\//""", "a"))
            assertEquals("Valid regex", slashyBackslash.semanticNotes.single { it.label == "Status" }.value)

            val dqAnchor = assertNotNull(hoverRegex("""def ok = text =~ "^foo\$"""", "foo"))
            assertEquals("Valid regex", dqAnchor.semanticNotes.single { it.label == "Status" }.value)

            val nestedClass = assertNotNull(hoverRegex("""def p = ~/[[a-z]&&[^bc]](?<word>\w+)/""", "word"))
            assertContains(nestedClass.semanticNotes.single { it.label == "Status" }.value, "`word`")
        }

    @Test
    fun `deeply nested regex skips compilation and comment-preceded or interpolated strings return null`(): Unit =
        runTest {
            val deepPattern = "(".repeat(100) + ")".repeat(100)
            val deepModel = assertNotNull(hoverRegex("def p = ~/$deepPattern/", "((("))
            assertEquals("regex", deepModel.provenance?.tags?.single()?.label)
            assertContains(deepModel.semanticNotes.single { it.label == "Status" }.value, "nesting")

            assertNull(hoverRegex("// approx ~\n\"hello\"", "hello"))
            assertNull(hoverRegex("""def p = ~/${'$'}foo/""", "foo"))
            assertNull(hoverRegex("""def p = ~"${'$'}{foo}"""", "foo"))
            assertNull(hoverRegex("""def p = ~$/${'$'}foo/$""", "foo"))
        }

    @Test
    fun `markdown link payload inside PatternSyntaxException description is neutralized`(): Unit = runTest {
        val code = """def p = ~/\p{[Click](https://evil.example)}/"""
        val model = assertNotNull(hoverRegex(code, "Click"))
        assertEquals("invalid regex", model.provenance?.tags?.single()?.label)
        val err = model.semanticNotes.single { it.label == "Syntax error" }.value
        assertFalse(err.contains("](https://evil.example)"), "Markdown link must be neutralized: $err")
    }

    @Test
    fun `unicode escapes in slashy and dollar-slashy strings decode before compiling`(): Unit = runTest {
        val slashy = assertNotNull(hoverRegex("""def p = ~/\u0028a\u0029/""", "u0028"))
        assertEquals("Valid regex · 1 capturing group", slashy.semanticNotes.single { it.label == "Status" }.value)

        val dollarSlashy = assertNotNull(hoverRegex("""def p = ~$/\u0028a\u0029/$""", "u0028"))
        assertEquals(
            "Valid regex · 1 capturing group",
            dollarSlashy.semanticNotes.single { it.label == "Status" }.value,
        )

        val escapedBackslash = assertNotNull(hoverRegex("""def p = ~/\\u0028a\\u0029/""", "u0028"))
        assertEquals("Valid regex", escapedBackslash.semanticNotes.single { it.label == "Status" }.value)
    }

    @Test
    fun `COMMENTS mode ignores comments for named groups and nesting while respecting scopes and classes`(): Unit =
        runTest {
            val commentedGroup = assertNotNull(
                hoverRegex("def p = ~/(?x)# (?<fake>x)\n(?<real>a)/", "real"),
            )
            val status = commentedGroup.semanticNotes.single { it.label == "Status" }.value
            assertContains(status, "`real`")
            assertFalse(status.contains("`fake`"), "Commented named group must be ignored: $status")
            assertContains(commentedGroup.semanticNotes.single { it.label == "Flags" }.value, "comments")

            val commentedBracketDeep = "def p = ~/(?x)# [\n" + "(".repeat(70) + ")".repeat(70) + "/"
            val deepModel = assertNotNull(hoverRegex(commentedBracketDeep, "((("))
            assertEquals("regex", deepModel.provenance?.tags?.single()?.label)
            assertContains(deepModel.semanticNotes.single { it.label == "Status" }.value, "nesting")

            val scoped = assertNotNull(hoverRegex("def p = ~/(?x:(?<in>a))# (?<after>b)/", "after"))
            val scopedStatus = scoped.semanticNotes.single { it.label == "Status" }.value
            assertContains(scopedStatus, "`in`")
            assertContains(scopedStatus, "`after`")

            val escapedHashInClass = assertNotNull(hoverRegex("""def p = ~/(?x)[\#](?<ok>a)/""", "ok"))
            assertContains(escapedHashInClass.semanticNotes.single { it.label == "Status" }.value, "`ok`")

            val commentedCharClass = assertNotNull(hoverRegex("def p = ~/(?x)[a# comment\n](?<ok>a)/", "ok"))
            assertContains(commentedCharClass.semanticNotes.single { it.label == "Status" }.value, "`ok`")
        }

    @Test
    fun `partial concatenated or member-chained regex operands return null`(): Unit = runTest {
        assertNull(hoverRegex("def ok = text ==~ '(' + 'abc)'", "("))
        assertNull(hoverRegex("def p = ~'(' + 'abc)'", "("))
        assertNull(hoverRegex("def p = ~'(' + 'abc)'", "~", isInString = false))
        assertNull(hoverRegex("def ok = text =~ '('.trim()", "("))
        assertNull(hoverRegex("def ok = text =~ '('?.trim()", "("))
        assertNull(hoverRegex("def ok = text =~ '('*.trim()", "("))
        assertNull(hoverRegex("def ok = text =~ '('[0]", "("))
        assertNull(hoverRegex("def s = '(' + /abc)/", "abc"))
        assertNull(hoverRegex("def s = /(abc/ + ')'", "abc"))
    }
}
