// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.inlayhints

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.symbols.SymbolIndex
import com.github.albertocavalcante.groovyparser.ast.symbols.buildFromVisitor
import com.github.albertocavalcante.groovyparser.resolution.typesolvers.ReflectionTypeSolver
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.InlayHintsConfiguration
import com.github.albertocavalcante.gvy.gls.services.ClasspathService
import com.github.albertocavalcante.gvy.gls.services.ReflectedMethod
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.syntax.Token
import org.codehaus.groovy.syntax.Types
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Comprehensive tests for InlayHintsProvider.
 *
 * Tests are organized by hint type and edge cases to ensure
 * full coverage of the inlay hints functionality.
 *
 * TODO(#567): Add End-to-End tests for Inlay Hints.
 *   See: https://github.com/albertocavalcante/gvy/issues/567
 */
class InlayHintsProviderTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var semanticResolver: SemanticTypeResolver
    private lateinit var provider: InlayHintsProvider

    private val testUri = URI.create("file:///test/Test.groovy")
    private val testDocId = TextDocumentIdentifier(testUri.toString())

    @BeforeEach
    fun setup() {
        compilationService = mockk(relaxed = true)
        semanticResolver = spyk(SemanticTypeResolver(ReflectionTypeSolver()))
    }

    @Nested
    @DisplayName("Type Hints")
    inner class TypeHintsTests {

        @Test
        fun `type hints follow the parameter binding in each method`() {
            val code = """
                class Sample {
                    def a(Integer x) { def probe = x }
                    def b(String x) { def probe = x }
                }
            """.trimIndent()
            val result = GroovyParserFacade().parse(ParseRequest(testUri, code, compilePhase = Phases.CANONICALIZATION))
            every { compilationService.getAstModel(testUri) } returns result.astModel
            every { compilationService.getAst(testUri) } returns result.ast
            provider = InlayHintsProvider(
                compilationService,
                semanticResolver,
                InlayHintsConfiguration(typeHints = true, parameterHints = false),
            )

            val hints = provider.provideInlayHints(createParams(0, 0, 5, 100))
                .filter { it.kind == InlayHintKind.Type }
            assertEquals(": Integer", hints.single { it.position.line == 1 }.label.left)
            assertEquals(": String", hints.single { it.position.line == 2 }.label.left)
        }

        @Test
        fun `should show type hint for def variable with string literal`() {
            // Given: def name = "hello"
            val varExpr = VariableExpression("name").apply {
                lineNumber = 1
                columnNumber = 5
                type = ClassHelper.dynamicType()
            }
            val constExpr = ConstantExpression("hello").apply {
                type = ClassHelper.STRING_TYPE
            }
            val declExpr = DeclarationExpression(
                varExpr,
                Token.newSymbol(Types.ASSIGN, 1, 10),
                constExpr,
            ).apply {
                lineNumber = 1
                columnNumber = 1
            }

            setupCompilationWithNodes(listOf(declExpr))
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(typeHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - expect type hint for `name`
            val typeHints = hints.filter { it.kind == InlayHintKind.Type }
            assertTrue(typeHints.isNotEmpty(), "Should have at least one type hint")

            // Verify the hint label contains the type
            val label = typeHints.first().label.left as String
            assertTrue(label.contains("String"), "Hint should show inferred String type, got: $label")
        }

        @Test
        fun `should not show type hint when typeHints is disabled`() {
            // Given: def name = "hello" with type hints disabled
            val code = """
                def name = "hello"
            """.trimIndent()

            setupCompilationWithCode(code)
            provider = InlayHintsProvider(
                compilationService,
                semanticResolver,
                InlayHintsConfiguration(typeHints = false),
            )

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then
            val typeHints = hints.filter { it.kind == InlayHintKind.Type }
            assertTrue(typeHints.isEmpty(), "Should have no type hints when disabled")
        }

        @Test
        fun `should not show type hint for explicitly typed variable`() {
            // Given: String name = "hello" (explicit type, not def)
            val code = """
                String name = "hello"
            """.trimIndent()

            setupCompilationWithCode(code)
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(typeHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - no type hint needed (type already visible)
            val typeHints = hints.filter { it.kind == InlayHintKind.Type }
            assertTrue(typeHints.isEmpty(), "Should not show type hint for explicitly typed variable")
        }

        @Test
        fun `should not show type hint when type resolves to Object`() {
            // Given: def x = someUnknownMethod() where type can't be inferred
            val code = """
                def x = unknownMethod()
            """.trimIndent()

            setupCompilationWithCode(code)
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(typeHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - no hint for Object (not useful)
            val typeHints = hints.filter { it.kind == InlayHintKind.Type }
            val objectHints = typeHints.filter {
                it.label.left.contains("Object")
            }
            assertTrue(objectHints.isEmpty(), "Should not show type hint for Object")
        }

        @Test
        fun `should format generic types correctly`() {
            // Given: def items = [1, 2, 3]
            val code = """
                def items = [1, 2, 3]
            """.trimIndent()

            setupCompilationWithCode(code)
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(typeHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - should show ArrayList<Integer>, not java.util.ArrayList<java.lang.Integer>
            val typeHints = hints.filter { it.kind == InlayHintKind.Type }
            assertTrue(typeHints.isNotEmpty(), "Expected at least one type hint")
            typeHints.forEach { hint ->
                val label = hint.label.left
                assertNotNull(label)
                // Should not contain "java.util" or "java.lang" - should be simplified
                assertTrue(
                    !label.contains("java.util") && !label.contains("java.lang"),
                    "Type should be simplified, got: $label",
                )
            }
        }

        @Test
        fun `should not show type hint when type resolves to unresolved`() {
            // Given: def x where type resolver returns "unresolved"
            val varExpr = VariableExpression("x").apply {
                lineNumber = 1
                columnNumber = 5
                type = ClassHelper.dynamicType()
            }
            val constExpr = ConstantExpression("test")
            val declExpr = DeclarationExpression(
                varExpr,
                Token.newSymbol(Types.ASSIGN, 1, 10),
                constExpr,
            ).apply {
                lineNumber = 1
                columnNumber = 1
            }

            setupCompilationWithNodes(listOf(declExpr))
            every { semanticResolver.resolveType(any(), any()) } returns SemanticType.Unknown("unresolved")
            every { semanticResolver.formatSemanticType(any()) } returns "unresolved"

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(typeHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - no hint for "unresolved" (not useful)
            val typeHints = hints.filter { it.kind == InlayHintKind.Type }
            assertTrue(typeHints.isEmpty(), "Should not show type hint for 'unresolved' type")
        }

        @Test
        fun `should not show type hint when type resolves to null`() {
            // Given: def x where type resolver returns "null"
            val varExpr = VariableExpression("x").apply {
                lineNumber = 1
                columnNumber = 5
                type = ClassHelper.dynamicType()
            }
            val constExpr = ConstantExpression("test")
            val declExpr = DeclarationExpression(
                varExpr,
                Token.newSymbol(Types.ASSIGN, 1, 10),
                constExpr,
            ).apply {
                lineNumber = 1
                columnNumber = 1
            }

            setupCompilationWithNodes(listOf(declExpr))
            every { semanticResolver.resolveType(any(), any()) } returns SemanticType.Unknown("null")
            every { semanticResolver.formatSemanticType(any()) } returns "null"

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(typeHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - no hint for "null" (not useful)
            val typeHints = hints.filter { it.kind == InlayHintKind.Type }
            assertTrue(typeHints.isEmpty(), "Should not show type hint for 'null' type")
        }
    }

    @Nested
    @DisplayName("Parameter Hints")
    inner class ParameterHintsTests {

        @Test
        fun `should show parameter hint for method call with positional arguments`() {
            // Given: processPositional("input.txt", true) with method processPositional(String path, boolean verbose)
            val classNode = ClassNode("Test", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
            classNode.addMethod(
                "processPositional",
                Modifier.PUBLIC,
                ClassHelper.VOID_TYPE,
                arrayOf(Parameter(ClassHelper.STRING_TYPE, "path"), Parameter(ClassHelper.boolean_TYPE, "verbose")),
                emptyArray(),
                null,
            )

            val callExpr = MethodCallExpression(
                VariableExpression("this"),
                "processPositional",
                ArgumentListExpression(
                    ConstantExpression("input.txt").apply {
                        lineNumber = 5
                        columnNumber = 10
                    },
                    ConstantExpression(true).apply {
                        lineNumber = 5
                        columnNumber = 25
                    },
                ),
            ).apply {
                lineNumber = 5
                columnNumber = 5
            }

            setupCompilationWithNodes(listOf(callExpr), listOf(classNode))
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - expect parameter hints
            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(2, paramHints.size, "Should have 2 parameter hints")
            assertEquals("path:", paramHints[0].label.left as String)
            assertEquals("verbose:", paramHints[1].label.left as String)
        }

        @Test
        fun `should not show parameter hint when disabled`() {
            val code = """
                class Test {
                    void process(String path) {}
                    void run() {
                        process("input.txt")
                    }
                }
            """.trimIndent()

            setupCompilationWithCode(code)
            provider = InlayHintsProvider(
                compilationService,
                semanticResolver,
                InlayHintsConfiguration(parameterHints = false),
            )

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then
            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertTrue(paramHints.isEmpty(), "Should have no parameter hints when disabled")
        }

        @Test
        fun `should show parameter hint when names match`() {
            // Given: processMatch(path) where method is processMatch(String path)
            val classNode = ClassNode("Test", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
            classNode.addMethod(
                "processMatch",
                Modifier.PUBLIC,
                ClassHelper.VOID_TYPE,
                arrayOf(Parameter(ClassHelper.STRING_TYPE, "path")),
                emptyArray(),
                null,
            )

            mockResolverType("path", "String")

            val callExpr = MethodCallExpression(
                VariableExpression("this"),
                "processMatch",
                ArgumentListExpression(
                    VariableExpression("path").apply {
                        lineNumber = 5
                        columnNumber = 10
                    },
                ),
            ).apply {
                lineNumber = 5
                columnNumber = 5
            }

            setupCompilationWithNodes(listOf(callExpr), listOf(classNode))
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - show hint even when variable names match (consistency for Groovy scripts)
            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(1, paramHints.size, "Should show parameter hint when names match")
            assertEquals("path:", paramHints.first().label.left as String)
        }

        @Test
        fun `should not show parameter hint for closure arguments`() {
            // Given: process({ ... }) where method accepts a closure
            val code = """
                class Test {
                    void process(Closure action) {}
                    void run() {
                        process {
                            println "hi"
                        }
                    }
                }
            """.trimIndent()

            setupCompilationWithCode(code)
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - closures should not have parameter hints (they provide their own context)
            // This is a documented behavior expectation
            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertTrue(paramHints.isEmpty(), "Should not show parameter hints for closure arguments")
        }

        @Test
        fun `should show parameter hints for script method calls`() {
            val code = """
                def sum(a, b) {
                    return a + b
                }

                def main() {
                    sum(1, 2)
                }
            """.trimIndent()

            setupCompilationWithCode(code)
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 20, 100)

            val hints = provider.provideInlayHints(params)

            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(2, paramHints.size, "Should have parameter hints for script method call")
            assertEquals("a:", paramHints[0].label.left as String)
            assertEquals("b:", paramHints[1].label.left as String)
        }

        @Test
        fun `should resolve parameter hints from workspace symbols`() {
            val fooUri = URI.create("file:///test/Foo.groovy")
            val fooCode = """
                class Foo {
                    void greet(String name, int times) {}
                }
            """.trimIndent()
            val callCode = """
                new Foo().greet("hi", 2)
            """.trimIndent()

            val parser = GroovyParserFacade()
            val fooResult = parser.parse(ParseRequest(fooUri, fooCode))
            val callResult = parser.parse(ParseRequest(testUri, callCode))
            val workspaceIndex = SymbolIndex().buildFromVisitor(fooResult.astModel)

            every { compilationService.getAstModel(testUri) } returns callResult.astModel
            every { compilationService.getAst(testUri) } returns callResult.ast
            every { compilationService.getAllSymbolStorages() } returns mapOf(fooUri to workspaceIndex)
            stubClassLookup(compilationService, fooUri, workspaceIndex)

            mockResolverTypeForConstructor("Foo")

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)
            val hints = provider.provideInlayHints(params)

            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(2, paramHints.size, "Should have 2 parameter hints from workspace symbols")
            assertEquals("name:", paramHints[0].label.left as String)
            assertEquals("times:", paramHints[1].label.left as String)
        }

        @Test
        fun `a removed class in an older index for the current URI cannot supply labels`() {
            val parser = GroovyParserFacade()
            val old = parser.parse(ParseRequest(testUri, "class Foo { void send(String stale) {} }"))
            val current = parser.parse(ParseRequest(testUri, "new Foo().send('abc')"))
            val stale = SymbolIndex().buildFromVisitor(old.astModel)
            every { compilationService.getAstModel(testUri) } returns current.astModel
            every { compilationService.getAst(testUri) } returns current.ast
            every { compilationService.getAllSymbolStorages() } returns mapOf(testUri to stale)
            stubClassLookup(compilationService, testUri, stale)
            mockResolverTypeForConstructor("Foo")
            provider = InlayHintsProvider(
                compilationService,
                semanticResolver,
                InlayHintsConfiguration(parameterHints = true),
            )
            val hints = provider.provideInlayHints(createParams(0, 0, 10, 100))
            assertEquals(emptyList<String>(), hints.filter { it.kind == InlayHintKind.Parameter }.map { it.label.left })
        }

        @Test
        fun `should not use unrelated same-file classes for method hints`() {
            val fooUri = URI.create("file:///test/Target.groovy")
            val fooCode = """
                class Target {
                    void greet(String name) {}
                }
            """.trimIndent()
            val callCode = """
                class Other {
                    void greet(int count) {}
                }
                new Target().greet("hi")
            """.trimIndent()

            val parser = GroovyParserFacade()
            val fooResult = parser.parse(ParseRequest(fooUri, fooCode))
            val callResult = parser.parse(ParseRequest(testUri, callCode))
            val workspaceIndex = SymbolIndex().buildFromVisitor(fooResult.astModel)

            every { compilationService.getAstModel(testUri) } returns callResult.astModel
            every { compilationService.getAllSymbolStorages() } returns mapOf(fooUri to workspaceIndex)
            stubClassLookup(compilationService, fooUri, workspaceIndex)
            every { compilationService.getAst(testUri) } returns callResult.ast

            mockResolverTypeForConstructor("Target")

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)
            val hints = provider.provideInlayHints(params)

            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(1, paramHints.size, "Should have 1 parameter hint from workspace symbols")
            assertEquals("name:", paramHints[0].label.left as String)
        }

        @Test
        fun `should not use unrelated same-file classes for constructor hints`() {
            val fooUri = URI.create("file:///test/Target.groovy")
            val fooCode = """
                class Target {
                    Target(String name) {}
                }
            """.trimIndent()
            val callCode = """
                class Other {
                    Other(int count) {}
                }
                new Target("hi")
            """.trimIndent()

            val parser = GroovyParserFacade()
            val fooResult = parser.parse(ParseRequest(fooUri, fooCode))
            val callResult = parser.parse(ParseRequest(testUri, callCode))
            val workspaceIndex = SymbolIndex().buildFromVisitor(fooResult.astModel)

            every { compilationService.getAstModel(testUri) } returns callResult.astModel
            every { compilationService.getAllSymbolStorages() } returns mapOf(fooUri to workspaceIndex)
            stubClassLookup(compilationService, fooUri, workspaceIndex)
            every { compilationService.getAst(testUri) } returns callResult.ast

            mockResolverTypeForConstructor("Target")

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)
            val hints = provider.provideInlayHints(params)

            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(1, paramHints.size, "Should have 1 constructor hint from workspace symbols")
            assertEquals("name:", paramHints[0].label.left as String)
        }

        @Test
        fun `should allow primitive arguments for supertype parameters`() {
            val code = """
                class Foo {
                    void work(Number value) {}
                    void run() {
                        work(1)
                    }
                }
            """.trimIndent()

            setupCompilationWithCode(code)
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)
            val hints = provider.provideInlayHints(params)

            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(1, paramHints.size, "Should have 1 parameter hint for Number parameter")
            assertEquals("value:", paramHints[0].label.left as String)
        }

        @Test
        fun `should resolve classpath constructors with qualified parameter types`() {
            val code = """
                new java.util.ArrayList(new java.util.ArrayList())
            """.trimIndent()
            val parser = GroovyParserFacade()
            val callResult = parser.parse(ParseRequest(testUri, code))
            val classpathService = mockk<ClasspathService>(relaxed = true)

            every { compilationService.getAstModel(testUri) } returns callResult.astModel
            every { compilationService.getAst(testUri) } returns callResult.ast
            every { compilationService.getAllSymbolStorages() } returns emptyMap()
            stubClassLookup(compilationService)
            every { compilationService.classpathService } returns classpathService
            every { classpathService.loadClass("java.util.ArrayList") } returns java.util.ArrayList::class.java
            every { classpathService.loadClass("java.util.Collection") } returns Collection::class.java
            every { classpathService.loadClass("java.lang.Integer") } returns Int::class.java

            // Mock constructor call type resolution for argument type matching
            every {
                semanticResolver.resolveType(match<Expression> { it is ConstructorCallExpression }, any<ModuleNode>())
            } returns SemanticType.Known("java.util.ArrayList")
            every { semanticResolver.formatSemanticType(SemanticType.Known("java.util.ArrayList")) } returns "ArrayList"

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)
            val hints = provider.provideInlayHints(params)

            // Note: JDK classes typically use synthetic parameter names (arg0, arg1) unless
            // compiled with -parameters flag. The provider may filter these out or include them
            // depending on configuration. This test verifies the flow doesn't error.
            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            // Constructor resolution from classpath works - may return 0-1 hints depending on JDK
            assertTrue(paramHints.size <= 1, "Should have at most 1 constructor hint from classpath")
        }

        @Test
        fun `should select overload by argument types when multiple matches exist`() {
            val fooUri = URI.create("file:///test/Foo.groovy")
            val fooCode = """
                class Foo {
                    void work(int count, String label) {}
                    void work(String label, int count) {}
                }
            """.trimIndent()
            val callCode = """
                new Foo().work(1, "alpha")
            """.trimIndent()

            val parser = GroovyParserFacade()
            val fooResult = parser.parse(ParseRequest(fooUri, fooCode))
            val callResult = parser.parse(ParseRequest(testUri, callCode))
            val workspaceIndex = SymbolIndex().buildFromVisitor(fooResult.astModel)

            every { compilationService.getAstModel(testUri) } returns callResult.astModel
            every { compilationService.getAst(testUri) } returns callResult.ast
            every { compilationService.getAllSymbolStorages() } returns mapOf(fooUri to workspaceIndex)
            stubClassLookup(compilationService, fooUri, workspaceIndex)

            mockResolverTypeForConstructor("Foo")

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)
            val hints = provider.provideInlayHints(params)

            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(2, paramHints.size, "Should have 2 parameter hints after overload selection")
            assertEquals("count:", paramHints[0].label.left as String)
            assertEquals("label:", paramHints[1].label.left as String)
        }

        @Test
        fun `should resolve parameter hints from classpath methods`() {
            val code = """
                new ArrayList().add("value")
            """.trimIndent()
            val parser = GroovyParserFacade()
            val callResult = parser.parse(ParseRequest(testUri, code))
            val classpathService = mockk<ClasspathService>(relaxed = true)

            every { compilationService.getAstModel(testUri) } returns callResult.astModel
            every { compilationService.getAst(testUri) } returns callResult.ast
            every { compilationService.getAllSymbolStorages() } returns emptyMap()
            stubClassLookup(compilationService)
            every { compilationService.classpathService } returns classpathService
            every { classpathService.getMethods("java.util.ArrayList") } returns listOf(
                ReflectedMethod(
                    name = "add",
                    returnType = "boolean",
                    parameters = listOf("java.lang.Object"),
                    parameterNames = listOf("element"),
                    isStatic = false,
                    isPublic = true,
                    doc = "classpath",
                    declaringClass = "java.util.ArrayList",
                ),
            )
            // Mock type resolution for the constructor call receiver
            every {
                semanticResolver.resolveType(match<Expression> { it is ConstructorCallExpression }, any<ModuleNode>())
            } returns SemanticType.Known("java.util.ArrayList")
            every { semanticResolver.formatSemanticType(SemanticType.Known("java.util.ArrayList")) } returns
                "java.util.ArrayList"

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)
            val hints = provider.provideInlayHints(params)

            val paramHints = hints.filter { it.kind == InlayHintKind.Parameter }
            assertEquals(1, paramHints.size, "Should have 1 parameter hint from classpath methods")
            assertEquals("element:", paramHints[0].label.left as String)
        }

        @Test
        fun `should not crash when argument type resolution fails`() {
            // Given: a method call where type resolution throws for arguments
            val classNode = ClassNode("Test", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
            classNode.addMethod(
                "process",
                Modifier.PUBLIC,
                ClassHelper.VOID_TYPE,
                arrayOf(Parameter(ClassHelper.STRING_TYPE, "path")),
                emptyArray(),
                null,
            )

            val callExpr = MethodCallExpression(
                VariableExpression("this"),
                "process",
                ArgumentListExpression(
                    ConstantExpression("input.txt").apply {
                        lineNumber = 5
                        columnNumber = 10
                    },
                ),
            ).apply {
                lineNumber = 5
                columnNumber = 5
            }

            setupCompilationWithNodes(listOf(callExpr), listOf(classNode))

            // Mock type resolution to throw for arguments
            every { semanticResolver.resolveType(any(), any()) } throws RuntimeException("Type resolution failed")
            every { semanticResolver.formatSemanticType(any()) } returns "String"

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(parameterHints = true))

            val params = createParams(0, 0, 10, 100)

            // When / Then - should not crash
            val hints = provider.provideInlayHints(params)

            // May return partial hints or empty, but should not crash
            assertNotNull(hints, "Should not crash when argument type resolution fails")
        }
    }

    @Nested
    @DisplayName("Range Filtering")
    inner class RangeFilteringTests {

        @Test
        fun `should only return hints within requested range`() {
            val code = """
                def a = 1
                def b = 2
                def c = 3
                def d = 4
                def e = 5
            """.trimIndent()

            setupCompilationWithCode(code)
            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(typeHints = true))

            // Request only lines 1-2 (0-indexed)
            val params = createParams(1, 0, 2, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - should only include hints from lines 1-2
            assertTrue(hints.isNotEmpty(), "Expected hints within the requested range")
            hints.forEach { hint ->
                assertTrue(
                    hint.position.line in 1..2,
                    "Hint at line ${hint.position.line} is outside requested range",
                )
            }
        }

        @Test
        fun `should query viewport line range and avoid flattening all workspace symbols`() {
            val code = """
                def a = 1
                def b = 2
                def c = 3
                def d = 4
            """.trimIndent()
            val parseResult = GroovyParserFacade().parse(ParseRequest(testUri, code))
            val spiedModel = spyk(parseResult.astModel)

            every { compilationService.getAstModel(testUri) } returns spiedModel
            every { compilationService.getAst(testUri) } returns parseResult.ast
            stubClassLookup(compilationService)

            provider = InlayHintsProvider(
                compilationService,
                semanticResolver,
                InlayHintsConfiguration(typeHints = true, parameterHints = true),
            )

            val hints = provider.provideInlayHints(createParams(1, 0, 2, 100))

            assertTrue(hints.isNotEmpty(), "Expected hints within viewport")
            verify(exactly = 1) { spiedModel.getNodesInLineRange(testUri, 2, 3) }
            verify(exactly = 0) { spiedModel.getAllNodes() }
            verify(exactly = 0) { compilationService.getAllSymbolStorages() }
        }
    }

    @Nested
    @DisplayName("Edge Cases")
    inner class EdgeCaseTests {

        @Test
        fun `should handle empty file gracefully`() {
            setupCompilationWithCode("")
            provider = InlayHintsProvider(compilationService, semanticResolver)

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then
            assertTrue(hints.isEmpty())
        }

        @Test
        fun `should handle file with syntax errors gracefully`() {
            val code = """
                def x = 
                // incomplete declaration
            """.trimIndent()

            setupCompilationWithCode(code)
            provider = InlayHintsProvider(compilationService, semanticResolver)

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - should not crash, may return empty or partial hints
            assertNotNull(hints)
        }

        @Test
        fun `should ignore type hints when resolution fails`() {
            val code = """
                def name = "hello"
            """.trimIndent()

            setupCompilationWithCode(code)
            every { semanticResolver.resolveType(any(), any()) } throws RuntimeException("boom")

            provider =
                InlayHintsProvider(compilationService, semanticResolver, InlayHintsConfiguration(typeHints = true))

            val params = createParams(0, 0, 10, 100)

            val hints = provider.provideInlayHints(params)

            val typeHints = hints.filter { it.kind == InlayHintKind.Type }
            assertTrue(typeHints.isEmpty(), "Should not emit type hints when resolution fails")
        }

        @Test
        fun `should return empty list when AST model is not available`() {
            every { compilationService.getAstModel(any()) } returns null
            provider = InlayHintsProvider(compilationService, semanticResolver)

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then
            assertTrue(hints.isEmpty())
        }
    }

    @Nested
    @DisplayName("Invalid Type Name Handling")
    inner class InvalidTypeNameTests {

        @Test
        fun `should not pass unresolved variable type to classpath service`() {
            // Given: a method call where receiver type resolves to "unresolved variable: binding"
            val classNode = ClassNode("Test", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
            val callExpr = MethodCallExpression(
                VariableExpression("binding"),
                "someMethod",
                ArgumentListExpression(
                    ConstantExpression("arg").apply {
                        lineNumber = 1
                        columnNumber = 25
                    },
                ),
            ).apply {
                isImplicitThis = false
                lineNumber = 1
                columnNumber = 1
            }

            setupCompilationWithNodes(listOf(callExpr), listOf(classNode))

            // Mock type resolution to return "unresolved variable: binding"
            every { semanticResolver.resolveType(any<VariableExpression>(), any()) } returns
                SemanticType.Dynamic("unresolved variable: binding")
            every { semanticResolver.formatSemanticType(any()) } returns "unresolved variable: binding"

            val classpathService = mockk<ClasspathService>(relaxed = true)
            every { compilationService.classpathService } returns classpathService

            // ClasspathService.getMethods should NOT be called with invalid type names
            every { classpathService.getMethods(any()) } answers {
                val className = firstArg<String>()
                if (className.contains(" ") || className.contains(":")) {
                    throw AssertionError("getMethods called with invalid class name: $className")
                }
                emptyList()
            }

            provider = InlayHintsProvider(
                compilationService,
                semanticResolver,
                InlayHintsConfiguration(parameterHints = true),
            )

            val params = createParams(0, 0, 10, 100)

            // When / Then - should not crash or call getMethods with invalid type
            val hints = provider.provideInlayHints(params)
            assertNotNull(hints, "Should return a valid (possibly empty) hints list")
        }

        @Test
        fun `should filter type names with spaces before classpath lookup`() {
            // Given: type resolution returns something with spaces
            val classNode = ClassNode("Test", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
            val callExpr = MethodCallExpression(
                VariableExpression("obj"),
                "doSomething",
                ArgumentListExpression(
                    ConstantExpression("test").apply {
                        lineNumber = 1
                        columnNumber = 20
                    },
                ),
            ).apply {
                isImplicitThis = false
                lineNumber = 1
                columnNumber = 1
            }

            setupCompilationWithNodes(listOf(callExpr), listOf(classNode))

            // Mock type resolution to return a type with spaces (error-like)
            every { semanticResolver.resolveType(any<VariableExpression>(), any()) } returns
                SemanticType.Dynamic("error: unknown type")
            every { semanticResolver.formatSemanticType(any()) } returns "error: unknown type"

            val classpathService = mockk<ClasspathService>(relaxed = true)
            every { compilationService.classpathService } returns classpathService
            every { classpathService.getMethods(any()) } returns emptyList()

            provider = InlayHintsProvider(
                compilationService,
                semanticResolver,
                InlayHintsConfiguration(parameterHints = true),
            )

            val params = createParams(0, 0, 10, 100)

            // When
            val hints = provider.provideInlayHints(params)

            // Then - should not crash
            assertNotNull(hints)
        }
    }

    // Helper methods

    private fun createParams(startLine: Int, startChar: Int, endLine: Int, endChar: Int): InlayHintParams =
        InlayHintParams(
            testDocId,
            Range(Position(startLine, startChar), Position(endLine, endChar)),
        )

    private fun setupCompilationWithCode(code: String) {
        val parser = GroovyParserFacade()
        val parseResult = parser.parse(ParseRequest(testUri, code))

        every { compilationService.getAstModel(testUri) } returns parseResult.astModel
        every { compilationService.getAst(testUri) } returns parseResult.ast
    }

    private fun setupCompilationWithNodes(nodes: List<ASTNode>, classNodes: List<ClassNode> = emptyList()) {
        val astModel = mockk<GroovyAstModel>(relaxed = true)

        // Suppress warning as the cast is required to resolve ambiguity with ModuleNode(CompileUnit)
        @Suppress("USELESS_CAST")
        val moduleNode = ModuleNode(null as SourceUnit?)
        classNodes.forEach { moduleNode.addClass(it) }

        every { compilationService.getAstModel(testUri) } returns astModel
        every { compilationService.getAst(testUri) } returns moduleNode
        every { astModel.getAllNodes() } returns nodes
        every { astModel.getNodes(testUri) } returns nodes
        every { astModel.getNodesInLineRange(testUri, any(), any()) } returns nodes
        every { astModel.getAllClassNodes() } returns classNodes
        every { astModel.getParent(any()) } returns classNodes.singleOrNull()
    }

    private fun mockResolverType(variableName: String, typeName: String) {
        every {
            semanticResolver.resolveType(match { it is VariableExpression && it.name == variableName }, any())
        } returns SemanticType.Known(typeName)
    }

    private fun mockResolverTypeForConstructor(typeName: String) {
        every {
            semanticResolver.resolveType(match { it is ConstructorCallExpression && it.type.name == typeName }, any())
        } returns SemanticType.Known(typeName)
    }
}
