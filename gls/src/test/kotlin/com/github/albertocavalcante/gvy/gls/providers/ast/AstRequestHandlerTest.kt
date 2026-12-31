// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.api.AnalysisCompilerPolicy
import com.github.albertocavalcante.groovyparser.ast.NativeAstNode
import com.github.albertocavalcante.groovyparser.ast.NativeAstTreeConverter
import com.github.albertocavalcante.groovyparser.ast.NodeRelationshipTracker
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.visitor.RecursiveAstVisitor
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import groovy.lang.GroovyClassLoader
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.future.await
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AstRequestHandlerTest {

    private val compilationService = mockk<GroovyCompilationService>()
    private val nativeConverter = mockk<NativeAstTreeConverter>()
    private val documents = DocumentProvider()

    @Test
    fun `getAst returns Native AST when requested`(): Unit = runTest {
        val uri = "file:///test.groovy"
        val params = AstParams(uri, "native")

        val source = "class Example {}"
        val parseResult = GroovyParserFacade().parse(
            ParseRequest(URI.create(uri), source, compilePhase = Phases.CANONICALIZATION),
        )
        try {
            assertEquals(Phases.CANONICALIZATION, parseResult.sourceUnit.phase)
            assertTrue(parseResult.sourceUnit.isPhaseComplete)
            assertNotNull(parseResult.ast)

            documents.put(URI.create(uri), source, DocumentVersion.of(1))
            coEvery { compilationService.compileTransient(URI.create(uri), source, Phases.CANONICALIZATION) } returns
                parseResult
            val handler = AstRequestHandler(
                compilationService,
                nativeConverter,
                documents,
                supervisedScope(),
            )

            val astNode = NativeAstNode("node-1", "ModuleNode", null, emptyList(), emptyMap())
            every { nativeConverter.convert(any(), source) } returns astNode

            val result = handler.getAst(params).await()

            assertNotNull(result)
            assertEquals("native", result.parser)
            val expectedJson = "{\"dtoKind\":\"native\", \"id\":\"node-1\", \"type\":\"ModuleNode\", " +
                "\"range\":null, \"children\":[], \"properties\":{}}"
            val expectedElement = Json.parseToJsonElement(expectedJson)
            val actualElement = Json.parseToJsonElement(result.ast)
            assertEquals(expectedElement, actualElement)
        } finally {
            parseResult.compilationUnit.classLoader.close()
        }
    }

    @Test
    fun `getAst rejects legacy core parser with InvalidParams`(): Unit = runTest {
        val uri = URI("file:///test.groovy")
        documents.put(uri, "class Example {}", DocumentVersion.of(1))
        val handler = AstRequestHandler(
            compilationService,
            nativeConverter,
            documents,
            supervisedScope(),
        )

        val error = assertFailsWith<ResponseErrorException> {
            handler.getAst(AstParams(uri.toString(), "core")).await()
        }
        assertEquals(ResponseErrorCode.InvalidParams.value, error.responseError.code)
        assertEquals("Unsupported AST parser: core", error.responseError.message)
    }

    @Test
    fun `AST export omits ranges ambiguous after a supplementary character`(): Unit = runTest {
        val uri = URI("file:///test.groovy")
        val source = "class Example { String before; String emoji = '😀'; String after }"
        val parsed = GroovyParserFacade().parse(
            ParseRequest(uri = uri, content = source, compilePhase = Phases.CANONICALIZATION),
        )
        assertNotNull(parsed.ast)
        documents.put(uri, source, DocumentVersion.of(1))
        coEvery { compilationService.compileTransient(uri, source, Phases.CANONICALIZATION) } returns parsed
        val realHandler =
            AstRequestHandler(
                compilationService,
                NativeAstTreeConverter(),
                documents,
                supervisedScope(),
            )

        val result = realHandler.getAst(AstParams(uri.toString(), "native")).await()
        val dto = Json.decodeFromString<AstNodeDto>(result.ast)
        val cls = dto.children.single { it.properties["name"] == "Example" }
        val after = cls.children.single {
            it.properties["name"] == "after" && it.type == "FieldNode"
        }
        assertEquals(null, after.range, "native")
    }

    @Test
    fun `AST uses synchronized Unicode CRLF text and reports its identity`(): Unit = runTest {
        val uri = URI("file:///snapshot.groovy")
        val source = "class Fresh { String face = '😀' }\r\n"
        val parsed = GroovyParserFacade().parse(
            ParseRequest(uri = uri, content = source, compilePhase = Phases.CANONICALIZATION),
        )
        documents.put(uri, source, DocumentVersion.of(7))
        coEvery { compilationService.compileTransient(uri, source, Phases.CANONICALIZATION) } returns parsed
        val handler = AstRequestHandler(
            compilationService,
            NativeAstTreeConverter(),
            documents,
            supervisedScope(),
        )
        val hash = "ffde05cbe9db6557f55bd0d9388b9d60650c6ec0db82ce7c4fea0d7515ae943e"

        val result = handler.getAst(AstParams(uri.toString(), "native", hash)).await()
        assertEquals(7, result.documentVersion)
        assertEquals(hash, result.sourceHash)
        val tree = Json.decodeFromString<AstNodeDto>(result.ast)
        assertEquals("Fresh", tree.children.single { it.properties["name"] == "Fresh" }.properties["name"])
    }

    @Test
    fun `AST rejects a reopened document even when text and version repeat`(): Unit = runTest {
        val uri = URI("file:///snapshot.groovy")
        val source = "class Fresh {}"
        val parsed = GroovyParserFacade().parse(
            ParseRequest(uri = uri, content = source, compilePhase = Phases.CANONICALIZATION),
        )
        documents.put(uri, source, DocumentVersion.of(1))
        coEvery { compilationService.compileTransient(uri, source, Phases.CANONICALIZATION) } coAnswers {
            documents.remove(uri)
            documents.put(uri, source, DocumentVersion.of(1))
            parsed
        }
        val handler = AstRequestHandler(
            compilationService,
            NativeAstTreeConverter(),
            documents,
            supervisedScope(),
        )
        val error = assertFailsWith<ResponseErrorException> {
            handler.getAst(AstParams(uri.toString(), "native")).await()
        }
        assertEquals(ResponseErrorCode.ContentModified.value, error.responseError.code)
    }

    @Test
    fun `AST rejects mismatched hashes and invalid inputs`(): Unit = runTest {
        val uri = URI("file:///snapshot.groovy")
        documents.put(uri, "class Fresh {}", DocumentVersion.of(1))
        val handler = AstRequestHandler(
            compilationService,
            nativeConverter,
            documents,
            supervisedScope(),
        )
        val cases = listOf(
            AstParams(uri.toString(), "native", "wrong") to ResponseErrorCode.ContentModified,
            AstParams(uri.toString(), "core") to ResponseErrorCode.InvalidParams,
            AstParams(uri.toString(), "unknown") to ResponseErrorCode.InvalidParams,
            AstParams("not a uri", "native") to ResponseErrorCode.InvalidParams,
            AstParams("file:relative.groovy", "native") to ResponseErrorCode.InvalidParams,
            AstParams(null, "native") to ResponseErrorCode.InvalidParams,
            AstParams(uri.toString(), null) to ResponseErrorCode.InvalidParams,
            AstParams("file:///missing.groovy", "native") to ResponseErrorCode.RequestFailed,
        )
        for ((params, expected) in cases) {
            val error = assertFailsWith<ResponseErrorException> { handler.getAst(params).await() }
            assertEquals(expected.value, error.responseError.code)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancelling AST request cancels transient compilation`(): Unit = runTest {
        val uri = URI("file:///snapshot.groovy")
        val source = "class Fresh {}"
        val started = CompletableDeferred<Unit>()
        val blocked = CompletableDeferred<ParseResult>()
        val cancelled = CompletableDeferred<Unit>()
        documents.put(uri, source, DocumentVersion.of(1))
        coEvery { compilationService.compileTransient(uri, source, Phases.CANONICALIZATION) } coAnswers {
            started.complete(Unit)
            try {
                blocked.await()
            } catch (error: CancellationException) {
                cancelled.complete(Unit)
                throw error
            }
        }
        val handler = AstRequestHandler(
            compilationService,
            nativeConverter,
            documents,
            supervisedScope(),
        )
        val request = handler.getAst(AstParams(uri.toString(), "native"))
        runCurrent()
        assertTrue(started.isCompleted)
        request.cancel(true)
        runCurrent()
        assertTrue(request.isCancelled)
        assertTrue(cancelled.isCompleted)
    }

    @Test
    fun `AST rejects an edit during compilation`(): Unit = runTest {
        val uri = URI("file:///snapshot.groovy")
        val source = "class Fresh {}"
        val parsed = GroovyParserFacade().parse(
            ParseRequest(uri = uri, content = source, compilePhase = Phases.CANONICALIZATION),
        )
        documents.put(uri, source, DocumentVersion.of(1))
        coEvery { compilationService.compileTransient(uri, source, Phases.CANONICALIZATION) } coAnswers {
            documents.update(uri, "class Newer {}", DocumentVersion.of(2))
            parsed
        }
        val handler = AstRequestHandler(
            compilationService,
            NativeAstTreeConverter(),
            documents,
            supervisedScope(),
        )
        val error = assertFailsWith<ResponseErrorException> {
            handler.getAst(AstParams(uri.toString(), "native")).await()
        }
        assertEquals(ResponseErrorCode.ContentModified.value, error.responseError.code)
    }

    @Test
    fun `AST rejects a change made while the tree is converted`(): Unit = runTest {
        val uri = URI("file:///snapshot.groovy")
        val source = "class Fresh {}"
        val parsed = GroovyParserFacade().parse(
            ParseRequest(uri = uri, content = source, compilePhase = Phases.CANONICALIZATION),
        )
        documents.put(uri, source, DocumentVersion.of(1))
        coEvery { compilationService.compileTransient(uri, source, Phases.CANONICALIZATION) } returns parsed
        val node = NativeAstNode("node", "ModuleNode", null, emptyList(), emptyMap())
        every { nativeConverter.convert(any(), source) } answers {
            documents.update(uri, "class Newer {}", DocumentVersion.of(2))
            node
        }
        val handler = AstRequestHandler(
            compilationService,
            nativeConverter,
            documents,
            supervisedScope(),
        )
        val error = assertFailsWith<ResponseErrorException> {
            handler.getAst(AstParams(uri.toString(), "native")).await()
        }
        assertEquals(ResponseErrorCode.ContentModified.value, error.responseError.code)
    }

    @Test
    fun `AST rejects an unavailable or mismatched requested source tree`(): Unit = runTest {
        val uri = URI("file:///snapshot.groovy")
        val source = "class Fresh {}"
        val parser = GroovyParserFacade()
        val parsed = parser.parse(ParseRequest(uri, source, compilePhase = Phases.CANONICALIZATION))
        val other = parser.parse(
            ParseRequest(URI("file:///Other.groovy"), "class Other {}", compilePhase = Phases.CANONICALIZATION),
        )
        documents.put(uri, source, DocumentVersion.of(1))
        val handler = AstRequestHandler(
            compilationService,
            nativeConverter,
            documents,
            supervisedScope(),
        )
        try {
            val unavailable = listOf(
                parsed.copy(ast = null),
                parsed.copy(ast = other.ast),
                parsed.copy(sourceUnit = other.sourceUnit),
                other,
            )
            for (result in unavailable) {
                coEvery { compilationService.compileTransient(uri, source, Phases.CANONICALIZATION) } returns result
                val error = assertFailsWith<ResponseErrorException> {
                    handler.getAst(AstParams(uri.toString(), "native")).await()
                }
                assertEquals(ResponseErrorCode.RequestFailed.value, error.responseError.code, "native")
            }
        } finally {
            parsed.compilationUnit.classLoader.close()
            other.compilationUnit.classLoader.close()
        }
    }

    enum class LoaderCompletion {
        SUCCESS,
        UNAVAILABLE_AST,
        CONVERTER_FAILURE,
        POST_PARSE_CANCELLATION,
        STALE_SOURCE,
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @ParameterizedTest(name = "{0}")
    @EnumSource(LoaderCompletion::class)
    fun `AST releases only its owned transient loader for every completion path`(
        completion: LoaderCompletion,
        @TempDir directory: Path,
    ): Unit = runTest {
        val uri = URI("file:///LoaderFixture.groovy")
        val source = "class LoaderFixture {}"
        val requestOwner = SupervisorJob()
        OwnedParseFixture(directory, javaClass.classLoader).use { fixture ->
            val compiled = fixture.compile(uri, source)
            val parsed = if (completion == LoaderCompletion.UNAVAILABLE_AST) compiled.copy(ast = null) else compiled
            documents.put(uri, source, DocumentVersion.of(1))
            coEvery { compilationService.compileTransient(uri, source, Phases.CANONICALIZATION) } coAnswers {
                // TODO(#2063): Investigate pinned jqwik/Platform discovery of coroutine enum dispatch.
                //   Recheck anonymous enum helpers when qualifying the supported dependency stack.
                //   See: https://github.com/albertocavalcante/gvy/issues/2063
                if (completion == LoaderCompletion.POST_PARSE_CANCELLATION) requestOwner.cancel()
                if (completion ==
                    LoaderCompletion.STALE_SOURCE
                ) {
                    documents.update(uri, "class Edited {}", DocumentVersion.of(2))
                }
                parsed
            }
            val conversionFailure = IllegalStateException("controlled projection failure")
            val converter = if (completion == LoaderCompletion.CONVERTER_FAILURE) {
                mockk<NativeAstTreeConverter> {
                    every { convert(any(), source) } throws conversionFailure
                }
            } else {
                NativeAstTreeConverter()
            }
            val handler = AstRequestHandler(
                compilationService,
                converter,
                documents,
                CoroutineScope(coroutineContext + requestOwner),
            )
            try {
                assertLoaderOutcome(completion, handler, uri, conversionFailure)
                runCurrent()
                fixture.assertReleased()
            } finally {
                requestOwner.cancel()
            }
        }
    }

    private suspend fun assertLoaderOutcome(
        completion: LoaderCompletion,
        handler: AstRequestHandler,
        uri: URI,
        conversionFailure: IllegalStateException,
    ) {
        val projection = "native"
        when (completion) {
            LoaderCompletion.SUCCESS -> assertTrue(
                handler.getAst(AstParams(uri.toString(), projection)).await().ast.isNotBlank(),
            )
            LoaderCompletion.UNAVAILABLE_AST,
            LoaderCompletion.STALE_SOURCE,
            -> {
                val error = assertFailsWith<ResponseErrorException> {
                    handler.getAst(AstParams(uri.toString(), projection)).await()
                }
                val expected = if (completion == LoaderCompletion.STALE_SOURCE) {
                    ResponseErrorCode.ContentModified
                } else {
                    ResponseErrorCode.RequestFailed
                }
                assertEquals(expected.value, error.responseError.code)
            }
            LoaderCompletion.CONVERTER_FAILURE -> {
                val error = assertFailsWith<IllegalStateException> {
                    handler.getAst(AstParams(uri.toString(), projection)).await()
                }
                // Coroutine stacktrace recovery may copy the exception across the future boundary.
                assertEquals(conversionFailure.message, error.message)
            }
            LoaderCompletion.POST_PARSE_CANCELLATION -> assertFailsWith<CancellationException> {
                handler.getAst(AstParams(uri.toString(), projection)).await()
            }
        }
    }

    private class OwnedParseFixture(private val directory: Path, parent: ClassLoader) : AutoCloseable {
        private val marker = UUID.randomUUID().toString()
        private val ownedResource = "gvy-ast-owned-$marker.txt"
        private val parentResource = "gvy-ast-parent-$marker.txt"
        private val transformResource = "gvy-ast-transform-$marker.txt"
        private val parentLoader = CountingLoader(parent)
        private val transformLoader = CountingLoader(parent)
        private val ownedLoader = CountingLoader(parentLoader)

        fun compile(uri: URI, source: String): ParseResult {
            addResource(parentLoader, "parent", parentResource)
            addResource(transformLoader, "transform", transformResource)
            addResource(ownedLoader, "owned", ownedResource)
            val configuration = CompilerConfiguration()
            AnalysisCompilerPolicy.apply(configuration)
            val unit = CompilationUnit(configuration, null, ownedLoader, transformLoader)
            val sourceUnit = unit.addSource(uri.path, source)
            unit.compile(Phases.CANONICALIZATION)
            assertSame(ownedLoader, unit.classLoader)
            assertSame(transformLoader, unit.transformLoader)
            assertEquals(Phases.CANONICALIZATION, sourceUnit.phase)
            assertTrue(sourceUnit.isPhaseComplete)
            assertEquals(0, ownedLoader.closes)
            assertEquals(0, parentLoader.closes)
            assertEquals(0, transformLoader.closes)
            assertNotNull(ownedLoader.getResource(ownedResource))
            assertNotNull(parentLoader.getResource(parentResource))
            assertNotNull(transformLoader.getResource(transformResource))
            val ast = assertNotNull(sourceUnit.ast)
            assertSame(sourceUnit, ast.context)
            val model = RecursiveAstVisitor(NodeRelationshipTracker())
            model.visitModule(ast, uri)
            val symbols = SymbolTable()
            symbols.buildFromVisitor(model)
            return ParseResult(
                ast = ast,
                compilationUnit = unit,
                sourceUnit = sourceUnit,
                diagnostics = emptyList(),
                symbolTable = symbols,
                astModel = model,
                outcome = ParseOutcome(requestedPhase = Phases.CANONICALIZATION),
            )
        }

        fun assertReleased() {
            assertEquals(1, ownedLoader.closes, "The request-owned loader must close exactly once")
            assertNull(ownedLoader.getResource(ownedResource), "Its own resource must no longer be reachable")
            assertEquals(0, parentLoader.closes, "The parent is borrowed")
            assertNotNull(parentLoader.getResource(parentResource))
            assertEquals(0, transformLoader.closes, "The shared transform loader is borrowed")
            assertNotNull(transformLoader.getResource(transformResource))
        }

        private fun addResource(loader: GroovyClassLoader, child: String, name: String) {
            val root = Files.createDirectories(directory.resolve(child))
            Files.writeString(root.resolve(name), "test resource")
            loader.addClasspath(root.toString())
            assertNotNull(loader.getResource(name), "Resource control must be live before dispatch")
        }

        override fun close() {
            try {
                if (ownedLoader.closes == 0) ownedLoader.close()
            } finally {
                try {
                    transformLoader.close()
                } finally {
                    parentLoader.close()
                }
            }
        }
    }

    private class CountingLoader(parent: ClassLoader) : GroovyClassLoader(parent) {
        var closes = 0
            private set

        override fun close() {
            super.close()
            closes++
        }
    }

    private fun TestScope.supervisedScope(): CoroutineScope = CoroutineScope(coroutineContext + SupervisorJob())
}
