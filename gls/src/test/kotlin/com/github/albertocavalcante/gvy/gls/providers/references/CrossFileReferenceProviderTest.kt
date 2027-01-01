// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import com.github.albertocavalcante.gvy.semantics.db.Range
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocument
import com.github.albertocavalcante.gvy.semantics.db.SymbolInfo
import com.github.albertocavalcante.gvy.semantics.db.SymbolKind
import com.github.albertocavalcante.gvy.semantics.db.SymbolOccurrence
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import org.eclipse.lsp4j.Range as LspRange

/**
 * Tests for cross-file reference finding using WorkspaceSymbolIndex.
 */
class CrossFileReferenceProviderTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var semanticDb: GroovySemanticDB
    private lateinit var workspaceIndex: WorkspaceSymbolIndex
    private lateinit var referenceProvider: ReferenceProvider

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        semanticDb = GroovySemanticDB()
        workspaceIndex = WorkspaceSymbolIndex(semanticDb)
        referenceProvider = ReferenceProvider(compilationService, workspaceIndex)
    }

    private suspend fun compileAndIndex(
        uri: URI,
        content: String,
        symbols: List<SymbolInfo> = emptyList(),
        occurrences: List<SymbolOccurrence> = emptyList(),
    ) {
        compilationService.compile(uri, content)
        val doc = SemanticDocument(uri = uri, symbols = symbols, occurrences = occurrences)
        workspaceIndex.updateDocument(uri, doc, sourceText = content)
    }

    private fun assertCrossFileReferences(
        references: List<Location>,
        defUri: URI,
        refUri: URI,
        minSize: Int,
        sizeMessage: String,
    ) {
        assertTrue(references.size >= minSize, sizeMessage)
        val uris = references.map { it.uri }.toSet()
        assertTrue(uris.contains(defUri.toString()), "Should include definition file")
        assertTrue(uris.contains(refUri.toString()), "Should include reference file")
    }

    @Test
    fun `test find references to method defined in another file`(): Unit = runTest {
        val defUri = URI.create("file:///ServiceClass.groovy")
        val refUri = URI.create("file:///ClientClass.groovy")
        val defContent = """
            class ServiceClass {
                def helperMethod() {
                    return "helper"
                }
            }
        """.trimIndent()
        val refContent = """
            def service = new ServiceClass()
            def result = service.helperMethod()
        """.trimIndent()

        val methodSymbolId = "ServiceClass#helperMethod()."
        compileAndIndex(
            uri = defUri,
            content = defContent,
            symbols = listOf(
                SymbolInfo("ServiceClass#", SymbolKind.CLASS, Range(0, 6, 0, 18), "ServiceClass", null),
                SymbolInfo(methodSymbolId, SymbolKind.METHOD, Range(1, 8, 1, 20), "helperMethod", "ServiceClass#"),
            ),
            occurrences = listOf(SymbolOccurrence(methodSymbolId, Range(1, 8, 1, 20), OccurrenceRole.DEFINITION)),
        )
        compileAndIndex(
            uri = refUri,
            content = refContent,
            occurrences = listOf(SymbolOccurrence(methodSymbolId, Range(1, 21, 1, 33), OccurrenceRole.CALL)),
        )

        val references = referenceProvider.provideReferences(
            defUri.toString(),
            Position(1, 10), // in "helperMethod" definition
            includeDeclaration = true,
        ).toList()

        assertCrossFileReferences(
            references,
            defUri,
            refUri,
            minSize = 2,
            sizeMessage = "Should find at least definition + call across files",
        )
    }

    @Test
    fun `test find references to field defined in another file`(): Unit = runTest {
        val defUri = URI.create("file:///DataClass.groovy")
        val refUri = URI.create("file:///AccessorClass.groovy")
        val defContent = """
            class DataClass {
                def myField = "data"
            }
        """.trimIndent()
        val refContent = """
            def data = new DataClass()
            println data.myField
        """.trimIndent()

        val fieldSymbolId = "DataClass#myField."
        compileAndIndex(
            uri = defUri,
            content = defContent,
            symbols = listOf(
                SymbolInfo("DataClass#", SymbolKind.CLASS, Range(0, 6, 0, 15), "DataClass", null),
                SymbolInfo(fieldSymbolId, SymbolKind.FIELD, Range(1, 8, 1, 15), "myField", "DataClass#"),
            ),
            occurrences = listOf(SymbolOccurrence(fieldSymbolId, Range(1, 8, 1, 15), OccurrenceRole.DEFINITION)),
        )
        compileAndIndex(
            uri = refUri,
            content = refContent,
            occurrences = listOf(SymbolOccurrence(fieldSymbolId, Range(1, 13, 1, 20), OccurrenceRole.REFERENCE)),
        )

        val references = referenceProvider.provideReferences(
            defUri.toString(),
            Position(1, 10), // in "myField" definition
            includeDeclaration = true,
        ).toList()

        assertCrossFileReferences(
            references,
            defUri,
            refUri,
            minSize = 2,
            sizeMessage = "Should find at least definition + reference across files",
        )
    }

    @Test
    fun `test find references to class defined in another file`(): Unit = runTest {
        val defUri = URI.create("file:///MyClass.groovy")
        val refUri = URI.create("file:///Usage.groovy")
        val defContent = """
            class MyClass {
                def method() {}
            }
        """.trimIndent()
        val refContent = """
            def instance = new MyClass()
            MyClass another = null
        """.trimIndent()

        val classSymbolId = "MyClass#"
        compileAndIndex(
            uri = defUri,
            content = defContent,
            symbols = listOf(SymbolInfo(classSymbolId, SymbolKind.CLASS, Range(0, 6, 0, 13), "MyClass", null)),
            occurrences = listOf(SymbolOccurrence(classSymbolId, Range(0, 6, 0, 13), OccurrenceRole.DEFINITION)),
        )
        compileAndIndex(
            uri = refUri,
            content = refContent,
            occurrences = listOf(
                SymbolOccurrence(classSymbolId, Range(0, 19, 0, 26), OccurrenceRole.TYPE_REF),
                SymbolOccurrence(classSymbolId, Range(1, 0, 1, 7), OccurrenceRole.TYPE_REF),
            ),
        )

        val references = referenceProvider.provideReferences(
            defUri.toString(),
            Position(0, 8), // in "MyClass" definition
            includeDeclaration = true,
        ).toList()

        assertCrossFileReferences(
            references,
            defUri,
            refUri,
            minSize = 3,
            sizeMessage = "Should find at least definition + 2 references across files",
        )
    }

    @Test
    fun `test exclude declaration when includeDeclaration is false`(): Unit = runTest {
        // Arrange
        val defUri = URI.create("file:///Definition.groovy")
        val refUri = URI.create("file:///Reference.groovy")

        val defContent = "def myMethod() { return 'test' }"
        val refContent = "myMethod()"

        compilationService.compile(defUri, defContent)
        compilationService.compile(refUri, refContent)

        val methodSymbolId = "myMethod()."

        val defDoc = SemanticDocument(
            uri = defUri,
            symbols = listOf(
                SymbolInfo(
                    symbol = methodSymbolId,
                    kind = SymbolKind.METHOD,
                    range = Range(0, 4, 0, 12),
                    name = "myMethod",
                    owner = null,
                ),
            ),
            occurrences = listOf(
                SymbolOccurrence(
                    symbol = methodSymbolId,
                    range = Range(0, 4, 0, 12),
                    role = OccurrenceRole.DEFINITION,
                ),
            ),
        )

        val refDoc = SemanticDocument(
            uri = refUri,
            symbols = emptyList(),
            occurrences = listOf(
                SymbolOccurrence(
                    symbol = methodSymbolId,
                    range = Range(0, 0, 0, 8),
                    role = OccurrenceRole.CALL,
                ),
            ),
        )

        workspaceIndex.updateDocument(defUri, defDoc, sourceText = defContent)
        workspaceIndex.updateDocument(refUri, refDoc, sourceText = refContent)

        // Act - Find references WITHOUT declaration
        val references = referenceProvider.provideReferences(
            defUri.toString(),
            Position(0, 6), // in "myMethod" definition
            includeDeclaration = false,
        ).toList()

        // Assert - Should find only the call, not the definition
        assertTrue(references.isNotEmpty(), "Should find at least the call")
        references.forEach { location ->
            // Should not include the definition location
            if (location.uri == defUri.toString()) {
                val range = location.range
                assertTrue(
                    range.start.line != 0 || range.start.character != 4,
                    "Should not include definition location when includeDeclaration is false",
                )
            }
        }
    }

    @Test
    fun `test deduplication between AST and workspace index results`(): Unit = runTest {
        val uri = URI.create("file:///SameFile.groovy")
        val content = """
            class SameFile {
                def work() {}
                def run() {
                    work()
                    work()
                }
            }
        """.trimIndent()
        compilationService.compile(uri, content)
        val symbolId = "SameFile#work()."
        val definition = Range(1, 8, 1, 12)
        val calls = listOf(Range(3, 8, 3, 12), Range(4, 8, 4, 12))
        val doc = SemanticDocument(
            uri,
            listOf(SymbolInfo(symbolId, SymbolKind.METHOD, definition, "work", "SameFile#")),
            listOf(SymbolOccurrence(symbolId, definition, OccurrenceRole.DEFINITION)) +
                calls.map { SymbolOccurrence(symbolId, it, OccurrenceRole.CALL) },
        )
        workspaceIndex.updateDocument(uri, doc, sourceText = content)
        val expected = listOf(definition) + calls
        val locations = expected.map { range ->
            Location(
                uri.toString(),
                LspRange(Position(range.startLine, range.startColumn), Position(range.endLine, range.endColumn)),
            )
        }
        val fromAst = ReferenceProvider(compilationService).provideReferences(
            uri.toString(),
            Position(1, 9),
            includeDeclaration = true,
        ).toList()
        assertEquals(locations.toSet(), fromAst.toSet(), "the AST path supplies the same three occurrences")
        assertEquals(locations.toSet(), workspaceIndex.findReferences(symbolId).toSet())

        val combined = referenceProvider.provideReferences(
            uri.toString(),
            Position(1, 9),
            includeDeclaration = true,
        ).toList()

        assertEquals(locations.toSet(), combined.toSet())
        assertEquals(3, combined.size, "AST and workspace locations must be deduplicated")
    }

    @Test
    fun `test fallback to same-file when workspace index unavailable`(): Unit = runTest {
        // Arrange - Create provider WITHOUT workspace index
        val providerWithoutIndex = ReferenceProvider(compilationService, null)

        val uri = URI.create("file:///test.groovy")
        val content = """
            def localVar = "test"
            println localVar
            def result = localVar + " suffix"
        """.trimIndent()

        compilationService.compile(uri, content)

        // Act - Find references (should work with AST only)
        val references = providerWithoutIndex.provideReferences(
            uri.toString(),
            Position(0, 6),
            includeDeclaration = true,
        ).toList()

        // Assert - Should still find references using AST analysis
        assertTrue(references.isNotEmpty(), "Should find references using AST when workspace index unavailable")
        assertEquals(3, references.size, "Should find all same-file references")
    }

    @Test
    fun `test workspace index returns empty when symbol not found`(): Unit = runTest {
        // Arrange - Create semantic document without the symbol we're looking for
        val uri = URI.create("file:///test.groovy")
        val content = """
            def localVar = "test"
            println localVar
        """.trimIndent()

        compilationService.compile(uri, content)

        // Create semantic document with different symbol
        val doc = SemanticDocument(
            uri = uri,
            symbols = listOf(
                SymbolInfo(
                    symbol = "otherSymbol.",
                    kind = SymbolKind.VARIABLE,
                    range = Range(0, 4, 0, 12),
                    name = "otherSymbol",
                    owner = null,
                ),
            ),
            occurrences = emptyList(), // No occurrences for localVar
        )

        workspaceIndex.updateDocument(uri, doc, sourceText = content)

        // Act - Try to find references at a position that has no occurrence in SemanticDB
        val references = referenceProvider.provideReferences(
            uri.toString(),
            Position(0, 6), // in "localVar" but not in semantic DB
            includeDeclaration = true,
        ).toList()

        // Assert - Should still find references from AST analysis
        // Even though workspace index has nothing, AST should still work
        assertTrue(references.isNotEmpty(), "Should find references from AST even when not in workspace index")
    }

    @Test
    fun `test position matching with occurrence range`(): Unit = runTest {
        // Arrange - Test that position matching works correctly with SemanticDB ranges
        val uri = URI.create("file:///test.groovy")
        val content = """
            class TestClass {
                def myMethod() {
                    return "test"
                }
            }
        """.trimIndent()

        compilationService.compile(uri, content)

        val methodSymbolId = "TestClass#myMethod()."

        val doc = SemanticDocument(
            uri = uri,
            symbols = listOf(
                SymbolInfo(
                    symbol = "TestClass#",
                    kind = SymbolKind.CLASS,
                    range = Range(0, 6, 0, 15),
                    name = "TestClass",
                    owner = null,
                ),
                SymbolInfo(
                    symbol = methodSymbolId,
                    kind = SymbolKind.METHOD,
                    range = Range(1, 8, 1, 16),
                    name = "myMethod",
                    owner = "TestClass#",
                ),
            ),
            occurrences = listOf(
                SymbolOccurrence(
                    symbol = methodSymbolId,
                    range = Range(1, 8, 1, 16),
                    role = OccurrenceRole.DEFINITION,
                ),
            ),
        )

        workspaceIndex.updateDocument(uri, doc, sourceText = content)

        // Act - Find references at different positions within the method name range
        val referencesAtStart = referenceProvider.provideReferences(
            uri.toString(),
            Position(1, 8), // Start of "myMethod"
            includeDeclaration = true,
        ).toList()

        val referencesAtMiddle = referenceProvider.provideReferences(
            uri.toString(),
            Position(1, 12), // Middle of "myMethod"
            includeDeclaration = true,
        ).toList()

        val expected = listOf(Location(uri.toString(), LspRange(Position(1, 8), Position(1, 16))))
        assertEquals(expected, referencesAtStart)
        assertEquals(expected, referencesAtMiddle)
    }
}
