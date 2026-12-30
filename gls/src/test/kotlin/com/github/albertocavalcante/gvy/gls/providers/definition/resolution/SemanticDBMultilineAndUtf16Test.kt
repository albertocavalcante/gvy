// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.groovyparser.ast.types.Position
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionResolver
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import com.github.albertocavalcante.gvy.semantics.db.Range
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocument
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentBuilder
import com.github.albertocavalcante.gvy.semantics.db.SymbolInfo
import com.github.albertocavalcante.gvy.semantics.db.SymbolKind
import com.github.albertocavalcante.gvy.semantics.db.SymbolOccurrence
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.eclipse.lsp4j.Position as LspPosition
import org.eclipse.lsp4j.Range as LspRange

class SemanticDBMultilineAndUtf16Test {

    private val dummyNode = ClassNode("Dummy", 0, null)

    @Test
    fun `converts cross-file target range to UTF-16 columns after non-BMP characters`(): Unit = runBlocking {
        suspend fun resolveRange(filler: String): LspRange {
            val targetSource = "class Target {\n    def s = '$filler'; def helper() { 1 }\n}"
            val callerSource = "def t = new Target()\nt.helper()"
            val targetUri = URI.create("file:///test/Target.groovy")
            val callerUri = URI.create("file:///test/Caller.groovy")
            val db = compileToDb(targetUri to targetSource, callerUri to callerSource, storeSource = true)
            val strategy = SemanticDBResolutionStrategy(WorkspaceSymbolIndex(db))

            val result = strategy.resolve(
                ResolutionContext(dummyNode, callerUri, Position(1, 3), isMemberTypeUse = false),
            )
            val binary = assertInstanceOf(DefinitionResolver.DefinitionResult.Binary::class.java, result.getOrNull())
            return checkNotNull(binary.range)
        }

        // Two emojis take 4 UTF-16 code units (same as "abcd") but only 2 Groovy code points.
        val asciiRange = resolveRange("abcd")
        val emojiRange = resolveRange("\uD83D\uDE00\uD83D\uDE00")
        assertEquals(asciiRange, emojiRange)
    }

    @Test
    fun `converts target range via disk fallback when source is absent`(@TempDir dir: Path): Unit = runBlocking {
        val emojiTarget = "class Target {\n    def s = '\uD83D\uDE00\uD83D\uDE00'; def helper() { 1 }\n}"
        val asciiTarget = "class Target {\n    def s = 'abcd'; def helper() { 1 }\n}"
        val callerSource = "def t = new Target()\nt.helper()"

        val targetPath = dir.resolve("Target.groovy")
        Files.writeString(targetPath, emojiTarget, StandardCharsets.UTF_8)
        val targetUri = targetPath.toUri()
        val callerUri = dir.resolve("Caller.groovy").toUri()

        val dbNoSource = compileToDb(targetUri to emojiTarget, callerUri to callerSource, storeSource = false)
        val emojiResult = SemanticDBResolutionStrategy(WorkspaceSymbolIndex(dbNoSource)).resolve(
            ResolutionContext(dummyNode, callerUri, Position(1, 3), isMemberTypeUse = false),
        )
        val emojiRange = assertInstanceOf(
            DefinitionResolver.DefinitionResult.Binary::class.java,
            emojiResult.getOrNull(),
        ).range

        val dbAscii = compileToDb(
            URI.create("file:///ascii/Target.groovy") to asciiTarget,
            URI.create("file:///ascii/Caller.groovy") to callerSource,
            storeSource = true,
        )
        val asciiRange = assertInstanceOf(
            DefinitionResolver.DefinitionResult.Binary::class.java,
            SemanticDBResolutionStrategy(WorkspaceSymbolIndex(dbAscii)).resolve(
                ResolutionContext(dummyNode, URI.create("file:///ascii/Caller.groovy"), Position(1, 3), false),
            ).getOrNull(),
        ).range

        assertEquals(asciiRange, emojiRange)
    }

