// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.inlayhints

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.InlayHintsConfiguration
import com.github.albertocavalcante.gvy.gls.services.ClasspathService
import com.github.albertocavalcante.gvy.gls.services.ReflectedMethod
import com.github.albertocavalcante.gvy.semantics.native.ClasspathTypeLookup
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.syntax.Token
import org.codehaus.groovy.syntax.Types
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InlayHintsObjectPrimitiveAndUtf16Test {

    private val logger = KotlinLogging.logger {}

    @Test
    fun `does not emit type hint for explicit Object declaration while still hinting def`(): Unit = runBlocking {
        val code = """
            Object explicit = "hello"
            def inferred = "world"
        """.trimIndent()
        val service = GroovyCompilationService()
        try {
            val uri = URI.create("file:///test/ObjectDecl.groovy")
            assertTrue(service.compile(uri, code).isSuccess, "Compilation should succeed")
            val resolver = GroovySemantics(
                service.classpathService.getTypeLookup(),
                workspaceMemberLookup = service.getWorkspaceSymbolIndex(),
            )
            val provider = InlayHintsProvider(
                service,
                resolver,
                InlayHintsConfiguration(typeHints = true, parameterHints = false),
            )

            val hints = provider.provideInlayHints(fullDocParams(uri))
                .filter { it.kind == InlayHintKind.Type }

            assertEquals(1, hints.size, "Only `def inferred` should receive a type hint, got: $hints")
            assertEquals(1, hints.single().position.line)
            assertEquals(": String", hints.single().label.left)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `resolves parameter hints for primitive int receiver via memberOwner`() {
        val uri = URI.create("file:///test/PrimitiveCall.groovy")
        val code = "1.compareTo(2)"
        val parseResult = GroovyParserFacade().parse(ParseRequest(uri, code))
        val compilationService = mockk<GroovyCompilationService>(relaxed = true)
        val classpathService = mockk<ClasspathService>(relaxed = true)
        every { compilationService.getAstModel(uri) } returns parseResult.astModel
        every { compilationService.getAst(uri) } returns parseResult.ast
        every { compilationService.classpathService } returns classpathService
        every { compilationService.gdkProvider.getMethodsForType(any()) } returns emptyList()
        every { classpathService.getMethods("java.lang.Integer") } returns listOf(
            ReflectedMethod(
                name = "compareTo",
                returnType = "int",
                parameters = listOf("java.lang.Integer"),
                parameterNames = listOf("anotherInteger"),
                isStatic = false,
                isPublic = true,
                doc = "",
                declaringClass = "java.lang.Integer",
            ),
        )
        every { classpathService.loadClass("java.lang.Integer") } returns Int::class.javaObjectType
        val context = HintContext(
            astModel = parseResult.astModel,
            moduleNode = parseResult.ast,
            symbolTable = parseResult.symbolTable,
            workspaceSymbols = emptyList(),
            compilationService = compilationService,
            semantics = GroovySemantics(ClasspathTypeLookup.jre()),
            config = InlayHintsConfiguration(typeHints = false, parameterHints = true),
            logger = logger,
            sourceText = code,
        )
        val call = parseResult.astModel.getAllNodes()
            .filterIsInstance<MethodCallExpression>()
            .first { it.methodAsString == "compareTo" }

        val hints = ParameterInlayHintStrategy().generateHints(call, context)

        assertEquals(1, hints.size)
        assertEquals("anotherInteger:", hints.single().label.left)
        assertEquals(Position(0, code.lastIndexOf('2')), hints.single().position)
    }

    @Test
    fun `skips synthetic AST nodes with non-positive coordinates`() {
        val uri = URI.create("file:///test/Synthetic.groovy")
        val code = """
            class Sample {
                void process(String path) {}
                void run() {
                    process("real")
                }
            }
        """.trimIndent()
        val parseResult = GroovyParserFacade().parse(ParseRequest(uri, code))
        val compilationService = mockk<GroovyCompilationService>(relaxed = true)
        every { compilationService.getAstModel(uri) } returns parseResult.astModel
        every { compilationService.getAst(uri) } returns parseResult.ast

        val context = HintContext(
            astModel = parseResult.astModel,
            moduleNode = parseResult.ast,
            symbolTable = parseResult.symbolTable,
            workspaceSymbols = emptyList(),
            compilationService = compilationService,
            semantics = GroovySemantics(ClasspathTypeLookup.jre()),
            config = InlayHintsConfiguration(typeHints = true, parameterHints = true),
            logger = logger,
            sourceText = code,
        )

        val syntheticVar = VariableExpression("generated").apply {
            lineNumber = -1
            columnNumber = -1
        }
        val syntheticDecl = DeclarationExpression(
            syntheticVar,
            Token.newSymbol(Types.ASSIGN, -1, -1),
            ConstantExpression("hello").apply { type = ClassHelper.STRING_TYPE },
        )
        assertTrue(TypeInlayHintStrategy().generateHints(syntheticDecl, context).isEmpty())

        val realCall = parseResult.astModel.getAllNodes()
            .filterIsInstance<MethodCallExpression>()
            .first { it.methodAsString == "process" }
        val syntheticArg = ConstantExpression("input.txt").apply {
            lineNumber = -1
            columnNumber = -1
        }
        realCall.arguments = ArgumentListExpression(syntheticArg)
        assertTrue(ParameterInlayHintStrategy().generateHints(realCall, context).isEmpty())
    }

    @Test
    fun `projects type inlay hint position to UTF-16 columns after non-BMP characters`(): Unit = runBlocking {
        suspend fun typeHintPosition(filler: String): Position {
            val code = "def s = '$filler'; def name = \"hello\""
            val service = GroovyCompilationService()
            try {
                val uri = URI.create("file:///test/TypeUtf16.groovy")
                assertTrue(service.compile(uri, code).isSuccess, "Compilation should succeed")
                val resolver = GroovySemantics(
                    service.classpathService.getTypeLookup(),
                    workspaceMemberLookup = service.getWorkspaceSymbolIndex(),
                )
                val provider = InlayHintsProvider(
                    service,
                    resolver,
                    InlayHintsConfiguration(typeHints = true, parameterHints = false),
                )
                val hint = provider.provideInlayHints(fullDocParams(uri))
                    .filter { it.kind == InlayHintKind.Type }
                    .single { it.position.character > code.indexOf(';') }
                return hint.position
            } finally {
                service.shutdown()
            }
        }

        val asciiPos = typeHintPosition("abcd")
        val emojiPos = typeHintPosition("\uD83D\uDE00\uD83D\uDE00")
        val expectedCol = "def s = '\uD83D\uDE00\uD83D\uDE00'; def name = \"hello\"".let {
            it.indexOf("name") + "name".length
        }
        assertEquals(Position(0, expectedCol), emojiPos)
        assertEquals(asciiPos, emojiPos)
    }

    @Test
    fun `projects parameter inlay hint positions to UTF-16 columns after non-BMP characters`(): Unit = runBlocking {
        suspend fun parameterHintPositions(filler: String): List<Position> {
            val code = """
                class Sample {
                    void greet(String who, int times) {}
                    void run() {
                        def s = '$filler'; greet("world", 3)
                    }
                }
            """.trimIndent()
            val service = GroovyCompilationService()
            try {
                val uri = URI.create("file:///test/ParamUtf16.groovy")
                assertTrue(service.compile(uri, code).isSuccess, "Compilation should succeed")
                val resolver = GroovySemantics(
                    service.classpathService.getTypeLookup(),
                    workspaceMemberLookup = service.getWorkspaceSymbolIndex(),
                )
                val provider = InlayHintsProvider(
                    service,
                    resolver,
                    InlayHintsConfiguration(typeHints = false, parameterHints = true),
                )
                val hints = provider.provideInlayHints(fullDocParams(uri))
                    .filter { it.kind == InlayHintKind.Parameter }
                assertEquals(listOf("who:", "times:"), hints.map { it.label.left })
                return hints.map { it.position }
            } finally {
                service.shutdown()
            }
        }

        val asciiPositions = parameterHintPositions("abcd")
        val emojiPositions = parameterHintPositions("\uD83D\uDE00\uD83D\uDE00")
        val callLine = "        def s = '\uD83D\uDE00\uD83D\uDE00'; greet(\"world\", 3)"
        assertEquals(
            listOf(
                Position(3, callLine.indexOf("\"world\"")),
                Position(3, callLine.lastIndexOf('3')),
            ),
            emojiPositions,
        )
        assertEquals(asciiPositions, emojiPositions)
    }

    private fun fullDocParams(uri: URI): InlayHintParams = InlayHintParams(
        TextDocumentIdentifier(uri.toString()),
        Range(Position(0, 0), Position(100, 0)),
    )
}
