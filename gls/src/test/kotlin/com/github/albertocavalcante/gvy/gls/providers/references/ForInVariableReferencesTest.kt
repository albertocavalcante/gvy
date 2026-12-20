// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionProvider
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

class ForInVariableReferencesTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var documentProvider: DocumentProvider
    private lateinit var definitionProvider: DefinitionProvider
    private lateinit var referenceProvider: ReferenceProvider
    private lateinit var renameProvider: RenameProvider

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        documentProvider = DocumentProvider()
        definitionProvider = DefinitionProvider(compilationService = compilationService)
        referenceProvider = ReferenceProvider(compilationService = compilationService)
        renameProvider = RenameProvider(compilationService, documentProvider)
    }

    @AfterEach
    fun tearDown() {
        compilationService.clearCaches()
    }

    @Test
    fun `untyped for-in loop variable includes declaration from both use and declaration`(): Unit = runBlocking {
        val uri = URI.create("file:///Example.groovy")
        val source = """
            class Example {
                def test() {
                    for (node in [1, 2]) {
                        println node
                    }
                }
            }
        """.trimIndent()
        documentProvider.put(uri, source)
        assertTrue(compilationService.compile(uri, source).isSuccess)

        val declRange = Range(Position(2, 13), Position(2, 17))
        val useRange = Range(Position(3, 20), Position(3, 24))

        val defFromUse = definitionProvider.lookupDefinitions(uri.toString(), Position(3, 20)).getOrThrow().single()
        assertEquals(declRange, defFromUse.range)

        val refsFromUse = referenceProvider.provideReferences(
            uri.toString(),
            Position(3, 20),
            includeDeclaration = true,
        ).toList().map { it.range }.toSet()
        val refsFromDecl = referenceProvider.provideReferences(
            uri.toString(),
            Position(2, 13),
            includeDeclaration = true,
        ).toList().map { it.range }.toSet()
        val refsWithoutDecl = referenceProvider.provideReferences(
            uri.toString(),
            Position(2, 13),
            includeDeclaration = false,
        ).toList().map { it.range }.toSet()

        assertEquals(setOf(declRange, useRange), refsFromUse, "References from use should include declaration")
        assertEquals(setOf(declRange, useRange), refsFromDecl, "References from declaration should round-trip")
        assertEquals(setOf(useRange), refsWithoutDecl, "Excluding declaration should return only uses")
    }

    @Test
    fun `typed for-in loop variable includes declaration and isolates unrelated scopes`(): Unit = runBlocking {
        val uri = URI.create("file:///TypedExample.groovy")
        val source = """
            class TypedExample {
                def test() {
                    for (String node in ['a', 'b']) {
                        println node
                    }
                    for (node in ['c']) {
                        println node
                    }
                }
                def other() {
                    def node = 'unrelated'
                    println node
                }
            }
        """.trimIndent()
        documentProvider.put(uri, source)
        assertTrue(compilationService.compile(uri, source).isSuccess)

        val typedDeclCol = source.lines()[2].indexOf("node")
        val typedUseCol = source.lines()[3].indexOf("node")
        val typedDeclRange = Range(Position(2, typedDeclCol), Position(2, typedDeclCol + 4))
        val typedUseRange = Range(Position(3, typedUseCol), Position(3, typedUseCol + 4))

        val defFromTypedUse = definitionProvider
            .lookupDefinitions(uri.toString(), Position(3, typedUseCol))
            .getOrThrow()
            .single()
        assertEquals(2, defFromTypedUse.range.start.line)

        val typedRefsFromUse = referenceProvider.provideReferences(
            uri.toString(),
            Position(3, typedUseCol),
            includeDeclaration = true,
        ).toList().map { it.range }.toSet()
        val typedRefsFromDecl = referenceProvider.provideReferences(
            uri.toString(),
            Position(2, typedDeclCol),
            includeDeclaration = true,
        ).toList().map { it.range }.toSet()

        assertEquals(setOf(typedDeclRange, typedUseRange), typedRefsFromUse)
        assertEquals(setOf(typedDeclRange, typedUseRange), typedRefsFromDecl)
    }

    // TODO(#3029): Add typed-loop rename coverage and null-safe WorkspaceEdit extraction.
    @Test
    fun `rename updates untyped for-in loop declaration and uses consistently`(): Unit = runBlocking {
        val uri = URI.create("file:///LoopRename.groovy")
        val source = """
            class LoopRename {
                def collect() {
                    def result = []
                    for (node in [1, 2]) {
                        result << node
                    }
                    result
                }
            }
        """.trimIndent()
        documentProvider.put(uri, source)
        assertTrue(compilationService.compile(uri, source).isSuccess)

        val declCol = source.lines()[3].indexOf("node")
        val useCol = source.lines()[4].indexOf("node")

        val preparedFromUse = renameProvider.providePrepareRename(uri.toString(), Position(4, useCol))
        assertNotNull(preparedFromUse, "prepareRename from loop variable use should succeed")
        assertEquals("node", preparedFromUse.placeholder)

        val preparedFromDecl = renameProvider.providePrepareRename(uri.toString(), Position(3, declCol))
        assertNotNull(preparedFromDecl, "prepareRename from loop variable declaration should succeed")
        assertEquals("node", preparedFromDecl.placeholder)

        val edit = renameProvider.provideRename(uri.toString(), Position(4, useCol), "item")
        val textEdits = edit.documentChanges
            .mapNotNull { change -> if (change.isLeft) change.left.edits else null }
            .flatten()
            .ifEmpty { edit.changes[uri.toString()].orEmpty() }
        val updated = applyEdits(source, textEdits)

        assertTrue(updated.contains("for (item in [1, 2])"), "Declaration should be renamed:\n$updated")
        assertTrue(updated.contains("result << item"), "Use should be renamed:\n$updated")
        assertTrue(compilationService.compile(uri, updated).isSuccess, "Renamed source must compile")
    }

    @Test
    fun `loop variable rename leaves same-named dynamic property outside the loop alone`(): Unit = runBlocking {
        val uri = URI.create("file:///DynamicExample.groovy")
        val source = """
            class DynamicExample {
                def propertyMissing(String name) { 'outer' }
                def test() {
                    for (node in [1, 2]) {
                        println node
                    }
                    println node
                }
            }
        """.trimIndent()
        documentProvider.put(uri, source)
        assertTrue(compilationService.compile(uri, source).isSuccess)

        val declCol = source.lines()[3].indexOf("node")
        val useCol = source.lines()[4].indexOf("node")
        val declRange = Range(Position(3, declCol), Position(3, declCol + 4))
        val useRange = Range(Position(4, useCol), Position(4, useCol + 4))
        val references = referenceProvider.provideReferences(
            uri.toString(),
            Position(4, useCol),
            includeDeclaration = true,
        ).toList().map { it.range }.toSet()
        assertEquals(setOf(declRange, useRange), references)

        val edit = renameProvider.provideRename(uri.toString(), Position(4, useCol), "item")
        val textEdits = edit.documentChanges
            .mapNotNull { change -> if (change.isLeft) change.left.edits else null }
            .flatten()
            .ifEmpty { edit.changes[uri.toString()].orEmpty() }
        val updated = applyEdits(source, textEdits)
        val expected = source.replace("for (node in", "for (item in").replaceFirst("println node", "println item")
        assertEquals(expected, updated)
        assertTrue(compilationService.compile(uri, updated).isSuccess)
    }

    private fun applyEdits(source: String, edits: List<TextEdit>): String {
        val lineStarts = mutableListOf(0)
        source.forEachIndexed { index, ch ->
            if (ch == '\n') lineStarts.add(index + 1)
        }
        fun offsetOf(pos: Position): Int = lineStarts[pos.line] + pos.character

        return edits
            .sortedByDescending { offsetOf(it.range.start) }
            .fold(source) { acc, edit ->
                acc.replaceRange(offsetOf(edit.range.start), offsetOf(edit.range.end), edit.newText)
            }
    }
}