    @Test
    fun `resolves multi-line constructor call and qualified type occurrences`(): Unit = runBlocking {
        val targetUri = URI.create("file:///test/Target.groovy")
        val callerUri = URI.create("file:///test/Caller.groovy")
        val db = GroovySemanticDB()
        db.updateDocument(
            targetUri,
            SemanticDocument(
                uri = targetUri,
                symbols = listOf(
                    SymbolInfo("com/example/Target#", SymbolKind.CLASS, Range(0, 0, 2, 1), "Target", null),
                    SymbolInfo(
                        "com/example/Target#<init>(1).",
                        SymbolKind.CONSTRUCTOR,
                        Range(1, 4, 1, 20),
                        "Target",
                        "com/example/Target#",
                    ),
                ),
                occurrences = emptyList(),
            ),
        )
        db.updateDocument(
            callerUri,
            SemanticDocument(
                uri = callerUri,
                symbols = emptyList(),
                occurrences = listOf(
                    // Multi-line constructor call spanning `new com.example.\n    Target`
                    SymbolOccurrence("com/example/Target#<init>(1).", Range(1, 8, 2, 10), OccurrenceRole.CALL),
                    // Narrower multi-line class reference spanning `com.example.\n    Target`
                    SymbolOccurrence("com/example/Target#", Range(1, 12, 2, 10), OccurrenceRole.CALL),
                    // Multi-line qualified TYPE_REF
                    SymbolOccurrence("com/example/Target#", Range(4, 0, 5, 10), OccurrenceRole.TYPE_REF),
                ),
            ),
        )
        val strategy = SemanticDBResolutionStrategy(WorkspaceSymbolIndex(db))

        val onNewKeyword = strategy.resolve(ResolutionContext(dummyNode, callerUri, Position(1, 9), false))
        val onTypePart = strategy.resolve(ResolutionContext(dummyNode, callerUri, Position(2, 6), false))
        val onTypeRef = strategy.resolve(ResolutionContext(dummyNode, callerUri, Position(5, 4), false))

        val ctorResult = assertInstanceOf(
            DefinitionResolver.DefinitionResult.Binary::class.java,
            onNewKeyword.getOrNull(),
        )
        assertEquals(LspRange(LspPosition(1, 4), LspPosition(1, 20)), ctorResult.range)

        val narrowerClassResult = assertInstanceOf(
            DefinitionResolver.DefinitionResult.Binary::class.java,
            onTypePart.getOrNull(),
        )
        assertEquals(LspRange(LspPosition(0, 0), LspPosition(2, 1)), narrowerClassResult.range)

        val typeRefResult = assertInstanceOf(
            DefinitionResolver.DefinitionResult.Binary::class.java,
            onTypeRef.getOrNull(),
        )
        assertEquals("Target", typeRefResult.name)
    }

    @Test
    fun `prefers single-line occurrence over enclosing multi-line occurrence`(): Unit = runBlocking {
        val targetUri = URI.create("file:///test/Target.groovy")
        val innerUri = URI.create("file:///test/Inner.groovy")
        val callerUri = URI.create("file:///test/Caller.groovy")
        val db = GroovySemanticDB()
        db.updateDocument(
            targetUri,
            SemanticDocument(
                uri = targetUri,
                symbols = listOf(SymbolInfo("test/Outer#", SymbolKind.CLASS, Range(0, 0, 0, 11), "Outer", null)),
                occurrences = emptyList(),
            ),
        )
        db.updateDocument(
            innerUri,
            SemanticDocument(
                uri = innerUri,
                symbols = listOf(SymbolInfo("test/Inner#", SymbolKind.CLASS, Range(0, 0, 0, 11), "Inner", null)),
                occurrences = emptyList(),
            ),
        )
        db.updateDocument(
            callerUri,
            SemanticDocument(
                uri = callerUri,
                symbols = emptyList(),
                occurrences = listOf(
                    SymbolOccurrence("test/Outer#", Range(1, 0, 4, 10), OccurrenceRole.CALL),
                    SymbolOccurrence("test/Inner#", Range(2, 4, 2, 12), OccurrenceRole.TYPE_REF),
                ),
            ),
        )
        val strategy = SemanticDBResolutionStrategy(WorkspaceSymbolIndex(db))

        val result = strategy.resolve(ResolutionContext(dummyNode, callerUri, Position(2, 6), false))

        val binary = assertInstanceOf(DefinitionResolver.DefinitionResult.Binary::class.java, result.getOrNull())
        assertEquals("Inner", binary.name)
    }

