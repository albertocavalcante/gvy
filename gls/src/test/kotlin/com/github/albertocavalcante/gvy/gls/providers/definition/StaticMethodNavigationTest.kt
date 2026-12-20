// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContentGenerator
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverProvider
import com.github.albertocavalcante.gvy.gls.providers.references.ReferenceProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StaticMethodNavigationTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var documentProvider: DocumentProvider
    private lateinit var definitionProvider: DefinitionProvider
    private lateinit var referenceProvider: ReferenceProvider
    private lateinit var hoverProvider: HoverProvider

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        documentProvider = DocumentProvider()
        definitionProvider = DefinitionProvider(compilationService = compilationService)
        referenceProvider = ReferenceProvider(compilationService = compilationService)
        val semanticResolver = SemanticTypeResolver(compilationService.classpathService.getTypeSolver())
        hoverProvider = HoverProvider(compilationService, documentProvider, HoverContentGenerator(semanticResolver))
    }

    @AfterEach
    fun tearDown() {
        compilationService.clearCaches()
    }

    @Test
    fun `one-line implicit static method call navigates to declaration and round-trips references`(): Unit =
        runBlocking {
            val uri = URI.create("file:///Edit.groovy")
            val source = "class Edit { static String value() { 'x' }; static String call() { value() } }"
            documentProvider.put(uri, source)
            assertTrue(compilationService.compile(uri, source).isSuccess)

            val declarationStart = source.indexOf("value()")
            val callStart = source.lastIndexOf("value()")
            assertEquals(27, declarationStart)
            assertEquals(67, callStart)

            val definition = definitionProvider
                .provideDefinitions(uri.toString(), Position(0, callStart))
                .toList()
                .single()
            assertEquals(uri.toString(), definition.uri)
            assertEquals(0, definition.range.start.line)
            assertTrue(
                definition.range.start.character < callStart,
                "Expected declaration before call site $callStart, got ${definition.range}",
            )

            val links = definitionProvider.provideDefinitionLinks(uri.toString(), Position(0, callStart)).toList()
            val link = links.single()
            assertEquals(
                Range(Position(0, callStart), Position(0, callStart + "value".length)),
                link.originSelectionRange,
            )
            assertEquals(definition.range, link.targetRange)

            val hover = hoverProvider.provideHover(uri.toString(), Position(0, callStart))
            assertNotNull(hover, "Hover should identify Edit.value()")
            val hoverText = hover.contents.right.value
            assertTrue(hoverText.contains("value"), "Hover should mention value(): $hoverText")

            val expectedRanges = setOf(
                Range(Position(0, declarationStart), Position(0, declarationStart + "value".length)),
                Range(Position(0, callStart), Position(0, callStart + "value".length)),
            )
            val refsFromCall = referenceProvider.provideReferences(
                uri.toString(),
                Position(0, callStart),
                includeDeclaration = true,
            ).toList().map { it.range }.toSet()
            val refsFromDeclaration = referenceProvider.provideReferences(
                uri.toString(),
                Position(0, declarationStart),
                includeDeclaration = true,
            ).toList().map { it.range }.toSet()
            val refsExcludingDeclaration = referenceProvider.provideReferences(
                uri.toString(),
                Position(0, declarationStart),
                includeDeclaration = false,
            ).toList().map { it.range }.toSet()

            assertEquals(expectedRanges, refsFromCall, "References from call site should include declaration and call")
            assertEquals(expectedRanges, refsFromDeclaration, "References from declaration should round-trip")
            assertEquals(
                setOf(Range(Position(0, callStart), Position(0, callStart + "value".length))),
                refsExcludingDeclaration,
                "References excluding declaration should return only call site",
            )
        }

    @Test
    fun `aliased static calls select the source callee rather than a same-named argument`(): Unit = runBlocking {
        val uri = URI.create("file:///AliasedCalls.groovy")
        val source = """
            package example
            import static example.A.foo as callFoo

            class A {
                static int foo(int n) { n }
            }
            class B {
                static int run() {
                    int foo = 1
                    callFoo(foo)
                }
            }
        """.trimIndent()
        documentProvider.put(uri, source)
        assertTrue(compilationService.compile(uri, source).isSuccess)

        val declaration = Position(4, source.lines()[4].indexOf("foo"))
        val callee = Position(9, source.lines()[9].indexOf("callFoo"))
        val declarationRange = Range(declaration, Position(4, declaration.character + "foo".length))
        val calleeRange = Range(callee, Position(9, callee.character + "callFoo".length))
        val links = definitionProvider.provideDefinitionLinks(uri.toString(), callee).toList()
        val link = links.single()
        assertEquals(uri.toString(), link.targetUri)
        assertEquals(declaration.line, link.targetRange.start.line)
        assertEquals(calleeRange, link.originSelectionRange)

        for (cursor in listOf(declaration, callee)) {
            val references = referenceProvider.provideReferences(
                uri.toString(),
                cursor,
                includeDeclaration = true,
            ).toList().map { it.range }.toSet()
            assertEquals(setOf(declarationRange, calleeRange), references)
        }
    }

    // TODO(#3031): Cover static call selectors with multiline argument lists.
    @Test
    fun `multiline implicit and explicit static calls resolve to declaration and round-trip references`(): Unit =
        runBlocking {
            val uri = URI.create("file:///MultiEdit.groovy")
            val source = """
                class Edit {
                    static String value() {
                        'x'
                    }

                    static String callImplicit() {
                        value()
                    }

                    static String callExplicit() {
                        Edit.value()
                    }
                }
            """.trimIndent()
            documentProvider.put(uri, source)
            assertTrue(compilationService.compile(uri, source).isSuccess)

            val declLine = 1
            val declCol = source.lines()[declLine].indexOf("value")
            val implicitLine = 6
            val implicitCol = source.lines()[implicitLine].indexOf("value")
            val explicitLine = 10
            val explicitCol = source.lines()[explicitLine].indexOf("value")

            val implicitDef = definitionProvider
                .provideDefinitions(uri.toString(), Position(implicitLine, implicitCol))
                .toList()
                .single()
            val explicitDef = definitionProvider
                .provideDefinitions(uri.toString(), Position(explicitLine, explicitCol))
                .toList()
                .single()

            assertEquals(declLine, implicitDef.range.start.line)
            assertEquals(explicitDef.range, implicitDef.range)

            val expectedRanges = setOf(
                Range(Position(declLine, declCol), Position(declLine, declCol + "value".length)),
                Range(Position(implicitLine, implicitCol), Position(implicitLine, implicitCol + "value".length)),
                Range(Position(explicitLine, explicitCol), Position(explicitLine, explicitCol + "value".length)),
            )
            val refsFromImplicit = referenceProvider.provideReferences(
                uri.toString(),
                Position(implicitLine, implicitCol),
                includeDeclaration = true,
            ).toList().map { it.range }.toSet()
            val refsFromExplicit = referenceProvider.provideReferences(
                uri.toString(),
                Position(explicitLine, explicitCol),
                includeDeclaration = true,
            ).toList().map { it.range }.toSet()
            val refsFromDecl = referenceProvider.provideReferences(
                uri.toString(),
                Position(declLine, declCol),
                includeDeclaration = true,
            ).toList().map { it.range }.toSet()

            assertEquals(expectedRanges, refsFromImplicit)
            assertEquals(expectedRanges, refsFromExplicit)
            assertEquals(expectedRanges, refsFromDecl)
        }
}
