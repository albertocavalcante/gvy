// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderProfile
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderer
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.mockk.every
import io.mockk.mockk
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotationNode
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
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.syntax.Token
import org.eclipse.lsp4j.MarkupKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Modifier
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HoverContentGeneratorTest {

    private lateinit var semantics: GroovySemantics
    private lateinit var generator: HoverContentGenerator

    @BeforeEach
    fun setup() {
        semantics = mockk()
        generator = HoverContentGenerator(semantics)
    }

    private fun renderMarkdown(node: ASTNode, moduleNode: ModuleNode? = null, sourceText: String? = null): String {
        val model = assertNotNull(generator.generateHoverModel(node, moduleNode, sourceText = sourceText))
        val hover = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN)
        assertEquals(MarkupKind.MARKDOWN, hover.contents.right.kind)
        return hover.contents.right.value
    }

    @Test
    fun `generateHoverModel for typed VariableExpression returns calm code card without Band 1`() {
        val varExpr = VariableExpression("testVar", ClassHelper.STRING_TYPE)

        val contents = renderMarkdown(varExpr)

        assertEquals("```groovy\nString testVar\n```", contents)
    }

    @Test
    fun `generateHoverModel for MethodNode omits default public and shows declaring owner`() {
        val owner = ClassNode("com.example.Math", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val methodNode = MethodNode(
            "testMethod",
            Modifier.PUBLIC or Modifier.STATIC,
            ClassHelper.int_TYPE,
            arrayOf(Parameter(ClassHelper.STRING_TYPE, "arg1")),
            null,
            null,
        ).apply { declaringClass = owner }

        val contents = renderMarkdown(methodNode)

        assertEquals("com.example.Math\n\n```groovy\nstatic int testMethod(String arg1)\n```", contents)
        assertFalse(contents.contains("### Method"), contents)
        assertFalse(contents.contains("**Return Type**"), contents)
    }

    @Test
    fun `a constructor declaration is a constructor card without public or return type`() {
        val constructor = ConstructorNode(
            Modifier.PUBLIC,
            arrayOf(Parameter(ClassHelper.STRING_TYPE, "name")),
            ClassNode.EMPTY_ARRAY,
            null,
        ).apply { declaringClass = ClassNode("demo.Dog", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE) }

        val model = assertNotNull(generator.generateHoverModel(constructor))
        val contents = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value

        assertEquals(HoverSymbolKind.CONSTRUCTOR, model.kind)
        assertEquals("demo.Dog\n\n```groovy\nDog(String name)\n```", contents)
    }

    @Test
    fun `generateHoverModel for ClassNode shows package provenance, signature, and concise member summary`() {
        val classNode = ClassNode("com.test.MyClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        classNode.addField("myField", Modifier.PRIVATE, ClassHelper.STRING_TYPE, null)
        classNode.addMethod("myMethod", Modifier.PUBLIC, ClassHelper.VOID_TYPE, arrayOf<Parameter>(), null, null)

        val contents = renderMarkdown(classNode)

        assertEquals("com.test\n\n```groovy\nclass MyClass\n```\n\n*1 method · 1 field*", contents)
        assertFalse(contents.contains("### Class"), contents)
        assertFalse(contents.contains("- myMethod()"), contents)
        assertFalse(contents.contains("---"), contents)
    }

    @Test
    fun `class reference shows the referenced class package and signature without AST details`() {
        val classNode = ClassNode("demo.money.Money", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val expression = ClassExpression(classNode)

        val contents = renderMarkdown(expression)

        assertEquals("demo.money\n\n```groovy\nclass Money\n```", contents)
        assertFalse(contents.contains("ClassExpression@"), contents)
        assertFalse(contents.contains("AST Node"), contents)
    }

    @Test
    fun `JDK nested class reference uses a stable class card`() {
        val expression = ClassExpression(ClassHelper.make("java.util.Map\$Entry"))

        val contents = renderMarkdown(expression)

        assertTrue(contents.contains("java.util"), contents)
        assertTrue(contents.contains("Entry"), contents)
        assertFalse(contents.contains("ClassExpression@"), contents)
    }

    @Test
    fun `unsupported node fallback never exposes object identity and returns null for blank or unimplemented text`() {
        val withText = object : ASTNode() {
            override fun getText(): String = "receiver?.value"
            override fun toString(): String = "ASTNode@a683702"
        }
        val contents = renderMarkdown(withText)
        assertEquals("```groovy\nreceiver?.value\n```", contents)
        assertFalse(contents.contains("ASTNode@"), contents)

        val unimplemented = object : ASTNode() {
            override fun getText(): String = "<not implemented yet for class: Foo>"
        }
        assertNull(generator.generateHoverModel(unimplemented))

        val blank = object : ASTNode() {
            override fun getText(): String = "   "
        }
        assertNull(generator.generateHoverModel(blank))
    }

    @Test
    fun `safe navigation and spread tags are reported only where the source uses them`() {
        val plain = PropertyExpression(VariableExpression("config"), "value")
        val safe = PropertyExpression(VariableExpression("config"), ConstantExpression("value"), true)
        val spread = PropertyExpression(VariableExpression("dogs"), ConstantExpression("name"), true).apply {
            isSpreadSafe = true
        }

        val plainHover = renderMarkdown(plain)
        val safeHover = renderMarkdown(safe)
        val spreadHover = renderMarkdown(spread)

        assertEquals("dynamic\n\n```groovy\ndef value\n```", plainHover)
        assertEquals("dynamic · safe (?.)\n\n```groovy\ndef value\n```", safeHover)
        assertEquals("dynamic · spread (\\*.)\n\n```groovy\ndef name\n```", spreadHover)
        assertFalse(spreadHover.contains("safe (?.)"), spreadHover)
    }

    @Test
    fun `displayArgument echoes property access with the operator and receiver the source wrote`() {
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
        val constant = PropertyExpression(ClassExpression(ClassHelper.make("demo.Dog")), "COUNT")

        assertEquals("dogs*.name", spread.displayArgument())
        assertEquals("dog.@name", attribute.displayArgument())
        assertEquals("dog?.@name", safeAttribute.displayArgument())
        assertEquals("dog.'my-prop'", quoted.displayArgument())
        assertEquals("find('Rex').name", onCall.displayArgument())
        assertEquals("Dog.COUNT", constant.displayArgument())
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

        val contents = renderMarkdown(expression)

        assertEquals("dynamic\n\n```groovy\ndef value\n```", contents)
        assertFalse(contents.contains("Object"), contents)
    }

    @Test
    fun `resolved property displays its actual type`() {
        val expression = PropertyExpression(VariableExpression("config"), "value").apply {
            type = ClassHelper.STRING_TYPE
        }

        val contents = renderMarkdown(expression)

        assertEquals("```groovy\nString value\n```", contents)
    }

    @Test
    fun `domain class named Object remains visible as a property type`() {
        val expression = PropertyExpression(VariableExpression("config"), "value").apply {
            type = ClassNode("demo.Object", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        }

        val contents = renderMarkdown(expression)

        assertEquals("```groovy\nObject value\n```", contents)
    }

    @Test
    fun `generateHoverModel handles unresolved dynamic variable with calm two-line card`() {
        val varExpr = VariableExpression("unknownVar")
        val moduleNode = mockk<ModuleNode>(relaxed = true)

        every { semantics.resolveType(any(), moduleNode) } returns SemanticType.Unknown("unknown")

        val contents = renderMarkdown(varExpr, moduleNode)

        assertEquals("local · dynamic\n\n```groovy\ndef unknownVar\n```", contents)
    }

    @Test
    fun `non-declarable partial types stay in semantic notes instead of Groovy snippets`() {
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
            SemanticType.Array(unknown) to "unresolved[]",
            SemanticType.Known("java.util.List", listOf(unknown)) to "List<unresolved>",
            SemanticType.Union(setOf(text, unknown)) to "String | unresolved",
            SemanticType.Null to "null",
        )
        for ((type, expected) in cases) {
            every { semantics.resolveType(any(), moduleNode) } returns type
            for (node in listOf(variable, declaration)) {
                val contents = renderMarkdown(node, moduleNode)
                assertTrue(contents.contains("```groovy\ndef item\n```"), contents)
                assertTrue(contents.contains("**Inferred:** `$expected`"), contents)
                assertFalse(contents.contains("internal diagnostic"), contents)
            }
        }
    }

    @Test
    fun `generateHoverModel for DeclarationExpression returns LOCAL_VARIABLE card`() {
        val varExpr = VariableExpression("myVar", ClassHelper.int_TYPE)
        val declExpr = DeclarationExpression(
            varExpr,
            Token.newSymbol("=", -1, -1),
            ConstantExpression(42),
        )

        val model = assertNotNull(generator.generateHoverModel(declExpr))
        val contents = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value

        assertEquals(HoverSymbolKind.LOCAL_VARIABLE, model.kind)
        assertEquals("```groovy\nint myVar\n```", contents)
        assertFalse(contents.contains("### Variable Declaration"), contents)
    }

    @Test
    fun `generateHoverModel for BinaryExpression returns OPERATOR card`() {
        val left = VariableExpression("a", ClassHelper.int_TYPE)
        val right = VariableExpression("b", ClassHelper.int_TYPE)
        val binaryExpr = BinaryExpression(
            left,
            Token.newSymbol("+", -1, -1),
            right,
        )

        val model = assertNotNull(generator.generateHoverModel(binaryExpr))
        val contents = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value

        assertEquals(HoverSymbolKind.OPERATOR, model.kind)
        assertEquals("operator\n\n```groovy\nint + int\n```", contents)
    }

    @Test
    fun `generateHoverModel for ImportNode returns package provenance and formatted import`() {
        val importNode = ImportNode(ClassHelper.make("java.util.List"), "List")

        val contents = renderMarkdown(importNode)

        assertEquals("java.util\n\n```groovy\nimport java.util.List\n```", contents)
        assertFalse(contents.contains("### Import"), contents)
    }

    @Test
    fun `generateHoverModel for package star import displays package and star import tag`() {
        val contents = renderMarkdown(ImportNode("groovy.transform."))

        assertEquals("groovy.transform · star import\n\n```groovy\nimport groovy.transform.*\n```", contents)
    }

    @Test
    fun `generateHoverModel for static star import displays static and star import tags`() {
        val contents = renderMarkdown(ImportNode(ClassHelper.make("java.lang.Math")))

        assertEquals(
            "java.lang · static import · star import\n\n```groovy\nimport static java.lang.Math.*\n```",
            contents,
        )
    }

    @Test
    fun `generateHoverModel for PropertyNode shows declaring owner and property signature`() {
        val classNode = ClassNode("TestClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val fieldNode = FieldNode("myProperty", Modifier.PRIVATE, ClassHelper.STRING_TYPE, classNode, null)
        val propertyNode = PropertyNode(fieldNode, Modifier.PUBLIC, BlockStatement(), null).apply {
            declaringClass = classNode
        }

        val contents = renderMarkdown(propertyNode)

        assertEquals("TestClass\n\n```groovy\nString myProperty\n```", contents)
        assertFalse(contents.contains("### Property"), contents)
    }

    @Test
    fun `generateHoverModel for FieldNode shows declaring owner and field signature with initial value`() {
        val classNode = ClassNode("TestClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val fieldNode = FieldNode(
            "myField",
            Modifier.PRIVATE or Modifier.STATIC,
            ClassHelper.STRING_TYPE,
            classNode,
            ConstantExpression("default"),
        )

        val contents = renderMarkdown(fieldNode)

        assertEquals("TestClass\n\n```groovy\nprivate static String myField = 'default'\n```", contents)
        assertFalse(contents.contains("### Field"), contents)
    }

    @Test
    fun `static type hover does not invoke semantic resolution`() {
        val varExpr = VariableExpression("testVar", ClassHelper.STRING_TYPE)

        val model = generator.generateHoverModel(varExpr)

        assertNotNull(model)
        assertEquals("String testVar", model.signature.code)
    }

    @Test
    fun `generateHoverModel propagates resolveType exception for dynamic variables`() {
        val varExpr = VariableExpression("testVar", ClassHelper.OBJECT_TYPE)
        val moduleNode = mockk<ModuleNode>(relaxed = true)

        every { semantics.resolveType(any(), any()) } throws RuntimeException("Resolution failed")

        val exception = assertThrows<RuntimeException> {
            generator.generateHoverModel(varExpr, moduleNode)
        }
        assertEquals("Resolution failed", exception.message)
    }

    @Test
    fun `generateHoverModel for ClosureExpression handles null, empty, and explicit parameters`() {
        val explicitZeroParams = ClosureExpression(null, BlockStatement())
        assertEquals("closure\n\n```groovy\n{ -> ... }\n```", renderMarkdown(explicitZeroParams))

        val implicitIt = ClosureExpression(arrayOf(), BlockStatement())
        assertEquals("closure\n\n```groovy\n{ it -> ... }\n```", renderMarkdown(implicitIt))

        val explicit = ClosureExpression(
            arrayOf(Parameter(ClassHelper.STRING_TYPE, "name"), Parameter(ClassHelper.int_TYPE, "age")),
            BlockStatement(),
        )
        assertEquals("closure\n\n```groovy\n{ String name, int age -> ... }\n```", renderMarkdown(explicit))
    }

    @Test
    fun `generateHoverModel for parsed closures distinguishes explicit zero-arg and implicit it`() {
        val unit = CompilationUnit()
        unit.addSource(
            "Closures.groovy",
            """
            class Closures {
                def zeroArg = { -> 1 }
                def implicitIt = { it + 1 }
            }
            """.trimIndent(),
        )
        unit.compile(Phases.CONVERSION)
        val cls = unit.ast.modules.first().classes.first { it.name == "Closures" }
        val zeroArgClosure = cls.getField("zeroArg").initialExpression as ClosureExpression
        val implicitItClosure = cls.getField("implicitIt").initialExpression as ClosureExpression

        assertEquals("closure\n\n```groovy\n{ -> ... }\n```", renderMarkdown(zeroArgClosure))
        assertEquals("closure\n\n```groovy\n{ it -> ... }\n```", renderMarkdown(implicitItClosure))
    }

    @Test
    fun `plain list, map, and constant literals return null`() {
        assertNull(generator.generateHoverModel(ListExpression(listOf(ConstantExpression(1)))))
        assertNull(generator.generateHoverModel(MapExpression()))
        assertNull(generator.generateHoverModel(ConstantExpression("hello")))
        assertNull(generator.generateHoverModel(ConstantExpression(42)))
    }

    @Test
    fun `generateHoverModel for source enum summarizes visible members and omits compiler-generated members`() {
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

        val model = assertNotNull(generator.generateHoverModel(colorClass))
        val contents = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value

        assertEquals(HoverSymbolKind.ENUM, model.kind)
        assertEquals("```groovy\nenum Color\n```\n\n*1 method · 2 fields*", contents)
        assertFalse(contents.contains("extends Enum"), contents)
        assertFalse(contents.contains("\$VALUES"), contents)
    }

    @Test
    fun `generateHoverModel for source annotation definition renders @interface without public or Annotation`() {
        val unit = CompilationUnit()
        unit.addSource("Marker.groovy", "@interface Marker { String value() default '' }")
        unit.compile(Phases.CANONICALIZATION)
        val markerClass = unit.ast.modules.single().classes.single { it.name == "Marker" }

        val model = assertNotNull(generator.generateHoverModel(markerClass))
        val contents = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value

        assertEquals(HoverSymbolKind.ANNOTATION_TYPE, model.kind)
        assertTrue(contents.contains("```groovy\n@interface Marker\n```"), contents)
        assertFalse(contents.contains("public @interface"), contents)
        assertFalse(contents.contains("implements Annotation"), contents)
        assertFalse(contents.contains("abstract interface"), contents)
    }

    @Test
    fun `generateHoverModel for binary enum class renders enum kind without extends Enum`() {
        val stateClass = ClassHelper.make(Thread.State::class.java)

        val model = assertNotNull(generator.generateHoverModel(stateClass))
        val contents = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value

        assertEquals(HoverSymbolKind.ENUM, model.kind)
        assertTrue(contents.contains("java.lang"), contents)
        assertTrue(contents.contains("enum State"), contents)
        assertFalse(contents.contains("extends Enum"), contents)
        assertFalse(contents.contains("\$VALUES"), contents)
    }

    @Test
    fun `generateHoverModel for AnnotationNode quotes String member values`() {
        val annotation = AnnotationNode(ClassHelper.make("java.lang.SuppressWarnings")).apply {
            addMember("value", ConstantExpression("unused"))
        }

        val contents = renderMarkdown(annotation)

        assertTrue(
            contents.startsWith("java.lang · annotation\n\n```groovy\n@SuppressWarnings(value = 'unused')\n```"),
            "Expected quoted String annotation value header, got:\n$contents",
        )
        assertTrue(contents.contains("**Target:**"), "Expected @Target metadata, got:\n$contents")
        assertTrue(contents.contains("**Retention:** `SOURCE`"), "Expected @Retention metadata, got:\n$contents")
    }

    private companion object {
        const val CYCLE_TIMEOUT_SECONDS = 5L
    }
}