    @Test
    fun `matches multi-line definition only on declaration name and never inside its body`(): Unit = runBlocking {
        val source = """
            class Worker {
                def compute() {
                    def x = unknownCall()
                    return x
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///test/Worker.groovy")
        val db = compileToDb(uri to source, storeSource = true)
        val strategy = SemanticDBResolutionStrategy(WorkspaceSymbolIndex(db))

        // On class name `Worker` (line 0, col 6) -> resolves to Worker
        val onClassName = strategy.resolve(ResolutionContext(dummyNode, uri, Position(0, 6), false))
        assertEquals(
            "Worker",
            assertInstanceOf(DefinitionResolver.DefinitionResult.Binary::class.java, onClassName.getOrNull()).name,
        )

        // On method name `compute` (line 1, col 8) -> resolves to compute
        val onMethodName = strategy.resolve(ResolutionContext(dummyNode, uri, Position(1, 8), false))
        assertEquals(
            "compute",
            assertInstanceOf(DefinitionResolver.DefinitionResult.Binary::class.java, onMethodName.getOrNull()).name,
        )

        // On unresolved dynamic call inside method body (line 2, col 20) -> must NOT match compute or Worker
        val insideBody = strategy.resolve(ResolutionContext(dummyNode, uri, Position(2, 20), false))
        assertTrue(insideBody.isLeft(), "Cursor inside method body must not match enclosing multi-line definition")

        // Without source text, a multi-line DEFINITION occurrence must also not match inside its body
        val dbWithoutSource = compileToDb(uri to source, storeSource = false)
        val strategyWithoutSource = SemanticDBResolutionStrategy(WorkspaceSymbolIndex(dbWithoutSource))
        val insideBodyNoSource = strategyWithoutSource.resolve(
            ResolutionContext(dummyNode, uri, Position(2, 20), false),
        )
        assertTrue(insideBodyNoSource.isLeft(), "Cursor inside body must not match multi-line definition without text")
    }

    @Test
    fun `does not match enclosing single-line method definition on unresolved call in body`(): Unit = runBlocking {
        val source = "class Child {\n    void h() { g() }\n}"
        val uri = URI.create("file:///test/Child.groovy")
        val db = compileToDb(uri to source, storeSource = true)
        val strategy = SemanticDBResolutionStrategy(WorkspaceSymbolIndex(db))

        // On method name `h` (line 1, col 9) -> resolves to `h`
        val onName = strategy.resolve(ResolutionContext(dummyNode, uri, Position(1, 9), false))
        assertEquals(
            "h",
            assertInstanceOf(DefinitionResolver.DefinitionResult.Binary::class.java, onName.getOrNull()).name,
        )

        // On unresolved call `g` inside single-line body (line 1, col 15) -> must NOT match `h`
        val onUnresolvedCall = strategy.resolve(ResolutionContext(dummyNode, uri, Position(1, 15), false))
        assertTrue(onUnresolvedCall.isLeft(), "Unresolved call in single-line method body must not match enclosing def")
    }

    private fun compileToDb(vararg files: Pair<URI, String>, storeSource: Boolean): GroovySemanticDB {
        val unit = CompilationUnit(CompilerConfiguration())
        files.forEach { (uri, source) ->
            unit.addSource(uri.path.substringAfterLast('/'), source)
        }
        unit.compile(Phases.CANONICALIZATION)
        val db = GroovySemanticDB()
        unit.ast.modules.forEach { module ->
            val (uri, source) = files.first { (fileUri, _) ->
                module.description.endsWith(fileUri.path.substringAfterLast('/'))
            }
            db.updateDocument(
                uri,
                SemanticDocumentBuilder(module, uri).build(),
                sourceText = if (storeSource) source else null,
            )
        }
        return db
    }
}
