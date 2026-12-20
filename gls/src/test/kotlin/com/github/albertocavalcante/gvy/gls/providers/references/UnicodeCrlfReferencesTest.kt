// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.rename.RenameProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UnicodeCrlfReferencesTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var documentProvider: DocumentProvider
    private lateinit var referenceProvider: ReferenceProvider
    private lateinit var renameProvider: RenameProvider

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        documentProvider = DocumentProvider()
        referenceProvider = ReferenceProvider(compilationService = compilationService)
        renameProvider = RenameProvider(compilationService, documentProvider)
    }

    @AfterEach
    fun tearDown() {
        compilationService.clearCaches()
    }

    @Test
    fun `CRLF Unicode field keeps declaration in references and renames cleanly`(): Unit = runBlocking {
        val source = listOf(
            "class Unicode {",
            "  String value = '😀漢字'",
            "  def café() { def naïve = value; naïve }",
            "}",
        ).joinToString("\r\n")
        verifyFieldReferencesAndRename("file:///UnicodeCrlf.groovy", source)
    }

    @Test
    fun `LF Unicode field keeps declaration in references and renames cleanly`(): Unit = runBlocking {
        val source = listOf(
            "class Unicode {",
            "  String value = '😀漢字'",
            "  def café() { def naïve = value; naïve }",
            "}",
        ).joinToString("\n")
        verifyFieldReferencesAndRename("file:///UnicodeLf.groovy", source)
    }

    @Test
    fun `CRLF ASCII control keeps declaration in references and renames cleanly`(): Unit = runBlocking {
        val source = listOf(
            "class Unicode {",
            "  String value = 'abc'",
            "  def cafe() { def naive = value; naive }",
            "}",
        ).joinToString("\r\n")
        verifyFieldReferencesAndRename("file:///AsciiCrlf.groovy", source)
    }

    @Test
    fun `LF ASCII control keeps declaration in references and renames cleanly`(): Unit = runBlocking {
        val source = listOf(
            "class Unicode {",
            "  String value = 'abc'",
            "  def cafe() { def naive = value; naive }",
            "}",
        ).joinToString("\n")
        verifyFieldReferencesAndRename("file:///AsciiLf.groovy", source)
    }

    @Test
    fun `CRLF field with supplementary Unicode before name preserves UTF-16 ranges`(): Unit = runBlocking {
        val source = listOf(
            "class Unicode {",
            "  String /* 😀 */ value = '😀漢字'",
            "  def café() { def naïve = value; naïve }",
            "}",
        ).joinToString("\r\n")
        val uri = URI.create("file:///UnicodePrefixCrlf.groovy")
        documentProvider.put(uri, source)
        assertTrue(compilationService.compile(uri, source).isSuccess)

        val declCol = source.split("\r\n")[1].indexOf("value")
        val useCol = source.split("\r\n")[2].indexOf("value")
        val declRange = Range(Position(1, declCol), Position(1, declCol + 5))
        val useRange = Range(Position(2, useCol), Position(2, useCol + 5))

        val refs = referenceProvider.provideReferences(
            uri.toString(),
            Position(1, declCol),
            includeDeclaration = true,
        ).toList().map { it.range }.toSet()

        assertEquals(setOf(declRange, useRange), refs)
        val prepared = renameProvider.providePrepareRename(uri.toString(), Position(1, declCol))
        assertNotNull(prepared)
        assertEquals(declRange, prepared.range)
        assertEquals("value", prepared.placeholder)
    }

    private suspend fun verifyFieldReferencesAndRename(uriString: String, source: String) {
        val uri = URI.create(uriString)
        documentProvider.put(uri, source)
        assertTrue(compilationService.compile(uri, source).isSuccess)

        val declRange = Range(Position(1, 9), Position(1, 14))
        val useRange = Range(Position(2, 27), Position(2, 32))

        val refsFromDecl = referenceProvider.provideReferences(
            uriString,
            Position(1, 9),
            includeDeclaration = true,
        ).toList().map { it.range }.toSet()
        val refsFromUse = referenceProvider.provideReferences(
            uriString,
            Position(2, 27),
            includeDeclaration = true,
        ).toList().map { it.range }.toSet()

        assertEquals(setOf(declRange, useRange), refsFromDecl, "References from declaration for $uriString")
        assertEquals(setOf(declRange, useRange), refsFromUse, "References from use for $uriString")

        val prepared = renameProvider.providePrepareRename(uriString, Position(1, 9))
        assertNotNull(prepared, "prepareRename should succeed for $uriString")
        assertEquals(declRange, prepared.range)
        assertEquals("value", prepared.placeholder)

        val edit = renameProvider.provideRename(uriString, Position(1, 9), "renamedValue")
        val edits = edit.documentChanges
            .mapNotNull { change -> if (change.isLeft) change.left.edits else null }
            .flatten()
            .ifEmpty { edit.changes[uriString].orEmpty() }
        assertEquals(2, edits.size, "Expected edits for declaration and use in $uriString")
        val updated = applyEdits(source, edits)
        assertTrue(updated.contains("String renamedValue ="), "Declaration should be renamed:\n$updated")
        assertTrue(updated.contains("= renamedValue;"), "Use should be renamed:\n$updated")
        assertTrue(compilationService.compile(uri, updated).isSuccess, "Renamed source must compile")
    }

    private fun applyEdits(source: String, edits: List<TextEdit>): String {
        val lineStarts = mutableListOf(0)
        var i = 0
        while (i < source.length) {
            if (source[i] == '\r') {
                if (i + 1 < source.length && source[i + 1] == '\n') i++
                lineStarts.add(i + 1)
            } else if (source[i] == '\n') {
                lineStarts.add(i + 1)
            }
            i++
        }
        fun offsetOf(pos: Position): Int = lineStarts[pos.line] + pos.character

        return edits
            .sortedByDescending { offsetOf(it.range.start) }
            .fold(source) { acc, edit ->
                acc.replaceRange(offsetOf(edit.range.start), offsetOf(edit.range.end), edit.newText)
            }
    }
}
