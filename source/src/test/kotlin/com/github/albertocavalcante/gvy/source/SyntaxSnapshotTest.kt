// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.source

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class SyntaxSnapshotTest {
    @Test
    fun `broken buffer retains its original UTF-16 text and immutable tree`() {
        val text = "class 😀 {\r\n  x.\uD800"
        val children = mutableListOf<SyntaxElement>(
            SyntaxToken("text", TextRange(Utf16Offset(0), Utf16Offset(text.length)), SyntaxTokenKind.TOKEN),
            SyntaxMissing("identifier", TextRange(Utf16Offset(text.length), Utf16Offset(text.length))),
        )
        val root = SyntaxNode("file", TextRange(Utf16Offset(0), Utf16Offset(text.length)), children)
        val snapshot = SyntaxSnapshot(
            text,
            SyntaxDocumentRevision("file:///test.groovy", OwnershipEpoch.INITIAL, DocumentVersion.of(1)),
            SyntaxProfile("groovy", "4"),
            "grammar-1",
            root,
            emptyList(),
        )
        children.clear()
        assertEquals(text, snapshot.text)
        assertEquals(2, snapshot.root.children.size)
        val tokenRange = snapshot.root.children.first().range
        assertEquals(text, snapshot.text.substring(tokenRange.start.value, tokenRange.endExclusive.value))
        assertIs<SyntaxMissing>(snapshot.root.children[1])
        assertEquals(text.length, snapshot.root.children[1].range.start.value)
    }

    @Test
    fun `invalid ranges and out of snapshot elements are rejected`() {
        assertFailsWith<IllegalArgumentException> { TextRange(Utf16Offset(2), Utf16Offset(1)) }
        assertFailsWith<IllegalArgumentException> { SyntaxMissing("name", TextRange(Utf16Offset(0), Utf16Offset(1))) }
        val range = TextRange(Utf16Offset(0), Utf16Offset(2))
        val root = SyntaxNode("file", range, listOf(SyntaxToken("text", range, SyntaxTokenKind.TOKEN)))
        assertFailsWith<IllegalArgumentException> {
            SyntaxSnapshot(
                "x",
                SyntaxDocumentRevision("file", OwnershipEpoch.INITIAL, DocumentVersion.of(1)),
                SyntaxProfile("groovy", "4"),
                "g",
                root,
                emptyList(),
            )
        }
    }

    @Test
    fun `tree rejects gaps and overlaps`() {
        val whole = TextRange(Utf16Offset(0), Utf16Offset(2))
        fun token(start: Int, end: Int) =
            SyntaxToken("text", TextRange(Utf16Offset(start), Utf16Offset(end)), SyntaxTokenKind.TOKEN)
        assertFailsWith<IllegalArgumentException> { SyntaxNode("file", whole, listOf(token(1, 2))) }
        assertFailsWith<IllegalArgumentException> { SyntaxNode("file", whole, listOf(token(0, 2), token(1, 2))) }
    }

    @Test
    fun `diagnostics are copied and must remain inside the source`() {
        val range = TextRange(Utf16Offset(0), Utf16Offset(1))
        val root = SyntaxNode("file", range, listOf(SyntaxToken("text", range, SyntaxTokenKind.TOKEN)))
        val diagnostics = mutableListOf(SyntaxDiagnostic("error", range))
        val snapshot = SyntaxSnapshot(
            "x",
            SyntaxDocumentRevision("file", OwnershipEpoch.INITIAL, DocumentVersion.of(1)),
            SyntaxProfile("groovy", "4"),
            "g",
            root,
            diagnostics,
        )
        diagnostics.clear()
        assertEquals(1, snapshot.diagnostics.size)
        assertFailsWith<IllegalArgumentException> {
            SyntaxSnapshot(
                "x",
                SyntaxDocumentRevision("file", OwnershipEpoch.INITIAL, DocumentVersion.of(1)),
                SyntaxProfile("groovy", "4"),
                "g",
                root,
                listOf(SyntaxDiagnostic("outside", TextRange(Utf16Offset(1), Utf16Offset(2)))),
            )
        }
    }
}
