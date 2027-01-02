// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HoverGroovyCoreGroovy4ParityTest {

    private fun parse(source: String, name: String = "Groovy4Parity.groovy"): ModuleNode {
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = URI.create("file:///$name"),
                content = source,
                compilePhase = Phases.CANONICALIZATION,
            ),
        )
        return assertNotNull(result.ast, "Failed to parse:\n$source")
    }

    @Test
    fun `finds destructuring and composite trait declarations inside instance initializer blocks`() {
        val module = parse(
            """
            trait Tagged {}
            class Item {}
            class Holder {
                {
                    def (a, b) = [1, 'x']
                    def tagged = new Item() as Tagged
                    println a
                    println tagged
                }
            }
            """.trimIndent(),
        )
        val semantics = GroovySemantics(ClasspathTypeLookup.jre())
        val holder = module.classes.single { it.name == "Holder" }
        val usages = mutableListOf<VariableExpression>()
        holder.objectInitializerStatements.forEach { stmt ->
            stmt.visit(
                object : CodeVisitorSupport() {
                    override fun visitMethodCallExpression(call: MethodCallExpression) {
                        extractCallArguments(call).filterIsInstance<VariableExpression>().forEach(usages::add)
                        super.visitMethodCallExpression(call)
                    }
                },
            )
        }

        val aRef = usages.single { it.name == "a" }
        val decl = assertNotNull(findDestructuringDeclaration(aRef, module))
        val info = assertNotNull(semantics.resolveDestructuredVariable(aRef, decl, module))
        assertEquals(0, info.index)
        assertEquals("int", SemanticTypeFormatter.formatForDeclaration(info.elementType))

        val taggedRef = usages.single { it.name == "tagged" }
        val composite = assertNotNull(
            detectCompositeTraitBinding(taggedRef, module) { expr -> expr.type.displayName() },
        )
        assertEquals("Item as Tagged", composite.compositeSignature)
    }

    @Test
    fun `preserves nested invariant wildcards while unwrapping direct covariant Iterable bounds`() {
        val module = parse(
            """
            class DirectRows<T> extends ArrayList<T> {}
            class NestedRows<T> extends ArrayList<List<T>> {}
            class Use {
                void run(
                    DirectRows<? extends Number> direct,
                    NestedRows<? extends Number> nested,
                    NestedRows<Number> concrete
                ) {
                    def (d0, d1) = direct
                    def (n0, n1) = nested
                    def (c0, c1) = concrete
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
        fun typesOf(index: Int): List<String> =
            semantics.resolveDestructuredDeclaration(declarations[index], module).map { (_, type) ->
                SemanticTypeFormatter.formatForDeclaration(type)
            }

        assertEquals(listOf("Number", "Number"), typesOf(0))
        assertEquals(listOf("List", "List"), typesOf(1))
        assertEquals(listOf("List<Number>", "List<Number>"), typesOf(2))
    }

    @Test
    fun `normalizes class literals when matching overloaded map-constructor setters`() {
        val module = parse(
            """
            class Bean {
                private Object title
                void setTitle(String s) {}
                void setTitle(Class c) {}
            }
            class Use {
                void run() {
                    new Bean(title: String)
                    new Bean(title: 'text')
                }
            }
            """.trimIndent(),
        )
        val bean = module.classes.single { it.name == "Bean" }
        val calls = mutableListOf<ConstructorCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
                    calls += call
                    super.visitConstructorCallExpression(call)
                }
            },
        )
        assertEquals(listOf("title: Class"), resolveMapConstructorProperties(bean, calls[0]))
        assertEquals(listOf("title: String"), resolveMapConstructorProperties(bean, calls[1]))
    }

    @Test
    fun `ranks assignable map-constructor setters by specificity and falls back on ambiguous ties`() {
        val module = parse(
            """
            class RankedBean {
                private String title
                void setTitle(Number n) {}
                void setTitle(Object o) {}
            }
            class TiedBean {
                private Object title
                void setTitle(Serializable s) {}
                void setTitle(Comparable c) {}
            }
            class Use {
                void run(Object obj, def dyn) {
                    new RankedBean(title: 42)
                    new RankedBean(title: new Object())
                    new RankedBean(title: obj)
                    new RankedBean(title: dyn)
                    new TiedBean(title: 'hi')
                }
            }
            """.trimIndent(),
        )
        val ranked = module.classes.single { it.name == "RankedBean" }
        val tied = module.classes.single { it.name == "TiedBean" }
        val calls = mutableListOf<ConstructorCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
                    if (call.type.name == "RankedBean" || call.type.name == "TiedBean") {
                        calls += call
                    }
                    super.visitConstructorCallExpression(call)
                }
            },
        )
        assertEquals(listOf("title: Number"), resolveMapConstructorProperties(ranked, calls[0]))
        assertEquals(listOf("title: Object"), resolveMapConstructorProperties(ranked, calls[1]))
        assertEquals(listOf("title: Object"), resolveMapConstructorProperties(ranked, calls[2]))
        assertEquals(listOf("title: String"), resolveMapConstructorProperties(ranked, calls[3]))
        assertEquals(listOf("title: Object"), resolveMapConstructorProperties(tied, calls[4]))
    }

    @Test
    fun `retains concrete varargs evidence before spread while keeping default-param spread safeguard`() {
        val module = parse(
            """
            class Util {
                static <T> T pick(T seed, T... rest) { seed }
                static <T> T choose(T value = 42, String label) { value }
            }
            class Use {
                void run(List values) {
                    Util.pick('a', 42, *[])
                    Util.choose('label', *values)
                }
            }
            """.trimIndent(),
        )
        val util = module.classes.single { it.name == "Util" }
        val calls = mutableListOf<MethodCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitMethodCallExpression(call: MethodCallExpression) {
                    calls += call
                    super.visitMethodCallExpression(call)
                }
            },
        )
        val pickCall = calls.single { it.methodAsString == "pick" }
        assertEquals(
            "static <T> T pick(T seed, T... rest)",
            formatSubstitutedMethodSignature(
                method = util.methods.single { it.name == "pick" },
                receiver = util,
                arguments = extractCallArguments(pickCall),
            ),
        )
        val chooseCall = calls.single { it.methodAsString == "choose" }
        assertEquals(
            "static <T> T choose(T value = 42, String label)",
            formatSubstitutedMethodSignature(
                method = util.methods.single { it.name == "choose" },
                receiver = util,
                arguments = extractCallArguments(chooseCall),
            ),
        )
    }

    @Test
    fun `recognizes custom withTraits overload with omitted defaulted leading parameter`() {
        val module = parse(
            """
            trait TraitA {}
            class CustomHost {
                String withTraits(String label = '', Class... types) { label }
            }
            class PlainHost {
                String withTraits(String label = '', Integer count = 0) { label }
            }
            class Use {
                void run() {
                    new CustomHost().withTraits(TraitA)
                    new PlainHost().withTraits(TraitA)
                }
            }
            """.trimIndent(),
        )
        val calls = mutableListOf<MethodCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitMethodCallExpression(call: MethodCallExpression) {
                    calls += call
                    super.visitMethodCallExpression(call)
                }
            },
        )
        val customInfo = detectCompositeTraitExpression(calls[0]) { it.type.displayName() }
        assertNull(customInfo)

        val plainInfo = assertNotNull(detectCompositeTraitExpression(calls[1]) { it.type.displayName() })
        assertEquals("PlainHost as TraitA", plainInfo.compositeSignature)
    }

    @Test
    fun `propagates primitive target through casts only when cast type matches after boxing`() {
        val module = parse(
            """
            class CastTargets {
                static final int MISMATCH_LONG = (long) ((5 / 2) * 2)
                static final long MISMATCH_INT = (int) ((5 / 2) * 2)
                static final byte MISMATCH_BYTE = (int) ((5 / 2) * 2)
                static final int NESTED_DOUBLE = (int) ((double) ((5 / 2) * 2))
                static final int MATCH_BOXED_INT = (Integer) ((5 / 2) * 2)
                static final long MATCH_BOXED_LONG = (Long) ((5 / 2) * 2)
                static final Integer BOXED_OUTER = (int) ((5 / 2) * 2)
            }
            """.trimIndent(),
        )
        val cls = module.classes.single { it.name == "CastTargets" }
        fun evalDisplay(name: String): String? =
            StaticConstantEvaluator.evaluateField(cls.getDeclaredField(name))?.displayText

        assertEquals("5", evalDisplay("MISMATCH_LONG"))
        assertEquals("5", evalDisplay("MISMATCH_INT"))
        assertEquals("5", evalDisplay("MISMATCH_BYTE"))
        assertEquals("5", evalDisplay("NESTED_DOUBLE"))
        assertEquals("4", evalDisplay("MATCH_BOXED_INT"))
        assertEquals("4", evalDisplay("MATCH_BOXED_LONG"))
        assertEquals("5", evalDisplay("BOXED_OUTER"))
    }

    @Test
    fun `truncates decimal and floating-point division toward zero for primitive integral targets`() {
        val module = parse(
            """
            class DecimalTargets {
                static final int DEC_INT = (5.0G / 2) * 2
                static final int DEC_SEVEN_HALF = (7.5 / 2) * 2
                static final int DEC_POINT_FIVE = (7.9 / 0.5) * 10
                static final long DEC_LONG = (5.0 / 2) * 2
                static final int DOUBLE_CAST = (int) ((5.0d / 2) * 2)
                static final Integer BOXED_DEC = (5.0 / 2) * 2
                static final int DEC_OVERFLOW = 1e500G / 1e-500G
                static final int DOUBLE_OVERFLOW = (int) (1e30d / 1.0d)
                static final int DOUBLE_INF = (int) (1e308d / 1e-308d)
            }
            """.trimIndent(),
        )
        val cls = module.classes.single { it.name == "DecimalTargets" }
        fun evalDisplay(name: String): String? =
            StaticConstantEvaluator.evaluateField(cls.getDeclaredField(name))?.displayText

        assertEquals("4", evalDisplay("DEC_INT"))
        assertEquals("6", evalDisplay("DEC_SEVEN_HALF"))
        assertEquals("150 (0x96)", evalDisplay("DEC_POINT_FIVE"))
        assertEquals("4", evalDisplay("DEC_LONG"))
        assertEquals("4", evalDisplay("DOUBLE_CAST"))
        assertEquals("5", evalDisplay("BOXED_DEC"))
        assertNull(evalDisplay("DEC_OVERFLOW"))
        assertNull(evalDisplay("DOUBLE_OVERFLOW"))
        assertNull(evalDisplay("DOUBLE_INF"))
    }
}
