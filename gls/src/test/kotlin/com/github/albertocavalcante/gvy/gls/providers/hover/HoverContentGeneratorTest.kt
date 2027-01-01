// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.mockk.every
import io.mockk.mockk
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.AttributeExpression
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.syntax.Token
import org.eclipse.lsp4j.MarkupKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Modifier
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class HoverContentGeneratorTest {

    private lateinit var semantics: GroovySemantics
    private lateinit var generator: HoverContentGenerator

    @BeforeEach
    fun setup() {
        semantics = mockk()
        generator = HoverContentGenerator(semantics)
    }

    @Test
    fun `generateHover for VariableExpression returns formatted code`() {
        val varExpr = VariableExpression("testVar", ClassHelper.STRING_TYPE)

        val result = generator.generateHover(varExpr)

        assertTrue(result.isSuccess)
        val hover = result.getOrNull()!!
        val contents = hover.contents.right

        assertEquals(MarkupKind.MARKDOWN, contents.kind)
        assertTrue(contents.value.contains("```groovy"))
        assertTrue(contents.value.contains("String testVar"))
    }

    @Test
    fun `generateHover for MethodNode returns details`() {
        val methodNode = MethodNode(
            "testMethod",
            Modifier.PUBLIC or Modifier.STATIC,
            ClassHelper.int_TYPE,
            arrayOf(Parameter(ClassHelper.STRING_TYPE, "arg1")),
            null,
            null,
        )

        val result = generator.generateHover(methodNode)

        assertTrue(result.isSuccess)
        val hover = result.getOrNull()!!
        val contents = hover.contents.right

        assertTrue(contents.value.contains("public static int testMethod(String arg1)"))
        assertTrue(contents.value.contains("**Return Type**: int"))
        assertTrue(contents.value.contains("**Modifiers**: public static"))
    }

    @Test
    fun `a constructor declaration is a constructor card without a return type`() {
        val constructor = ConstructorNode(
            Modifier.PUBLIC,
            arrayOf(Parameter(ClassHelper.STRING_TYPE, "name")),
            ClassNode.EMPTY_ARRAY,
            null,
        ).apply { declaringClass = ClassNode("demo.Dog", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE) }

        val contents = generator.generateHover(constructor).getOrNull()!!.contents.right.value

        assertEquals(
            "### Constructor\n\n```groovy\npublic Dog(String name)\n```\n\n**Modifiers**: public\n**Owner**: Dog",
            contents.trim(),
        )
    }

    @Test
    fun `generateHover for ClassNode returns class structure`() {
        val classNode = ClassNode("com.test.MyClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        classNode.addField("myField", Modifier.PRIVATE, ClassHelper.STRING_TYPE, null)
        classNode.addMethod("myMethod", Modifier.PUBLIC, ClassHelper.VOID_TYPE, arrayOf<Parameter>(), null, null)

        val result = generator.generateHover(classNode)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value

        assertTrue(contents.contains("class MyClass"))
        assertTrue(contents.contains("- myMethod()"))
        assertTrue(contents.contains("- String myField"))
    }

    @Test
    fun `class reference shows the referenced class and qualified name without AST details`() {
        val classNode = ClassNode("demo.money.Money", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val expression = ClassExpression(classNode)

        val result = generator.generateHover(expression)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value
        assertTrue(contents.contains("class Money"), contents)
        assertTrue(contents.contains("demo.money.Money"), contents)
        assertFalse(contents.contains("ClassExpression@"), contents)
        assertFalse(contents.contains("AST Node"), contents)
    }

    @Test
    fun `JDK nested class reference uses a stable class card`() {
        val expression = ClassExpression(ClassHelper.make("java.util.Map\$Entry"))

        val contents = generator.generateHover(expression).getOrNull()!!.contents.right.value

        assertTrue(contents.contains("Entry"), contents)
        assertTrue(contents.contains("java.util.Map\$Entry"), contents)
        assertFalse(contents.contains("ClassExpression@"), contents)
    }

    @Test
    fun `unsupported node fallback never exposes object identity`() {
        val node = object : ASTNode() {
            override fun getText(): String = "receiver?.value"
            override fun toString(): String = "ASTNode@a683702"
        }

        val contents = generator.generateHover(node).getOrNull()!!.contents.right.value

        assertTrue(contents.contains("receiver?.value"), contents)
        assertFalse(contents.contains("ASTNode@"), contents)
    }

    @Test
    fun `safe navigation is reported only where the source uses it`() {
        val plain = PropertyExpression(VariableExpression("config"), "value")
        val safe = PropertyExpression(VariableExpression("config"), ConstantExpression("value"), true)

        val plainHover = generator.generateHover(plain).getOrNull()!!.contents.right.value
        val safeHover = generator.generateHover(safe).getOrNull()!!.contents.right.value

        assertFalse(plainHover.contains("Safe Navigation"), plainHover)
        assertTrue(safeHover.contains("config?.value"), safeHover)
        assertTrue(safeHover.contains("**Safe Navigation**: true"), safeHover)
    }

    @Test
    fun `a property access is echoed with the operator and the receiver the source wrote`() {
        fun card(expression: PropertyExpression) =
            generator.generateHover(expression).getOrNull()!!.contents.right.value
        fun echoed(expression: PropertyExpression) =
            card(expression).substringAfter("```groovy\n").substringBefore("\n```")
        val dogs = VariableExpression("dogs")
        val spread = PropertyExpression(dogs, ConstantExpression("name"), true).apply { isSpreadSafe = true }
        val attribute = AttributeExpression(VariableExpression("dog"), ConstantExpression("name"))
        val safeAttribute = AttributeExpression(VariableExpression("dog"), ConstantExpression("name"), true)
        val quoted = PropertyExpression(VariableExpression("dog"), "my-prop")
        val onCall = PropertyExpression(
            MethodCallExpression(
                VariableExpression("this"),
                "find",
                ArgumentListExpression(ConstantExpression("Rex")),
            ),
            "name",
        )

        assertEquals("dogs*.name", echoed(spread))
        assertFalse(card(spread).contains("Safe Navigation"), "a spread is not a safe navigation: ${card(spread)}")
        assertEquals("dog.@name", echoed(attribute))
        assertEquals("dog?.@name", echoed(safeAttribute))
        assertEquals("dog.'my-prop'", echoed(quoted))
        assertEquals("find('Rex').name", echoed(onCall))
        val constant = PropertyExpression(ClassExpression(ClassHelper.make("demo.Dog")), "COUNT")
        assertEquals("Dog.COUNT", echoed(constant), "a class receiver is written without its package")
    }

    @Test
    fun `static property fallback terminates on a cyclic class hierarchy`() {
        val a = ClassNode("demo.A", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val b = ClassNode("demo.B", Modifier.PUBLIC, a)
        val field = FieldNode("VALUE", Modifier.PUBLIC or Modifier.STATIC, ClassHelper.int_TYPE, b, null)
        b.addField(field)
        a.superClass = b

        // Groovy's getField can loop on a missing member. Bound the wait and dismantle the cycle even on failure.
        val lookup = FutureTask {
            val missing = propertyDeclaration(PropertyExpression(ClassExpression(a), "missing"), null, null)
            val present = propertyDeclaration(PropertyExpression(ClassExpression(a), "VALUE"), null, null)
            missing to present
        }
        val worker = Thread(lookup, "cyclic-property-declaration-test").apply {
            isDaemon = true
            start()
        }
        try {
            val (missing, present) = lookup.get(CYCLE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertNull(missing)
            assertSame(field, present)
        } finally {
            a.superClass = ClassHelper.OBJECT_TYPE
            worker.join(TimeUnit.SECONDS.toMillis(CYCLE_TIMEOUT_SECONDS))
            assertFalse(worker.isAlive, "Property lookup did not stop after removing the cycle")
        }
    }

    @Test
    fun `static property fallback still finds an inherited field in an acyclic hierarchy`() {
        val base = ClassNode("demo.Base", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val child = ClassNode("demo.Child", Modifier.PUBLIC, base)
        val field = FieldNode("VALUE", Modifier.PUBLIC or Modifier.STATIC, ClassHelper.int_TYPE, base, null)
        base.addField(field)

        assertSame(field, propertyDeclaration(PropertyExpression(ClassExpression(child), "VALUE"), null, null))
    }

    @Test
    fun `unresolved property does not claim Object is its inferred type`() {
        val expression = PropertyExpression(VariableExpression("config"), "value")

        val contents = generator.generateHover(expression).getOrNull()!!.contents.right.value

        assertTrue(contents.contains("config.value"), contents)
        assertFalse(contents.contains("**Property Type**"), contents)
    }

    @Test
    fun `resolved property displays its actual type`() {
        val expression = PropertyExpression(VariableExpression("config"), "value").apply {
            type = ClassHelper.STRING_TYPE
        }

        val contents = generator.generateHover(expression).getOrNull()!!.contents.right.value

        assertTrue(contents.contains("**Property Type**: String"), contents)
    }

    @Test
    fun `domain class named Object remains visible as a property type`() {
        val expression = PropertyExpression(VariableExpression("config"), "value").apply {
            type = ClassNode("demo.Object", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        }

        val contents = generator.generateHover(expression).getOrNull()!!.contents.right.value

        assertTrue(contents.contains("**Property Type**: Object"), contents)
    }

    @Test
    fun `generateHover handles null type resolution gracefully`() {
        val varExpr = VariableExpression("unknownVar")
        val moduleNode = mockk<ModuleNode>(relaxed = true)

        every { semantics.resolveType(any(), moduleNode) } returns SemanticType.Unknown("unknown")

        val result = generator.generateHover(varExpr, moduleNode)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value

        assertTrue(contents.contains("def unknownVar"))
        assertTrue(contents.contains("**Inferred Type**: unresolved"), contents)
    }

    @Test
    fun `non-declarable types stay in descriptions instead of Groovy snippets`() {
        val variable = VariableExpression("item")
        val declaration = DeclarationExpression(
            variable,
            Token.newSymbol("=", -1, -1),
            VariableExpression("missing"),
        )
        val moduleNode = mockk<ModuleNode>(relaxed = true)
        val unknown = SemanticType.Unknown("internal diagnostic")
        val text = SemanticType.Known("java.lang.String")
        val cases = listOf(
            unknown to "unresolved",
            SemanticType.Array(unknown) to "unresolved[]",
            SemanticType.Known("java.util.List", listOf(unknown)) to "List<unresolved>",
            SemanticType.Union(setOf(text, unknown)) to "String | unresolved",
            SemanticType.Null to "null",
        )
        for ((type, expected) in cases) {
            every { semantics.resolveType(any(), moduleNode) } returns type
            for (node in listOf(variable, declaration)) {
                val contents = generator.generateHover(node, moduleNode).getOrThrow().contents.right.value
                assertTrue(contents.contains("def item"), contents)
                assertTrue(contents.contains("**Inferred Type**: $expected"), contents)
                assertFalse(contents.contains("internal diagnostic"), contents)
            }
        }
    }

    @Test
    fun `generateHover for DeclarationExpression returns variable declaration details`() {
        val varExpr = VariableExpression("myVar", ClassHelper.int_TYPE)
        val declExpr = DeclarationExpression(
            varExpr,
            Token.newSymbol("=", -1, -1),
            ConstantExpression(42),
        )

        val result = generator.generateHover(declExpr)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value

        // This is expected to FAIL if branch order is wrong (will show "### Binary Expression")
        assertTrue(
            contents.contains("### Variable Declaration"),
            "Expected Variable Declaration section but found: $contents",
        )
        assertTrue(contents.contains("int myVar"))
    }

    @Test
    fun `generateHover for BinaryExpression returns binary expression details`() {
        val left = VariableExpression("a", ClassHelper.int_TYPE)
        val right = VariableExpression("b", ClassHelper.int_TYPE)
        val binaryExpr = BinaryExpression(
            left,
            Token.newSymbol("+", -1, -1),
            right,
        )

        val result = generator.generateHover(binaryExpr)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value

        assertTrue(contents.contains("### Binary Expression"))
        assertTrue(contents.contains("**Operator**: +"))
    }

    @Test
    fun `generateHover for ImportNode returns import details`() {
        val importNode = ImportNode(ClassHelper.make("java.util.List"), "List")

        val result = generator.generateHover(importNode)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value

        assertTrue(contents.contains("### Import"))
        assertTrue(contents.contains("import java.util.List"))
        assertTrue(contents.contains("**Class**: java.util.List"))
    }

    @Test
    fun `generateHover for package star import displays package`() {
        val result = generator.generateHover(ImportNode("groovy.transform."))

        assertTrue(result.isSuccess, result.exceptionOrNull()?.toString())
        val contents = result.getOrThrow().contents.right.value
        assertTrue(contents.contains("import groovy.transform.*"))
        assertTrue("**Package**: groovy.transform" in contents.lines())
        assertTrue("**Class**: none" in contents.lines())
    }

    @Test
    fun `generateHover for static star import displays class`() {
        val result = generator.generateHover(ImportNode(ClassHelper.make("java.lang.Math")))

        assertTrue(result.isSuccess, result.exceptionOrNull()?.toString())
        val contents = result.getOrThrow().contents.right.value
        assertTrue(contents.contains("import static java.lang.Math.*"))
        assertTrue(contents.contains("**Class**: java.lang.Math"))
    }

    @Test
    fun `generateHover for PropertyNode shows getter and setter availability`() {
        val classNode = ClassNode("TestClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val fieldNode = FieldNode("myProperty", Modifier.PRIVATE, ClassHelper.STRING_TYPE, classNode, null)

        // Create PropertyNode with getter but no setter
        val propertyNode = PropertyNode(
            fieldNode,
            Modifier.PUBLIC,
            BlockStatement(), // getter block present
            null, // setter block absent
        )
        propertyNode.declaringClass = classNode

        val result = generator.generateHover(propertyNode)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value

        assertTrue(contents.contains("### Property"), "Should have Property section")
        assertTrue(contents.contains("String myProperty"), "Should show property type and name")
        assertTrue(contents.contains("**Getter**: available"), "Should indicate getter is available")
        assertTrue(contents.contains("**Setter**: none"), "Should indicate setter is not available")
    }

    @Test
    fun `generateHover for PropertyNode with both getter and setter`() {
        val classNode = ClassNode("TestClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val fieldNode = FieldNode("readWriteProp", Modifier.PRIVATE, ClassHelper.int_TYPE, classNode, null)

        val propertyNode = PropertyNode(
            fieldNode,
            Modifier.PUBLIC,
            BlockStatement(), // getter present
            BlockStatement(), // setter present
        )
        propertyNode.declaringClass = classNode

        val result = generator.generateHover(propertyNode)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value

        assertTrue(contents.contains("**Getter**: available"))
        assertTrue(contents.contains("**Setter**: available"))
    }

    @Test
    fun `generateHover for FieldNode shows field details`() {
        val classNode = ClassNode("TestClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val fieldNode = FieldNode(
            "myField",
            Modifier.PRIVATE or Modifier.STATIC,
            ClassHelper.STRING_TYPE,
            classNode,
            ConstantExpression("default"),
        )

        val result = generator.generateHover(fieldNode)

        assertTrue(result.isSuccess)
        val contents = result.getOrNull()!!.contents.right.value

        assertTrue(contents.contains("### Field"), "Should have Field section")
        assertTrue(contents.contains("String myField"), "Should show field type and name")
        assertTrue(contents.contains("**Modifiers**: private static"), "Should show modifiers")
        assertTrue(contents.contains("**Initial Value**: default"), "Should show initial value")
    }

    @Test
    fun `static type hover does not invoke semantic resolution`() {
        val varExpr = VariableExpression("testVar", ClassHelper.STRING_TYPE)

        val result = generator.generateHover(varExpr)

        assertTrue(result.isSuccess, "Should succeed with static type reference")
    }

    @Test
    fun `generateHover propagates resolveType exception for dynamic variables`() {
        // Create a dynamic variable (def x = ...) that requires semantic resolution
        val varExpr = VariableExpression("testVar", ClassHelper.OBJECT_TYPE)
        val moduleNode = mockk<ModuleNode>(relaxed = true)

        // resolveType throws exception for dynamic types
        every { semantics.resolveType(any(), any()) } throws RuntimeException("Resolution failed")

        // The exception propagates up - this documents that HoverContentGenerator
        // doesn't catch resolveType exceptions (may want to add error handling later)
        val exception = assertThrows<RuntimeException> {
            generator.generateHover(varExpr, moduleNode)
        }
        assertEquals("Resolution failed", exception.message)
    }

    @Test
    fun `generateHover for ClosureExpression with null variableScope does not throw NPE`() {
        // ClosureExpression can have null variableScope when the closure is created
        // but not fully resolved (e.g., in partially parsed or extracted source files)
        val closureExpr = ClosureExpression(
            arrayOf<Parameter>(),
            BlockStatement(),
        )
        // Explicitly ensure variableScope is null (it's the default, but being explicit for the test)
        // The variableScope is not set in the constructor, so it should be null

        val result = generator.generateHover(closureExpr)

        // Should succeed without NPE
        assertTrue(result.isSuccess, "Should handle null variableScope gracefully")
        val contents = result.getOrNull()!!.contents.right.value
        assertTrue(contents.contains("Closure"), "Should have Closure section")
    }

    @Test
    fun `generateHover for source enum lists declared constants and omits compiler-generated members`() {
        val unit = CompilationUnit()
        unit.addSource(
            "Color.groovy",
            """
            enum Color {
                RED,
                GREEN
                String label() { name().toLowerCase() }
            }
            """.trimIndent(),
        )
        unit.compile(Phases.CANONICALIZATION)
        val colorClass = unit.ast.modules.single().classes.single { it.name == "Color" }

        val result = generator.generateHover(colorClass)

        assertTrue(result.isSuccess)
        val contents = result.getOrThrow().contents.right.value
        assertTrue(contents.contains("enum Color"), contents)
        assertFalse(contents.contains("extends Enum"), contents)
        assertTrue(contents.contains("Color RED"), contents)
        assertTrue(contents.contains("Color GREEN"), contents)
        assertTrue(contents.contains("label()"), contents)
        assertFalse(contents.contains("\$VALUES"), contents)
        assertFalse(contents.contains("MIN_VALUE"), contents)
        assertFalse(contents.contains("MAX_VALUE"), contents)
        assertFalse(contents.contains("next()"), contents)
        assertFalse(contents.contains("previous()"), contents)
        assertFalse(contents.contains("values()"), contents)
        assertFalse(contents.contains("valueOf("), contents)
        assertFalse(contents.contains("\$INIT"), contents)
    }

    @Test
    fun `generateHover for source annotation definition renders @interface without Annotation superinterface`() {
        val unit = CompilationUnit()
        unit.addSource("Marker.groovy", "@interface Marker { String value() default '' }")
        unit.compile(Phases.CANONICALIZATION)
        val markerClass = unit.ast.modules.single().classes.single { it.name == "Marker" }

        val result = generator.generateHover(markerClass)

        assertTrue(result.isSuccess)
        val contents = result.getOrThrow().contents.right.value
        assertTrue(contents.contains("public @interface Marker"), contents)
        assertFalse(contents.contains("implements Annotation"), contents)
        assertFalse(contents.contains("abstract interface"), contents)
    }

    @Test
    fun `generateHover for binary enum class renders constants without synthetic fields`() {
        val stateClass = ClassHelper.make(Thread.State::class.java)

        val result = generator.generateHover(stateClass)

        assertTrue(result.isSuccess)
        val contents = result.getOrThrow().contents.right.value
        assertTrue(contents.contains("enum State"), contents)
        assertFalse(contents.contains("extends Enum"), contents)
        assertTrue(contents.contains("State NEW"), contents)
        assertFalse(contents.contains("\$VALUES"), contents)
    }

    private companion object {
        const val CYCLE_TIMEOUT_SECONDS = 5L
    }
}
