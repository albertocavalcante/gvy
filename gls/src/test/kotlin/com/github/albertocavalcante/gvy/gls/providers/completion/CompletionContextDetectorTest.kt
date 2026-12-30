// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompletionContextDetectorTest {

    @Test
    fun `isCleanInsertion returns false when inside identifier`() {
        val content = "def fooBar = 1"
        // Cursor on the 'B' in fooBar
        assertFalse(CompletionContextDetector.isCleanInsertion(content, line = 0, character = 7))
    }

    @Test
    fun `isCleanInsertion returns false at identifier boundary`() {
        val content = "def foo = 1"
        // Cursor right after "foo" (inserting would extend the identifier)
        assertFalse(CompletionContextDetector.isCleanInsertion(content, line = 0, character = 7))
    }

    @Test
    fun `isCleanInsertion returns true at operator boundary`() {
        val content = "def foo = 1"
        // Cursor on '=' (surrounded by non-identifier chars)
        assertTrue(CompletionContextDetector.isCleanInsertion(content, line = 0, character = 8))
    }

    @Test
    fun `insertDummyIdentifier inserts dummy identifier and fixes hanging assignment`() {
        val content = "def x =\nprintln('hi')"
        val updated = CompletionContextDetector.insertDummyIdentifier(content, line = 1, character = 0, withDef = false)

        val lines = updated.lines()
        assertEquals("def x = null;", lines[0])
        assertTrue(lines[1].startsWith(CompletionProvider.DUMMY_IDENTIFIER))
    }

    @Test
    fun `insertDummyIdentifier can insert def strategy`() {
        val content = "class Foo {\n}\n"
        val updated = CompletionContextDetector.insertDummyIdentifier(content, line = 1, character = 0, withDef = true)
        assertTrue(updated.lines()[1].startsWith("def ${CompletionProvider.DUMMY_IDENTIFIER}"))
    }

    @Test
    fun `detectImportCompletionContext extracts qualified prefix`() {
        val lineText = "import java.ut"
        val ctx = CompletionContextDetector.detectImportCompletionContext(
            content = lineText,
            line = 0,
            character = lineText.length,
            tokenIndex = null,
        )

        assertNotNull(ctx)
        assertEquals("java.ut", ctx.prefix)
        assertEquals(false, ctx.isStatic)
        assertEquals(true, ctx.canSuggestStatic)
        assertEquals(0, ctx.line)
        assertEquals(7, ctx.replaceStartCharacter)
        assertEquals(lineText.length, ctx.replaceEndCharacter)
    }

    @Test
    fun `detectImportCompletionContext recognizes static import and omits static keyword suggestion`() {
        val lineText = "import static java.lang.Ma"
        val ctx = CompletionContextDetector.detectImportCompletionContext(
            content = lineText,
            line = 0,
            character = lineText.length,
            tokenIndex = null,
        )

        assertNotNull(ctx)
        assertEquals("java.lang.Ma", ctx.prefix)
        assertTrue(ctx.isStatic)
        assertFalse(ctx.canSuggestStatic)
        assertEquals(14, ctx.replaceStartCharacter)
        assertEquals(lineText.length, ctx.replaceEndCharacter)
    }

    @Test
    fun `detectImportCompletionContext treats partial static as typing static`() {
        val lineText = "import st"
        val ctx = CompletionContextDetector.detectImportCompletionContext(
            content = lineText,
            line = 0,
            character = lineText.length,
            tokenIndex = null,
        )

        assertNotNull(ctx)
        assertEquals("", ctx.prefix)
        assertFalse(ctx.isStatic)
        assertTrue(ctx.canSuggestStatic)
        assertEquals(lineText.length, ctx.replaceStartCharacter)
        assertEquals(lineText.length, ctx.replaceEndCharacter)
    }

    @Test
    fun `detectImportCompletionContext returns null inside block comment`() {
        val content = "/* import java.util. */"
        val ctx = CompletionContextDetector.detectImportCompletionContext(
            content = content,
            line = 0,
            character = 10,
            tokenIndex = null,
        )
        assertNull(ctx)
    }

    @Test
    fun `detectImportCompletionContext returns null inside line comment`() {
        val content = "// import java.util."
        val ctx = CompletionContextDetector.detectImportCompletionContext(
            content = content,
            line = 0,
            character = 10,
            tokenIndex = null,
        )
        assertNull(ctx)
    }

    @Test
    fun `detectImportCompletionContext returns null inside string literal`() {
        val content = "val s = 'import java.util.'"
        val ctx = CompletionContextDetector.detectImportCompletionContext(
            content = content,
            line = 0,
            character = 15,
            tokenIndex = null,
        )
        assertNull(ctx)
    }

    @Test
    fun `detectImportCompletionContext returns null inside double quoted string literal`() {
        val content = "val s = \"import java.util.\""
        val ctx = CompletionContextDetector.detectImportCompletionContext(
            content = content,
            line = 0,
            character = 15,
            tokenIndex = null,
        )
        assertNull(ctx)
    }

    @Test
    fun `detectImportCompletionContext handles escaped quotes in strings`() {
        val content = "val s = 'don\\'t import java.util.'"
        // Position inside "import"
        val ctx = CompletionContextDetector.detectImportCompletionContext(
            content = content,
            line = 0,
            character = 18,
            tokenIndex = null,
        )
        assertNull(ctx)
    }

    @Test
    fun `detectImportCompletionContext ignores block-comment openers inside strings and line comments`() {
        val afterStringMarker = "def s = \"/*\"\r\nimport java.ut"
        val fromString = CompletionContextDetector.detectImportCompletionContext(
            content = afterStringMarker,
            line = 1,
            character = "import java.ut".length,
            tokenIndex = null,
        )
        assertEquals("java.ut", fromString?.prefix)

        val afterLineCommentMarker = "// /*\nimport java.ut"
        val fromLineComment = CompletionContextDetector.detectImportCompletionContext(
            content = afterLineCommentMarker,
            line = 1,
            character = "import java.ut".length,
            tokenIndex = null,
        )
        assertEquals("java.ut", fromLineComment?.prefix)

        val afterUnclosedSingleLineString = "def x = \"unclosed\nimport java.ut"
        val fromUnclosedLine = CompletionContextDetector.detectImportCompletionContext(
            content = afterUnclosedSingleLineString,
            line = 1,
            character = "import java.ut".length,
            tokenIndex = null,
        )
        assertEquals("java.ut", fromUnclosedLine?.prefix)

        assertTrue(GroovyCodeScanner.isInCommentOrString("\"\"\"abc\"\"\"", 7))
        assertFalse(GroovyCodeScanner.isInCommentOrString("\"\"\"abc\"\"\"", 9))
    }
}
