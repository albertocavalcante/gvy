// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverGroovyCoreRegressionsTest {

    private fun parse(source: String, name: String = "Regressions.groovy"): ModuleNode {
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
    fun `normalizes ClassExpression to Class of T and honors explicit call-site method type arguments`() {
        val module = parse(
            """
            class Util {
                static <T> List<T> wrap(T value) { null }
                static <T> T identity(T value) { value }
            }
            class Use {
                void run() {
                    Util.wrap(String)
                    Util.<Object>identity('abc')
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
        val wrapSite = extractCallSite(calls.single { it.methodAsString == "wrap" })
        assertEquals(
            "static List<Class<String>> wrap(Class<String> value)",
            formatSubstitutedMethodSignature(
                method = util.methods.single { it.name == "wrap" },
                receiver = util,
                arguments = wrapSite.arguments,
                explicitTypeArguments = wrapSite.explicitTypeArguments,
            ),
        )
        val idSite = extractCallSite(calls.single { it.methodAsString == "identity" })
        assertEquals(
            "static Object identity(Object value)",
            formatSubstitutedMethodSignature(
                method = util.methods.single { it.name == "identity" },
                receiver = util,
                arguments = idSite.arguments,
                explicitTypeArguments = idSite.explicitTypeArguments,
            ),
        )
    }

    @Test
    fun `bounds BigDecimal scientific expansion and coerces declared field types across peer references`() {
        val module = parse(
            """
            class CoercionConsts {
                static final BigDecimal AVOGADRO = 6.02e200
                static final BigDecimal EXTREME = 1e1000000
                static final BigDecimal EXTREME_SUM = 1e1000000 + 1
                static final long A = 1
                static final long B = A << 33
                static final String MISMATCHED = 42
            }
            """.trimIndent(),
        )
        val cls = module.classes.single { it.name == "CoercionConsts" }
        fun eval(name: String): String? = StaticConstantEvaluator.evaluateField(cls.getDeclaredField(name))?.displayText

        val avogadro = assertNotNull(eval("AVOGADRO"))
        assertTrue(avogadro.length <= 40 && "E+200" in avogadro, avogadro)
        val extreme = assertNotNull(eval("EXTREME"))
        assertTrue(extreme.length <= 40 && "E+1000000" in extreme, extreme)
        assertNull(eval("EXTREME_SUM"))
        assertEquals("8589934592 (0x200000000)", eval("B"))
        assertNull(eval("MISMATCHED"))
    }

    @Test
    fun `resolves Iterable element type via actual hierarchy and avoids shifting wildcard Map arguments`() {
        val module = parse(
            """
            class Foo<X> extends ArrayList<String> {}
            class Use {
                void run(Foo<Integer> things, List<Map<?, Integer>> entries) {
                    def (a, b) = things
                    def (row, other) = entries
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
        val fooTypes = semantics.resolveDestructuredDeclaration(declarations[0], module).map { (_, t) ->
            SemanticTypeFormatter.formatForDeclaration(t)
        }
        assertEquals(listOf("String", "String"), fooTypes)

        val mapTypes = semantics.resolveDestructuredDeclaration(declarations[1], module).map { (_, t) ->
            SemanticTypeFormatter.formatForDeclaration(t)
        }
        assertEquals(listOf("Map", "Map"), mapTypes)
    }

    @Test
    fun `preserves concrete superclass type arguments in constructor context header`() {
        val module = parse(
            """
            class Box<X> {}
            class Child extends Box<Integer> {
                Child() {}
            }
            """.trimIndent(),
        )
        val child = module.classes.single { it.name == "Child" }
        val header = constructorContextHeader(
            constructed = child,
            enclosing = null,
            isSuperCall = false,
            isThisCall = false,
            isAnonymous = false,
        )
        assertEquals("class Child extends Box<Integer>", header)
    }

    @Test
    fun `handles anonymous protected ctors, inner ctor metadata, final field exclusion, and setter priority`() {
        val module = parse(
            """
            package p1
            class ProtectedBase {
                protected ProtectedBase(int x) {}
            }
            class Bean {
                final String readOnly = 'fixed'
                private Object title
                void setTitle(String v) { title = v }
            }
            class Use {
                void run() {
                    def b = new Bean(readOnly: 'changed', title: 'ok')
                }
            }
            """.trimIndent(),
        )
        val protBase = module.classes.single { it.name == "p1.ProtectedBase" }
        val otherPkg = ClassNode("p2.Caller", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        assertEquals(0, visibleConstructors(protBase, otherPkg, isAnonymousSubclass = false).size)
        assertEquals(1, visibleConstructors(protBase, otherPkg, isAnonymousSubclass = true).size)

        val innerOwner = ClassNode("Outer\$Inner", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val ctor = ConstructorNode(
            Modifier.PUBLIC,
            arrayOf(Parameter(ClassHelper.OBJECT_TYPE, "\$p\$"), Parameter(ClassHelper.STRING_TYPE, "v")),
            ClassNode.EMPTY_ARRAY,
            null,
        ).apply {
            genericsTypes = arrayOf(GenericsType(ClassHelper.makeWithoutCaching("T")))
            addAnnotation(AnnotationNode(ClassHelper.make(Deprecated::class.java)))
            lineNumber = 7
        }
        innerOwner.addConstructor(ctor)
        val stripped = visibleConstructors(innerOwner).single()
        assertEquals(1, stripped.genericsTypes.orEmpty().size)
        assertEquals(1, stripped.annotations.size)
        assertEquals(7, stripped.lineNumber)

        val bean = module.classes.single { it.name == "p1.Bean" }
        val calls = mutableListOf<ConstructorCallExpression>()
        module.classes.single { it.name == "p1.Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
                    calls += call
                    super.visitConstructorCallExpression(call)
                }
            },
        )
        assertEquals(listOf("title: String"), resolveMapConstructorProperties(bean, calls.single()))
    }

    @Test
    fun `aligns default params, distinguishes same-named FQNs, and substitutes remaining type-param bounds`() {
        val module = parse(
            """
            class Util {
                static <T> T choose(T value = 42, String label) { value }
                static <T> T pick(T a, T b) { a }
                static <T, U extends T> U dependent(T seed) { null }
            }
            class Use {
                void run(java.util.Timer t1, javax.swing.Timer t2) {
                    Util.choose('label')
                    Util.pick(t1, t2)
                    Util.dependent('seed')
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
        val chooseSig = formatSubstitutedMethodSignature(
            util.methods.single { it.name == "choose" },
            util,
            extractCallArguments(calls[0]),
        )
        assertEquals("static <T> T choose(T value = 42, String label)", chooseSig)

        val pickSig = formatSubstitutedMethodSignature(
            util.methods.single { it.name == "pick" },
            util,
            extractCallArguments(calls[1]),
        )
        assertEquals("static <T> T pick(T a, T b)", pickSig)

        val depSig = formatSubstitutedMethodSignature(
            util.methods.single { it.name == "dependent" },
            util,
            extractCallArguments(calls[2]),
        )
        assertEquals("static <U extends String> U dependent(String seed)", depSig)
    }

    @Test
    fun `respects withTraits arity, visits initializers, consumes Object bounds, and skips slashy strings`() {
        val source = """
            @interface Tag { String value() }
            trait TraitA {}
            class HostZeroArg {
                Object withTraits() { this }
            }
            class InitDemo<T extends Object, U extends Closeable> {
                Map<? extends Object, String> m
                List<@Tag(/)/) String> slashy
                List<@Tag($/)/$) String> dollarSlashy
                {
                    List<String> instanceInit = []
                }
                static {
                    List<Integer> staticInit = []
                }
                void run(HostZeroArg host) {
                    def x = host.withTraits(TraitA)
                }
            }
        """.trimIndent()
        val module = parse(source, "InitAndBounds.groovy")

        val calls = mutableListOf<MethodCallExpression>()
        module.classes.single { it.name == "InitDemo" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitMethodCallExpression(call: MethodCallExpression) {
                    if (call.methodAsString == "withTraits") calls += call
                    super.visitMethodCallExpression(call)
                }
            },
        )
        val traitInfo = assertNotNull(detectCompositeTraitExpression(calls.single()) { it.type.displayName() })
        assertEquals("HostZeroArg as TraitA", traitInfo.compositeSignature)

        fun resolve(marker: String, token: String): Pair<String, String>? {
            val lineIdx = source.lines().indexOfFirst { marker in it }
            val line = source.lines()[lineIdx]
            val col = line.indexOf(token, startIndex = line.indexOf(marker))
            val offset = source.lines().take(lineIdx).sumOf { it.length + 1 } + col + 1
            val hit = findTypeTokenAt(module, source, offset, lineIdx + 1) ?: return null
            return hit.type.displayName() to source.substring(hit.startOffset, hit.endOffset)
        }

        assertEquals("Closeable" to "Closeable", resolve("U extends Closeable", "Closeable"))
        assertEquals("String" to "String", resolve("Map<? extends Object, String>", "String"))
        assertEquals("String" to "String", resolve("List<@Tag(/)/) String>", "String"))
        assertEquals("String" to "String", resolve("List<@Tag($/)/$) String>", "String"))
        assertEquals("String" to "String", resolve("List<String> instanceInit", "String"))
        assertEquals("Integer" to "Integer", resolve("List<Integer> staticInit", "Integer"))
    }

    @Test
    fun `handles as-coercion vs cast, float promotion, nested primitive division, and float BigDecimal`() {
        val module = parse(
            """
            class Groovy4Consts {
                static final int COERCE_STR = '5' as int
                static final int CAST_STR = (int) '5'
                static final double FLOAT_BD = 0.1G + 0.2d
                static final Integer BOXED_DIV = (5 / 2) * 2
                static final int PRIM_DIV = 5 / 2
                static final int NESTED_PRIM = (5 / 2) * 2
                static final int SUM_PRIM = 5 / 2 + 5 / 2
                static final long LONG_NESTED = (5 / 2) * 2
                static final int UNARY_NESTED = -((5 / 2) * 2)
                static final int CAST_BOXED_OUTER_PRIM = (Integer) ((5 / 2) * 2)
                static final Integer CAST_PRIM_OUTER_BOXED = (int) ((5 / 2) * 2)
                static final BigDecimal FLOAT_TO_BD = 0.1f
                static final BigDecimal MAX_EXP = 1e2147483647
            }
            """.trimIndent(),
        )
        val cls = module.classes.single { it.name == "Groovy4Consts" }
        fun eval(name: String): String? = StaticConstantEvaluator.evaluateField(cls.getDeclaredField(name))?.displayText

        assertNull(eval("COERCE_STR"))
        assertEquals("53 (0x35)", eval("CAST_STR"))
        assertEquals((0.1 + 0.2).toString(), eval("FLOAT_BD"))
        assertEquals("5", eval("BOXED_DIV"))
        assertEquals("2", eval("PRIM_DIV"))
        assertEquals("4", eval("NESTED_PRIM"))
        assertEquals("4", eval("SUM_PRIM"))
        assertEquals("4", eval("LONG_NESTED"))
        assertEquals("-5", eval("UNARY_NESTED"))
        assertEquals("4", eval("CAST_BOXED_OUTER_PRIM"))
        assertEquals("5", eval("CAST_PRIM_OUTER_BOXED"))
        assertEquals("0.1", eval("FLOAT_TO_BD"))
        val maxExp = assertNotNull(eval("MAX_EXP"))
        assertTrue(maxExp.length <= 40 && "2147483647" in maxExp, maxExp)
    }

    @Test
    fun `handles trailing-array varargs arity and skips default omission when spread is present`() {
        val module = parse(
            """
            class Util {
                void collect(String[] values) {}
                static <T> T choose(T value = 42, String label) { value }
            }
            class Use {
                void run(List values) {
                    Util.choose('label', *values)
                }
            }
            """.trimIndent(),
        )
        val util = module.classes.single { it.name == "Util" }
        val collect = util.methods.single { it.name == "collect" }
        assertTrue(0 in methodArityRange(collect))
        assertTrue(3 in methodArityRange(collect))

        val calls = mutableListOf<MethodCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitMethodCallExpression(call: MethodCallExpression) {
                    calls += call
                    super.visitMethodCallExpression(call)
                }
            },
        )
        val sig = formatSubstitutedMethodSignature(
            util.methods.single { it.name == "choose" },
            util,
            extractCallArguments(calls.single()),
        )
        assertEquals("static <T> T choose(T value = 42, String label)", sig)
    }

    @Test
    fun `respects static withTraits on class receivers and defaulted params on custom withTraits`() {
        val module = parse(
            """
            trait TraitA {}
            class StaticHost {
                static String withTraits(Class traitType) { 'static-custom' }
            }
            class DefaultParamHost {
                String withTraits(Class traitType, String label = '') { label }
            }
            class Use {
                void run(DefaultParamHost host) {
                    StaticHost.withTraits(TraitA)
                    new StaticHost().withTraits(TraitA)
                    host.withTraits(TraitA)
                }
            }
            """.trimIndent(),
        )
        val calls = mutableListOf<MethodCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitMethodCallExpression(call: MethodCallExpression) {
                    if (call.methodAsString == "withTraits") calls += call
                    super.visitMethodCallExpression(call)
                }
            },
        )
        assertNull(detectCompositeTraitExpression(calls[0]) { it.type.displayName() })
        assertNull(detectCompositeTraitExpression(calls[1]) { it.type.displayName() })
        assertNull(detectCompositeTraitExpression(calls[2]) { it.type.displayName() })
    }

    @Test
    fun `propagates wildcard upper bounds through Iterable subclasses and disambiguates overloaded setters`() {
        val module = parse(
            """
            class Rows<T> extends ArrayList<T> {}
            class OverloadedBean {
                private Object title
                void setTitle(String s) { title = s }
                void setTitle(Integer n) { title = n }
            }
            class Use {
                void run(Rows<? extends Number> rows, def dyn) {
                    def (a, b) = rows
                    def b1 = new OverloadedBean(title: 'hello')
                    def b2 = new OverloadedBean(title: 42)
                    def b3 = new OverloadedBean(title: dyn)
                }
            }
            """.trimIndent(),
        )
        val semantics = GroovySemantics(ClasspathTypeLookup.jre())
        val declarations = mutableListOf<DeclarationExpression>()
        val ctorCalls = mutableListOf<ConstructorCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitDeclarationExpression(expression: DeclarationExpression) {
                    if (expression.isMultipleAssignmentDeclaration) declarations += expression
                    super.visitDeclarationExpression(expression)
                }

                override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
                    ctorCalls += call
                    super.visitConstructorCallExpression(call)
                }
            },
        )
        val rowTypes = semantics.resolveDestructuredDeclaration(declarations.single(), module).map { (_, t) ->
            SemanticTypeFormatter.formatForDeclaration(t)
        }
        assertEquals(listOf("Number", "Number"), rowTypes)

        val bean = module.classes.single { it.name == "OverloadedBean" }
        assertEquals(listOf("title: String"), resolveMapConstructorProperties(bean, ctorCalls[0]))
        assertEquals(listOf("title: Integer"), resolveMapConstructorProperties(bean, ctorCalls[1]))
        assertEquals(listOf("title: Object"), resolveMapConstructorProperties(bean, ctorCalls[2]))
    }

    @Test
    fun `does not reuse receiver generic bindings when bounded ancestor walk fails to reach owner`() {
        val markers = (1..36).joinToString("\n") { "interface M$it {}" }
        val impls = (1..36).joinToString(", ") { "M$it" }
        val source = """
            $markers
            class Root<T> {
                T get() { null }
            }
            interface Mid extends $impls {}
            class Leaf<T> extends Root<String> implements Mid {}
            class Use {
                void run(Leaf<Integer> leaf) {}
            }
        """.trimIndent()
        val module = parse(source, "DeepHierarchy.groovy")
        val rootGet = module.classes.single { it.name == "Root" }.methods.single { it.name == "get" }
        val leafInt = module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.parameters[0].type

        // Either BFS reaches Root<String> ("String get()") or exceeds its depth cap and keeps raw "T get()";
        // it must NEVER leak Leaf's own Integer binding onto Root's T!
        val rendered = formatSubstitutedMethodSignature(rootGet, leafInt)
        assertTrue(rendered == "String get()" || rendered == "T get()", rendered)

        // Direct test where declaring class is unreachable (> 32 superclass hops away)
        val deepSource = buildString {
            appendLine("class C0<T> { T get() { null } }")
            appendLine("class C1 extends C0<String> {}")
            for (i in 2..36) appendLine("class C$i extends C${i - 1} {}")
            appendLine("class DeepLeaf<T> extends C36 {}")
            appendLine("class DeepUse { void run(DeepLeaf<Integer> leaf) {} }")
        }
        val deepModule = parse(deepSource, "DeepChain.groovy")
        val c0Get = deepModule.classes.single { it.name == "C0" }.methods.single { it.name == "get" }
        val deepLeaf = deepModule.classes.single { it.name == "DeepUse" }
            .methods.single { it.name == "run" }.parameters[0].type
        assertEquals("T get()", formatSubstitutedMethodSignature(c0Get, deepLeaf))
    }
}
