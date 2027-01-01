// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.decompiled.AsmDecompiler
import org.codehaus.groovy.ast.decompiled.AsmReferenceResolver
import org.codehaus.groovy.ast.decompiled.ClassStub
import org.codehaus.groovy.ast.decompiled.DecompiledClassNode
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.ClassNodeResolver
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverGroovyCoreEdgeCasesTest {

    private fun parse(source: String, name: String = "EdgeCases.groovy"): ModuleNode {
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = URI.create("file:///$name"),
                content = source,
                compilePhase = Phases.CANONICALIZATION,
            ),
        )
        return assertNotNull(result.ast, "Failed to parse:\n$source")
    }

    private fun decompileJdkClass(cls: Class<*>): ClassNode {
        val resource = "${cls.name.replace('.', '/')}.class"
        val url = assertNotNull(cls.classLoader?.getResource(resource) ?: ClassLoader.getSystemResource(resource))
        val stub: ClassStub = AsmDecompiler.parseClass(url)
        val resolver = AsmReferenceResolver(ClassNodeResolver(), CompilationUnit())
        return DecompiledClassNode(stub, resolver)
    }

    // -------------------------------------------------------------------------
    // Gap 1: Generics, Wildcards, Varargs, Raw Types, Bounded Binary Type Vars
    // -------------------------------------------------------------------------

    @Test
    fun `handles recursive bounds, wildcards, nested generics, raw types, and arrays`() {
        val module = parse(
            """
            class Node<N extends Node<N>> {
                N self() { null }
            }
            class Item {}
            class Bag<E> {
                E first() { null }
                E[] toArray(E[] dest) { dest }
            }
            class Use {
                void run(
                    Node<?> anyNode,
                    Bag<List<Item>> nested,
                    Bag rawBag,
                    Bag<? extends Item> covBag,
                    Bag<? super Item> contraBag
                ) {}
            }
            """.trimIndent(),
        )
        val nodeCls = module.classes.single { it.name == "Node" }
        val bagCls = module.classes.single { it.name == "Bag" }
        val runParams = module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.parameters
        val first = bagCls.methods.single { it.name == "first" }

        assertEquals(
            "N self()",
            formatSubstitutedMethodSignature(nodeCls.methods.single { it.name == "self" }, runParams[0].type),
        )
        assertEquals("List<Item> first()", formatSubstitutedMethodSignature(first, runParams[1].type))
        assertEquals("E first()", formatSubstitutedMethodSignature(first, runParams[2].type))
        assertEquals("E first()", formatSubstitutedMethodSignature(first, runParams[3].type))
        assertEquals("E first()", formatSubstitutedMethodSignature(first, runParams[4].type))
        assertEquals(
            "List<Item>[] toArray(List<Item>[] dest)",
            formatSubstitutedMethodSignature(bagCls.methods.single { it.name == "toArray" }, runParams[1].type),
        )
    }

    @Test
    fun `unifies varargs type parameters and preserves concrete default-package class named T`() {
        val module = parse(
            """
            class T {}
            class Factory {
                static <E> List<E> listOf(E... values) { null }
                static <X> X keep(X a, T concreteT) { a }
            }
            class Use {
                void run() {
                    Factory.listOf('a', 'b')
                    Factory.keep('hi', new T())
                }
            }
            """.trimIndent(),
        )
        val factoryCls = module.classes.single { it.name == "Factory" }
        val calls = mutableListOf<MethodCallExpression>()
        module.classes.single { it.name == "Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitMethodCallExpression(call: MethodCallExpression) {
                    calls += call
                    super.visitMethodCallExpression(call)
                }
            },
        )
        val listOfCall = calls.single { it.methodAsString == "listOf" }
        assertEquals(
            "static List<String> listOf(String... values)",
            formatSubstitutedMethodSignature(
                factoryCls.methods.single { it.name == "listOf" },
                factoryCls,
                extractCallArguments(listOfCall),
                isVarArgsOverride = true,
            ),
        )
        val keepCall = calls.single { it.methodAsString == "keep" }
        assertEquals(
            "static String keep(String a, T concreteT)",
            formatSubstitutedMethodSignature(
                factoryCls.methods.single { it.name == "keep" },
                factoryCls,
                extractCallArguments(keepCall),
            ),
        )
    }

    @Test
    fun `matches EnumSet of, preserves StringBuilder visibility bridges, and skips generic erasure bridges`() {
        val enumSetNode = decompileJdkClass(java.util.EnumSet::class.java)
        val ofMethod = matchDecompiledMethod(
            decompiledOwner = enumSetNode,
            methodName = "of",
            qualifiedParameters = listOf("java.lang.Enum"),
            isStatic = true,
        )
        assertNotNull(ofMethod, "Expected EnumSet.of(E) to match erased java.lang.Enum")

        val sbNode = decompileJdkClass(StringBuilder::class.java)
        assertNotNull(
            matchDecompiledMethod(sbNode, "length", emptyList(), isStatic = false),
            "Visibility bridge StringBuilder.length() must still match",
        )

        val bridgeOwner = ClassNode("Demo", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        bridgeOwner.addMethod(
            MethodNode(
                "compareTo",
                Modifier.PUBLIC,
                ClassHelper.int_TYPE,
                arrayOf(Parameter(ClassHelper.STRING_TYPE, "other")),
                ClassNode.EMPTY_ARRAY,
                null,
            ),
        )
        val bridge = MethodNode(
            "compareTo",
            Modifier.PUBLIC or Modifier.VOLATILE,
            ClassHelper.int_TYPE,
            arrayOf(Parameter(ClassHelper.OBJECT_TYPE, "o")),
            ClassNode.EMPTY_ARRAY,
            null,
        ).apply { isSynthetic = true }
        bridgeOwner.addMethod(bridge)
        assertNull(
            matchDecompiledMethod(bridgeOwner, "compareTo", listOf("java.lang.Object"), isStatic = false),
            "Generic erasure bridge must not be matched when non-bridge peer exists",
        )
    }

    // -------------------------------------------------------------------------
    // Gap 2: Constant Folding Edge Cases
    // -------------------------------------------------------------------------

    @Test
    fun `constant evaluator handles overflow, division, BigDecimal, shift widths, cycles, controls, and casts`() {
        val module = parse(
            """
            class EdgeConsts {
                static final int INT_MIN = -2147483648
                static final int INT_MIN_DIV = INT_MIN / -1
                static final int NEG_INT_MIN = -INT_MIN
                static final long LONG_MIN = -9223372036854775808L
                static final long LONG_MIN_DIV = LONG_MIN / -1L
                static final int MOD_ZERO = 10 % 0
                static final int SHIFT_32 = 1 << 33L
                static final long SHIFT_64 = 1L << 33L
                static final int CYCLE_A = CYCLE_B + 1
                static final int CYCLE_B = CYCLE_A + 1
                static final BigDecimal SUM_BD = 0.1 + 0.2
                static final BigDecimal HALF_BD = 1 / 2
                static final BigDecimal THIRD_BD = 1 / 3
                static final int INT_DIV = 5 / 2
                static final byte NEG_BYTE = -128
                static final int CHAR_CODE = (int) 'A'
                static final String CTRL = "\u0000\u001b\u007f"
                static final int X = 42
                static final int DYNAMIC_REF = unknown.X
                final int INSTANCE_ONLY = 9
            }
            """.trimIndent(),
        )
        val cls = module.classes.single { it.name == "EdgeConsts" }
        fun eval(name: String): String? = StaticConstantEvaluator.evaluateField(cls.getDeclaredField(name))?.displayText

        assertNull(eval("INT_MIN_DIV"))
        assertNull(eval("NEG_INT_MIN"))
        assertNull(eval("LONG_MIN_DIV"))
        assertNull(eval("MOD_ZERO"))
        assertEquals("2", eval("SHIFT_32"))
        assertEquals("8589934592 (0x200000000)", eval("SHIFT_64"))
        assertNull(eval("CYCLE_A"))
        assertNull(eval("CYCLE_B"))
        assertEquals("0.3", eval("SUM_BD"))
        assertEquals("0.5", eval("HALF_BD"))
        assertNull(eval("THIRD_BD"))
        assertEquals("2", eval("INT_DIV"))
        assertEquals("-128", eval("NEG_BYTE"))
        assertEquals("65 (0x41)", eval("CHAR_CODE"))
        val ctrl = assertNotNull(eval("CTRL"))
        assertTrue("\\u0000" in ctrl && "\\u001b" in ctrl && "\\u007f" in ctrl, ctrl)
        assertNull(eval("DYNAMIC_REF"))
        assertNull(eval("INSTANCE_ONLY"))
    }

    // -------------------------------------------------------------------------
    // Gap 3: Traits, Cyclic Hierarchies, LinkageError, Non-Trait Casts & Custom withTraits
    // -------------------------------------------------------------------------

    @Test
    fun `handles cyclic hierarchies, LinkageError, Closeable dedup, custom Trait, and chained casts`() {
        val cyclicModule = parse(
            """
            class CyclicA extends CyclicB {}
            class CyclicB extends CyclicA {}
            """.trimIndent(),
        )
        val cyclicA = cyclicModule.classes.single { it.name == "CyclicA" }
        assertTrue(analyzeTypeHierarchy(cyclicA).traits.isEmpty())

        val module = parse(
            """
            package com.example
            @interface Trait {}
            @com.example.Trait
            class NotAGroovyTrait {}
            trait TraitA {}
            trait TraitB {}
            interface Managed extends java.io.Closeable {}
            class Closing implements Managed {}
            class CustomHost {
                Object withTraits(Object... args) { this }
            }
            class Base {}
            class Use {
                void run(Base base, CustomHost host) {
                    def str = base as String
                    def num = base as int
                    def badWith = base.withTraits(String)
                    def customWith = host.withTraits(TraitA)
                    def chained = (base as TraitA) as TraitB
                }
            }
            """.trimIndent(),
        )
        assertFalse(module.classes.single { it.name.endsWith("NotAGroovyTrait") }.isGroovyTrait())

        val closing = module.classes.single { it.name.endsWith("Closing") }
        val closingHierarchy = analyzeTypeHierarchy(closing)
        assertEquals(listOf("Closeable"), closingHierarchy.notableInterfaces)

        // Simulate missing binary supertype throwing NoClassDefFoundError during inspection
        val brokenNode = object : ClassNode("Broken", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE) {
            override fun getInterfaces(): Array<ClassNode> = throw NoClassDefFoundError("missing/Dep")
        }
        assertFalse(brokenNode.isGroovyTrait())
        assertEquals(TypeHierarchySummary(emptyList(), emptyList()), analyzeTypeHierarchy(brokenNode))

        val casts = mutableListOf<CastExpression>()
        val calls = mutableListOf<MethodCallExpression>()
        module.classes.single { it.name.endsWith("Use") }.methods.single { it.name == "run" }.code.visit(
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

        val strCast = casts.first { it.type.name == "java.lang.String" }
        val intCast = casts.first { it.type == ClassHelper.int_TYPE }
        val outerChained = casts.first { it.type.name.endsWith("TraitB") }
        assertNull(detectCompositeTraitExpression(strCast) { it.type.displayName() })
        assertNull(detectCompositeTraitExpression(intCast) { it.type.displayName() })
        val chainedInfo = assertNotNull(detectCompositeTraitExpression(outerChained) { it.type.displayName() })
        assertEquals("Base as TraitA, TraitB", chainedInfo.compositeSignature)

        assertNull(detectCompositeTraitExpression(calls[0]) { it.type.displayName() })
        assertNull(detectCompositeTraitExpression(calls[1]) { it.type.displayName() })
    }

    // -------------------------------------------------------------------------
    // Gap 4: Destructuring Edge Cases
    // -------------------------------------------------------------------------

    @Test
    fun `handles duplicate underscore, out-of-bounds, Tuple3, and wildcard destructuring`() {
        val module = parse(
            """
            import groovy.lang.Tuple2
            import groovy.lang.Tuple3
            import groovy.lang.Tuple4
            class Use {
                void run(
                    Tuple4<String, Integer, Boolean, Double> t4,
                    Tuple3<String, Integer, Long> t3,
                    Tuple2<String, ?> wildPair,
                    List<?> wildList,
                    List<? extends Number> upperList,
                    List<? super Integer> lowerList,
                    Map.Entry<String, Long> entry
                ) {
                    def (a, _, c, _) = t4
                    def (x0, x1, x2) = t3
                    def (w0, w1, oob) = wildPair
                    def (u0) = wildList
                    def (n0) = upperList
                    def (l0) = lowerList
                    def (k, v, extra) = entry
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

        val dupVars = (declarations[0].leftExpression as TupleExpression).expressions
            .filterIsInstance<VariableExpression>()
        val dupResolved = dupVars.map { v ->
            val resolved = assertNotNull(semantics.resolveDestructuredVariable(v, declarations[0], module))
            resolved.index to SemanticTypeFormatter.formatForHover(resolved.elementType)
        }
        assertEquals(listOf(0 to "String", 1 to "Integer", 2 to "Boolean", 3 to "Double"), dupResolved)

        fun typesList(decl: DeclarationExpression): List<String> =
            semantics.resolveDestructuredDeclaration(decl, module).map { (_, t) ->
                SemanticTypeFormatter.formatForDeclaration(t)
            }

        assertEquals(listOf("String", "Integer", "Long"), typesList(declarations[1]))
        assertEquals(listOf("String", "def", "def"), typesList(declarations[2]))
        assertEquals(listOf("def"), typesList(declarations[3]))
        assertEquals(listOf("Number"), typesList(declarations[4]))
        assertEquals(listOf("def"), typesList(declarations[5]))
        assertEquals(listOf("String", "Long", "def"), typesList(declarations[6]))
    }

    @Test
    fun `finds destructuring declaration inside field initializer closure`() {
        val module = parse(
            """
            import groovy.lang.Tuple2
            class Use {
                Closure fieldClosure = { Tuple2<String, Integer> p ->
                    def (fx, fy) = p
                }
            }
            """.trimIndent(),
        )
        val useClass = module.classes.single { it.name == "Use" }
        val innerVars = mutableListOf<VariableExpression>()
        useClass.getDeclaredField("fieldClosure").initialExpression.visit(
            object : CodeVisitorSupport() {
                override fun visitVariableExpression(expression: VariableExpression) {
                    if (expression.name == "fx") innerVars += expression
                    super.visitVariableExpression(expression)
                }
            },
        )
        val fieldDecl = assertNotNull(findDestructuringDeclaration(innerVars.first(), module))
        assertTrue(fieldDecl.isMultipleAssignmentDeclaration)
    }

    // -------------------------------------------------------------------------
    // Gap 5: Constructor Visibility, Inner Class $p$, Map-Constructor Edge Cases
    // -------------------------------------------------------------------------

    @Test
    fun `enforces constructor visibility and strips synthetic outer inner-class param`() {
        val module = parse(
            """
            package p1
            import groovy.transform.PackageScope
            class Target {
                private Target(int secret) {}
                protected Target(String sub) {}
                @PackageScope Target(boolean pkg) {}
                public Target(double pub) {}
            }
            """.trimIndent(),
        )
        val target = module.classes.single { it.name == "p1.Target" }
        val otherPkg = ClassNode("p2.Other", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val samePkg = ClassNode("p1.Peer", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)

        assertEquals(4, visibleConstructors(target, target, isSuperCall = false, isThisCall = true).size)
        assertEquals(2, visibleConstructors(target, otherPkg, isSuperCall = true, isThisCall = false).size)
        assertEquals(1, visibleConstructors(target, otherPkg, isSuperCall = false, isThisCall = false).size)
        assertEquals(3, visibleConstructors(target, samePkg, isSuperCall = false, isThisCall = false).size)

        val innerOwner = ClassNode("Outer\$Inner", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        innerOwner.addConstructor(
            ConstructorNode(
                Modifier.PUBLIC,
                arrayOf(
                    Parameter(ClassHelper.OBJECT_TYPE, "\$p\$"),
                    Parameter(ClassHelper.STRING_TYPE, "label"),
                ),
                ClassNode.EMPTY_ARRAY,
                null,
            ),
        )
        val innerCtors = visibleConstructors(innerOwner, null, isSuperCall = false, isThisCall = false)
        assertEquals(1, innerCtors.single().parameters.size)
        assertEquals("label", innerCtors.single().parameters.single().name)
    }

    @Test
    fun `resolves setter and inherited map-constructor properties while excluding static and explicit Map ctors`() {
        val module = parse(
            """
            package p1
            class BaseBean {
                String inherited
                static String STATIC_IGNORED
            }
            class SubBean extends BaseBean {
                private String backing
                void setLabel(String v) { backing = v }
            }
            class ExplicitMapCtor {
                String host
                ExplicitMapCtor(Map config) {}
            }
            class Use {
                void run() {
                    def s = new SubBean(label: 'ok', inherited: 'yes', STATIC_IGNORED: 'no')
                }
            }
            """.trimIndent(),
        )
        val subBean = module.classes.single { it.name == "p1.SubBean" }
        val explicitMap = module.classes.single { it.name == "p1.ExplicitMapCtor" }
        assertFalse(hasExplicitMapConstructor(subBean))
        assertTrue(hasExplicitMapConstructor(explicitMap))

        val calls = mutableListOf<ConstructorCallExpression>()
        module.classes.single { it.name == "p1.Use" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
                    calls += call
                    super.visitConstructorCallExpression(call)
                }
            },
        )
        val resolvedProps = resolveMapConstructorProperties(subBean, calls.single())
        assertEquals(listOf("label: String", "inherited: String"), resolvedProps)
    }

    // -------------------------------------------------------------------------
    // Gap 6: Type-Token Scanner Edge Cases
    // -------------------------------------------------------------------------

    @Test
    fun `handles void, comments, multi-line, FQN, annotations, non-sealed, multi-catch, Object, and CRLF`() {
        val source = (
            "package com.example.order\n" +
                "import java.sql.SQLException\n" +
                "@interface Tag { String value() }\n" +
                "@interface NotNull {}\n" +
                "class Order {}\n" +
                "sealed class Base {}\n" +
                "@Tag(\"a { b\")\n" +
                "non-sealed class Child extends Base {\n" +
                "    com.example.order.Order order\n" +
                "    Map</* key */ String,\n" +
                "        List<@NotNull Order>> table\n" +
                "    java.util.List<java.lang.String> qualified\n" +
                "    Object explicitObj\n" +
                "    void doNothing(Object param, Order... varargs) {\n" +
                "        Order[][] matrix = null\n" +
                "        for (Order item : []) {}\n" +
                "        def fn = { Order o -> o }\n" +
                "        // 🚀 emoji prefix\n" +
                "        Object local = param\n" +
                "        if (local instanceof Order) {}\n" +
                "        try {\n" +
                "        } catch (IOException | SQLException ex) {\n" +
                "        }\n" +
                "    }\n" +
                "}\n"
            ).replace("\n", "\r\n")
        val module = parse(source, "TokenEdges.groovy")
        val lines = source.split("\r\n")

        fun offsetOf(marker: String, token: String, occurrence: Int = 0): Pair<Int, Int> {
            val lineIdx = lines.indexOfFirst { marker in it }
            assertTrue(lineIdx >= 0, "Marker '$marker' not found")
            val line = lines[lineIdx]
            var col = -1
            var from = 0
            repeat(occurrence + 1) {
                col = line.indexOf(token, from)
                from = col + 1
            }
            assertTrue(col >= 0, "Token '$token' not found in '$line'")
            val lineStart = lines.take(lineIdx).sumOf { it.length + 2 }
            return (lineStart + col + 1) to (lineIdx + 1)
        }

        fun resolve(marker: String, token: String, occurrence: Int = 0): Pair<String, String>? {
            val (offset, line1) = offsetOf(marker, token, occurrence)
            val hit = findTypeTokenAt(module, source, offset, line1) ?: return null
            return hit.type.displayName() to source.substring(hit.startOffset, hit.endOffset)
        }

        assertEquals("Base" to "Base", resolve("non-sealed class Child extends Base", "Base"))
        assertEquals("Order" to "Order", resolve("com.example.order.Order order", "Order"))
        assertNull(resolve("com.example.order.Order order", "order", occurrence = 0))
        assertNull(resolve("com.example.order.Order order", "order", occurrence = 1))
        assertEquals("String" to "String", resolve("Map</* key */ String,", "String"))
        assertEquals("Order" to "Order", resolve("List<@NotNull Order>>", "Order"))
        assertEquals("List" to "List", resolve("java.util.List<java.lang.String>", "List"))
        assertEquals("String" to "String", resolve("java.util.List<java.lang.String>", "String"))
        assertEquals("Object" to "Object", resolve("Object explicitObj", "Object"))
        assertNull(resolve("void doNothing", "void"), "void must never match as a type token")
        assertNull(resolve("void doNothing", "doNothing"), "method name must not match as a type token")
        assertEquals("Object" to "Object", resolve("void doNothing(Object param", "Object"))
        assertEquals("Order" to "Order", resolve("Order... varargs", "Order"))
        assertEquals("Order" to "Order", resolve("Order[][] matrix", "Order"))
        assertEquals("Order" to "Order", resolve("for (Order item", "Order"))
        assertEquals("Order" to "Order", resolve("{ Order o ->", "Order"))
        assertEquals("Object" to "Object", resolve("Object local = param", "Object"))
        assertNull(resolve("if (local instanceof Order)", "instanceof"), "instanceof keyword must not be hijacked")
        assertEquals("Order" to "Order", resolve("if (local instanceof Order)", "Order"))
        assertEquals("IOException" to "IOException", resolve("catch (IOException | SQLException ex)", "IOException"))
        assertEquals("SQLException" to "SQLException", resolve("catch (IOException | SQLException ex)", "SQLException"))
        assertNull(resolve("import java.sql.SQLException", "SQLException"), "import must not be hijacked")
    }
}
