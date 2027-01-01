// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverGroovyCoreHelpersTest {

    private fun parse(source: String, name: String = "Sample.groovy"): ModuleNode {
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = URI.create("file:///$name"),
                content = source,
                compilePhase = Phases.CANONICALIZATION,
            ),
        )
        return assertNotNull(result.ast, "Failed to parse:\n$source")
    }

    // -------------------------------------------------------------------------
    // Deliverable 1: Call-Site Generic Substitution
    // -------------------------------------------------------------------------

    @Test
    fun `substitutes receiver generic type arguments into inherited and declared method signatures`() {
        val module = parse(
            """
            class Box<T> {
                T get(int index) { null }
                void put(T item) {}
            }
            class StringBox extends Box<String> {}
            class Use {
                void run(Box<Integer> ints, StringBox strings) {
                    ints.get(0)
                    strings.put('hi')
                }
            }
            """.trimIndent(),
        )
        val box = module.classes.single { it.name == "Box" }
        val stringBox = module.classes.single { it.name == "StringBox" }
        val use = module.classes.single { it.name == "Use" }
        val runMethod = use.methods.single { it.name == "run" }
        val intsParam = runMethod.parameters[0].type

        val getMethod = box.methods.single { it.name == "get" }
        val putMethod = box.methods.single { it.name == "put" }

        assertEquals("Integer get(int index)", formatSubstitutedMethodSignature(getMethod, intsParam))
        assertEquals("void put(String item)", formatSubstitutedMethodSignature(putMethod, stringBox))
    }

    @Test
    fun `infers method type parameter from unambiguous call-site arguments and caps long substitutions at 28 chars`() {
        val module = parse(
            """
            class Util {
                static <T> T identity(T value) { value }
            }
            class ExtremelyLongDomainModelIdentifierName {}
            class Use {
                void run(ExtremelyLongDomainModelIdentifierName huge) {
                    Util.identity('hello')
                    Util.identity(huge)
                }
            }
            """.trimIndent(),
        )
        val util = module.classes.single { it.name == "Util" }
        val identity = util.methods.single { it.name == "identity" }
        val calls = mutableListOf<MethodCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitMethodCallExpression(call: MethodCallExpression) {
                    if (call.methodAsString == "identity") calls += call
                    super.visitMethodCallExpression(call)
                }
            },
        )
        val shortArgs = extractCallArguments(calls[0])
        val longArgs = extractCallArguments(calls[1])

        val shortSig = formatSubstitutedMethodSignature(identity, util, shortArgs)
        val longSig = formatSubstitutedMethodSignature(identity, util, longArgs)

        assertEquals("static String identity(String value)", shortSig)
        assertEquals("static <T> T identity(T value)", longSig)
    }

    // -------------------------------------------------------------------------
    // Deliverable 2: static final Constant Evaluation
    // -------------------------------------------------------------------------

    @Test
    fun `evaluates static final integer, bitwise, shift, unary, negative, and string constants safely`() {
        val module = parse(
            """
            class Constants {
                static final int SMALL = 5
                static final int MASK = 0xff
                static final int SHIFTED = 1 << 8
                static final int COMBINED = (0xf0 | 0x0f) & 0xff
                static final int NEG = -1
                static final int INV = ~0xff
                static final int DIV_ZERO = 1 / 0
                static final String LABEL = 'hello' + ' ' + 'world'
                static final String TOO_LONG = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' +
                    'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb' + 'c'
                static int MUTABLE = 42
            }
            """.trimIndent(),
        )
        val cls = module.classes.single { it.name == "Constants" }
        fun evalField(name: String): String? =
            StaticConstantEvaluator.evaluateField(cls.getDeclaredField(name))?.displayText

        assertEquals("5", evalField("SMALL"))
        assertEquals("255 (0xff)", evalField("MASK"))
        assertEquals("256 (0x100)", evalField("SHIFTED"))
        assertEquals("255 (0xff)", evalField("COMBINED"))
        assertEquals("-1", evalField("NEG"))
        assertEquals("-256", evalField("INV"))
        assertNull(evalField("DIV_ZERO"))
        assertEquals("'hello world'", evalField("LABEL"))
        assertNull(evalField("TOO_LONG"))
        assertNull(evalField("MUTABLE"))
    }

    @Test
    fun `constant evaluator respects max depth bound without overflowing`() {
        val deepExpr = (1..25).fold(
            org.codehaus.groovy.ast.expr.ConstantExpression(1) as org.codehaus.groovy.ast.expr.Expression,
        ) { acc, _ ->
            org.codehaus.groovy.ast.expr.BinaryExpression(
                acc,
                org.codehaus.groovy.syntax.Token.newSymbol("+", -1, -1),
                org.codehaus.groovy.ast.expr.ConstantExpression(1),
            )
        }
        val field = FieldNode(
            "DEEP",
            java.lang.reflect.Modifier.PUBLIC or java.lang.reflect.Modifier.STATIC or java.lang.reflect.Modifier.FINAL,
            ClassHelper.int_TYPE,
            ClassNode("Demo", 0, ClassHelper.OBJECT_TYPE),
            deepExpr,
        )

        assertNull(StaticConstantEvaluator.evaluateField(field))
    }

    // -------------------------------------------------------------------------
    // Deliverable 3: Traits, Transitive Notable Interfaces & Composite Traits
    // -------------------------------------------------------------------------

    @Test
    fun `detects Groovy traits and transitive notable interfaces without enum Comparable noise`() {
        val module = parse(
            """
            trait Auditable { String audit() { 'ok' } }
            trait Timestamped {}
            interface Resource extends java.io.Closeable {}
            class Base implements Resource, Auditable {}
            class Service extends Base implements Timestamped {}
            enum Status { OPEN, CLOSED }
            """.trimIndent(),
        )
        val auditable = module.classes.single { it.name == "Auditable" }
        val service = module.classes.single { it.name == "Service" }
        val status = module.classes.single { it.name == "Status" }

        assertTrue(auditable.isGroovyTrait())
        assertFalse(service.isGroovyTrait())

        val serviceHierarchy = analyzeTypeHierarchy(service)
        assertTrue("Timestamped" in serviceHierarchy.traits, serviceHierarchy.toString())
        assertTrue("Auditable" in serviceHierarchy.traits, serviceHierarchy.toString())
        assertTrue("Closeable" in serviceHierarchy.notableInterfaces, serviceHierarchy.toString())

        val statusHierarchy = analyzeTypeHierarchy(status)
        assertTrue(statusHierarchy.traits.isEmpty(), statusHierarchy.toString())
        assertFalse("Comparable" in statusHierarchy.notableInterfaces, statusHierarchy.toString())
    }

    @Test
    fun `detects composite trait coercion and withTraits expressions`() {
        val module = parse(
            """
            trait TraitA {}
            trait TraitB {}
            class Base {}
            class Use {
                void run(Base base) {
                    def single = base as TraitA
                    def multi = base.withTraits(TraitA, TraitB)
                }
            }
            """.trimIndent(),
        )
        val runCode = module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code
        val casts = mutableListOf<CastExpression>()
        val calls = mutableListOf<MethodCallExpression>()
        runCode.visit(
            object : CodeVisitorSupport() {
                override fun visitCastExpression(expression: CastExpression) {
                    casts += expression
                    super.visitCastExpression(expression)
                }

                override fun visitMethodCallExpression(call: MethodCallExpression) {
                    if (call.methodAsString == "withTraits") calls += call
                    super.visitMethodCallExpression(call)
                }
            },
        )

        val singleInfo = assertNotNull(detectCompositeTraitExpression(casts.single()) { it.type.displayName() })
        assertEquals("Base as TraitA", singleInfo.compositeSignature)

        val multiInfo = assertNotNull(detectCompositeTraitExpression(calls.single()) { it.type.displayName() })
        assertEquals("Base as TraitA, TraitB", multiInfo.compositeSignature)
    }

    // -------------------------------------------------------------------------
    // Deliverable 4: Multi-Variable Destructuring
    // -------------------------------------------------------------------------

    @Test
    fun `infers destructured variable types from Tuple2, List, Array, and Map Entry`() {
        val module = parse(
            """
            import groovy.lang.Tuple2
            class Use {
                void run(
                    Tuple2<String, Integer> pair,
                    List<Double> scores,
                    String[] parts,
                    Map.Entry<String, Long> entry
                ) {
                    def (p0, p1) = pair
                    def (s0, s1) = scores
                    def (a0, a1) = parts
                    def (k, v) = entry
                }
            }
            """.trimIndent(),
        )
        val semantics = GroovySemantics(ClasspathTypeLookup.jre())
        val declarations = mutableListOf<DeclarationExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitDeclarationExpression(expression: DeclarationExpression) {
                    if (expression.isMultipleAssignmentDeclaration) declarations += expression
                    super.visitDeclarationExpression(expression)
                }
            },
        )
        fun typesOf(decl: DeclarationExpression): Map<String, String> =
            semantics.resolveDestructuredDeclaration(decl, module).associate { (v, t) ->
                v.name to SemanticTypeFormatter.formatForHover(t)
            }

        assertEquals(mapOf("p0" to "String", "p1" to "Integer"), typesOf(declarations[0]))
        assertEquals(mapOf("s0" to "Double", "s1" to "Double"), typesOf(declarations[1]))
        assertEquals(mapOf("a0" to "String", "a1" to "String"), typesOf(declarations[2]))
        assertEquals(mapOf("k" to "String", "v" to "Long"), typesOf(declarations[3]))
    }

    // -------------------------------------------------------------------------
    // Deliverable 5: Constructor Header & Map Constructor Analysis
    // -------------------------------------------------------------------------

    @Test
    fun `computes constructor context headers and resolves Groovy map constructor properties`() {
        val module = parse(
            """
            class Parent {}
            class Box<T> extends Parent {
                Box(T value) {}
            }
            class Person {
                String name
                int age
            }
            class Use {
                void run() {
                    def b = new Box<String>('ok')
                    def p = new Person(name: 'Ada', age: 30)
                }
            }
            """.trimIndent(),
        )
        val box = module.classes.single { it.name == "Box" }
        val person = module.classes.single { it.name == "Person" }
        val calls = mutableListOf<ConstructorCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
                    calls += call
                    super.visitConstructorCallExpression(call)
                }
            },
        )

        val boxHeader = constructorContextHeader(
            constructed = box,
            enclosing = null,
            isSuperCall = false,
            isThisCall = false,
            isAnonymous = false,
        )
        assertEquals("class Box<T> extends Parent", boxHeader)

        val personHeader = constructorContextHeader(
            constructed = person,
            enclosing = null,
            isSuperCall = false,
            isThisCall = false,
            isAnonymous = false,
        )
        assertNull(personHeader)

        val props = resolveMapConstructorProperties(person, calls[1])
        assertEquals(listOf("name: String", "age: int"), props)

        val ctor = box.declaredConstructors.single()
        assertEquals(
            "Box(String value)",
            formatConstructorSignature(ctor, calls[0].type, extractConstructorCallArguments(calls[0])),
        )
    }

    // -------------------------------------------------------------------------
    // Deliverable 6: Tight Type-Token Hover Across All Type Positions
    // -------------------------------------------------------------------------

    @Test
    fun `resolves tight single-identifier type token spans across nested generics, cached JDK types, and casts`() {
        val source = """
            class Order {}
            class Service<T extends Closeable> extends Object implements Serializable {
                Map<String, List<Order>> index
                String[] lines(List<Order> items) throws IOException {
                    Order[] copy = new Order[3]
                    if (items instanceof List) {
                        def casted = (Order) copy[0]
                    }
                    try {
                        return null
                    } catch (Exception e) {
                        return null
                    }
                }
            }
        """.trimIndent()
        val module = parse(source, "TypeTokens.groovy")

        fun tokenAt(marker: String, token: String): Pair<String, String> {
            val lineIdx = source.lines().indexOfFirst { marker in it }
            val line = source.lines()[lineIdx]
            val markerStart = line.indexOf(marker)
            val col = line.indexOf(token, startIndex = markerStart)
            val lineStart = source.lines().take(lineIdx).sumOf { it.length + 1 }
            val offset = lineStart + col + 1
            val hit = assertNotNull(
                findTypeTokenAt(module, source, offset, lineIdx + 1),
                "Expected type token '$token' in '$marker'",
            )
            return hit.type.displayName() to source.substring(hit.startOffset, hit.endOffset)
        }

        assertEquals("Closeable" to "Closeable", tokenAt("extends Closeable", "Closeable"))
        assertEquals("Serializable" to "Serializable", tokenAt("implements Serializable", "Serializable"))
        assertEquals("Map" to "Map", tokenAt("Map<String, List<Order>>", "Map"))
        assertEquals("String" to "String", tokenAt("Map<String, List<Order>>", "String"))
        assertEquals("List" to "List", tokenAt("Map<String, List<Order>>", "List"))
        assertEquals("Order" to "Order", tokenAt("Map<String, List<Order>>", "Order"))
        assertEquals("String" to "String", tokenAt("String[] lines", "String"))
        assertEquals("IOException" to "IOException", tokenAt("throws IOException", "IOException"))
        assertEquals("Order" to "Order", tokenAt("new Order[3]", "Order"))
        assertEquals("List" to "List", tokenAt("instanceof List", "List"))
        assertEquals("Order" to "Order", tokenAt("(Order) copy", "Order"))
        assertEquals("Exception" to "Exception", tokenAt("catch (Exception e)", "Exception"))
    }
}
