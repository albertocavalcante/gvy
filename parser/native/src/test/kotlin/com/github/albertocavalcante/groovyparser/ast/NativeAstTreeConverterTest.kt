// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeAstTreeConverterTest {

    private val converter = NativeAstTreeConverter()
    private val parser = GroovyParserFacade()

    private fun parse(code: String, phase: Int = Phases.CANONICALIZATION): ModuleNode {
        val result = parser.parse(
            ParseRequest(
                uri = URI("file:///test.groovy"),
                content = code,
                compilePhase = phase,
            ),
        )
        return checkNotNull(result.ast) { "Failed to parse code" }
    }

    @Test
    fun `converts package, imports, and class hierarchy`() {
        val code = """
            package demo.pkg

            import java.util.List
            import java.util.*
            import static java.lang.Math.PI
            import static java.lang.Math.*

            abstract class Base {}
            interface Marker {}
            enum Color { RED }
            class Sample<T> extends Base implements Marker {}
        """.trimIndent()

        val tree = converter.convert(parse(code), code)
        assertEquals("node-1", tree.id)
        assertEquals("ModuleNode", tree.type)
        assertEquals("demo.pkg.", tree.properties["packageName"])
        assertEquals("4", tree.properties["classCount"])
        assertEquals("1", tree.properties["importCount"])

        val imports = tree.children.filter { it.type == "ImportNode" }
        assertTrue(imports.size >= 4)
        assertTrue(
            imports.any {
                it.properties["className"] == "java.util.List" && it.properties["isStatic"] == "false"
            },
        )
        assertTrue(imports.any { it.properties["fieldName"] == "PI" && it.properties["isStatic"] == "true" })

        val base = tree.children.single { it.type == "ClassNode" && it.properties["name"] == "demo.pkg.Base" }
        assertEquals("true", base.properties["isAbstract"])
        assertEquals("false", base.properties["isInterface"])
        assertEquals("false", base.properties["isEnum"])
        assertEquals("false", base.properties["isScript"])

        val marker = tree.children.single { it.type == "ClassNode" && it.properties["name"] == "demo.pkg.Marker" }
        assertEquals("true", marker.properties["isInterface"])

        val color = tree.children.single { it.type == "ClassNode" && it.properties["name"] == "demo.pkg.Color" }
        assertEquals("true", color.properties["isEnum"])

        val sample = tree.children.single { it.type == "ClassNode" && it.properties["name"] == "demo.pkg.Sample" }
        assertEquals("demo.pkg.Base", sample.properties["superClass"])
        assertTrue(sample.properties["interfaces"].orEmpty().contains("demo.pkg.Marker"))
        assertEquals("public", sample.properties["visibility"])
        assertEquals(NativeAstSymbolInfo("CLASS", "FILE", "PUBLIC"), sample.symbolInfo)
        assertEquals(NativeAstTypeInfo("demo.pkg.Sample", false, listOf("T")), sample.typeInfo)
        assertNotNull(sample.range)
    }

    @Test
    fun `converts fields and properties with distinct visibility and generics`() {
        val code = """
            import java.util.List

            class Sample {
                public static final int CONSTANT = 42
                private volatile String secret
                List<String> items
                String title
            }
        """.trimIndent()

        val tree = converter.convert(parse(code), code)
        val sample = tree.children.single { it.type == "ClassNode" && it.properties["name"] == "Sample" }

        val constant = sample.children.single { it.type == "FieldNode" && it.properties["name"] == "CONSTANT" }
        assertEquals("true", constant.properties["isStatic"])
        assertEquals("true", constant.properties["isFinal"])
        assertEquals("false", constant.properties["isVolatile"])
        assertEquals("public", constant.properties["visibility"])
        assertEquals(NativeAstSymbolInfo("FIELD", "CLASS", "PUBLIC"), constant.symbolInfo)
        assertEquals("int", constant.typeInfo?.resolvedType)

        val secret = sample.children.single { it.type == "FieldNode" && it.properties["name"] == "secret" }
        assertEquals("true", secret.properties["isVolatile"])
        assertEquals("private", secret.properties["visibility"])
        assertEquals(NativeAstSymbolInfo("FIELD", "CLASS", "PRIVATE"), secret.symbolInfo)

        val itemsField = sample.children.single { it.type == "FieldNode" && it.properties["name"] == "items" }
        assertEquals(listOf("String"), itemsField.typeInfo?.typeParameters)

        val titleProp = sample.children.single { it.type == "PropertyNode" && it.properties["name"] == "title" }
        assertEquals("false", titleProp.properties["isStatic"])
        assertEquals(NativeAstSymbolInfo("PROPERTY", "CLASS", "PUBLIC"), titleProp.symbolInfo)
        assertEquals("java.lang.String", titleProp.typeInfo?.resolvedType)

        val titleBackingField = sample.children.single { it.type == "FieldNode" && it.properties["name"] == "title" }
        assertEquals(NativeAstSymbolInfo("FIELD", "CLASS", "PRIVATE"), titleBackingField.symbolInfo)
    }

    @Test
    fun `converts constructors, methods, and parameters`() {
        val code = """
            import java.util.List

            class Sample {
                String title

                Sample(String title = "default") {
                    this.title = title
                }

                protected List<String> compute(String prefix, int count = 1) {
                    return []
                }

                static void reset() {}
            }
        """.trimIndent()

        val tree = converter.convert(parse(code), code)
        val sample = tree.children.single { it.type == "ClassNode" && it.properties["name"] == "Sample" }

        val compute = sample.children.single {
            it.type == "MethodNode" && it.properties["name"] == "compute" && it.properties["parameterCount"] == "2"
        }
        assertEquals("protected", compute.properties["visibility"])
        assertEquals("false", compute.properties["isVoidMethod"])
        assertEquals(NativeAstSymbolInfo("METHOD", "CLASS", "PROTECTED"), compute.symbolInfo)
        assertEquals(NativeAstTypeInfo("java.util.List", false, listOf("String")), compute.typeInfo)

        val params = compute.children.filter { it.type == "Parameter" }
        assertEquals(2, params.size)
        val prefixParam = params.single { it.properties["name"] == "prefix" }
        assertEquals("false", prefixParam.properties["hasInitialExpression"])
        assertEquals(NativeAstSymbolInfo("PARAMETER", "METHOD", "PACKAGE_PRIVATE"), prefixParam.symbolInfo)
        assertEquals(NativeAstTypeInfo("java.lang.String", false, emptyList()), prefixParam.typeInfo)

        val countParam = params.single { it.properties["name"] == "count" }
        assertEquals("true", countParam.properties["hasInitialExpression"])

        val reset = sample.children.single { it.type == "MethodNode" && it.properties["name"] == "reset" }
        assertEquals("true", reset.properties["isStatic"])
        assertEquals("true", reset.properties["isVoidMethod"])

        assertTrue(sample.children.any { it.type == "ConstructorNode" })
    }

    @Test
    fun `handles scripts and assigns sequential unique node IDs`() {
        val code = "println 'hello'\n"
        val tree = converter.convert(parse(code), code)

        val ids = mutableListOf<String>()
        fun walk(node: NativeAstNode) {
            ids += node.id
            node.children.forEach(::walk)
        }
        walk(tree)

        assertEquals((1..ids.size).map { "node-$it" }, ids)
        val scriptClass = tree.children.single { it.type == "ClassNode" }
        assertEquals("true", scriptClass.properties["isScript"])
        assertNull(tree.symbolInfo)
        assertNull(tree.typeInfo)
    }

    @Test
    fun `handles package-private visibility`() {
        val cls = ClassNode("PkgClass", 0, ClassHelper.OBJECT_TYPE)
        val field = FieldNode("pkgField", 0, ClassHelper.STRING_TYPE, cls, null)
        cls.addField(field)
        val module = ModuleNode(null as SourceUnit?).apply { addClass(cls) }

        val tree = converter.convert(module)
        val classNode = tree.children.single { it.type == "ClassNode" }
        assertEquals("package-private", classNode.properties["visibility"])
        assertEquals("PACKAGE_PRIVATE", classNode.symbolInfo?.visibility)
        assertNull(classNode.properties["superClass"])

        val fieldNode = classNode.children.single { it.type == "FieldNode" }
        assertEquals("package-private", fieldNode.properties["visibility"])
        assertEquals("PACKAGE_PRIVATE", fieldNode.symbolInfo?.visibility)
    }

    @Test
    fun `conversion without source makes all ranges unavailable`() {
        val ast = parse("class Example { String name }")
        val withoutDefault = converter.convert(ast)
        val withNull = converter.convert(ast, null)
        val javaMethod = NativeAstTreeConverter::class.java.getMethod("convert", ModuleNode::class.java)

        assertEquals(withoutDefault, withNull)
        assertEquals(withoutDefault, javaMethod.invoke(converter, ast))
        assertNull(withoutDefault.children.single { it.properties["name"] == "Example" }.range)
    }

    @Test
    fun `supplementary characters invalidate ambiguous ranges but preserve safe source slices`() {
        val source = "class Example { String before; String emoji = '😀'; String after }\r\n" +
            "class Later {\r\n    String safe\r\n}"
        val tree = converter.convert(parse(source), source)
        val example = tree.children.single { it.type == "ClassNode" && it.properties["name"] == "Example" }
        val later = tree.children.single { it.type == "ClassNode" && it.properties["name"] == "Later" }

        fun field(node: NativeAstNode, name: String) =
            node.children.single { it.type == "FieldNode" && it.properties["name"] == name }

        fun slice(node: NativeAstNode): String {
            val range = assertNotNull(node.range)
            val line = source.split("\r\n")[range.startLine - 1]
            assertEquals(range.startLine, range.endLine)
            return line.substring(range.startColumn - 1, range.endColumn - 1)
        }

        assertEquals("String before", slice(field(example, "before")))
        assertNull(field(example, "emoji").range)
        assertNull(field(example, "after").range)
        assertNull(example.range)
        assertEquals("String safe", slice(field(later, "safe")))
    }

    @Test
    fun `GroovyRangeGuard accepts only valid positions before the first surrogate on each line`() {
        val guard = GroovyRangeGuard("abc😀z\r\nsafe\n")
        val safe = NativeAstRange(1, 1, 1, 3)
        assertEquals(safe, guard.validRange(safe))
        assertNull(guard.validRange(NativeAstRange(1, 1, 1, 4)))
        assertNull(guard.validRange(NativeAstRange(1, 5, 1, 6)))

        val later = NativeAstRange(2, 1, 2, 5)
        assertEquals(later, guard.validRange(later))
        val spanning = NativeAstRange(1, 1, 2, 5)
        assertEquals(spanning, guard.validRange(spanning))

        assertNull(guard.validRange(NativeAstRange(2, 1, 2, 6)))
        assertNull(guard.validRange(NativeAstRange(1, 1, 4, 1)))
        assertNull(guard.validRange(NativeAstRange(2, 3, 2, 2)))
        assertNull(guard.validRange(NativeAstRange(2, 1, 1, 1)))
        assertNull(guard.validRange(NativeAstRange(0, 1, 1, 1)))
        assertNull(guard.validRange(NativeAstRange(1, 0, 1, 1)))
    }

    @Test
    fun `concurrent conversions keep node IDs unique within each tree`() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val blockedClass = object : ClassNode("Blocked", 0, ClassHelper.OBJECT_TYPE) {
            override fun getFields(): MutableList<FieldNode> {
                entered.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                return mutableListOf(FieldNode("value", 0, ClassHelper.OBJECT_TYPE, this, null))
            }
        }
        val first = object : ModuleNode(null as SourceUnit?) {
            override fun getClasses(): MutableList<ClassNode> = mutableListOf(blockedClass)
        }
        val empty = object : ModuleNode(null as SourceUnit?) {
            override fun getClasses(): MutableList<ClassNode> = mutableListOf()
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<NativeAstNode> { converter.convert(first) }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            converter.convert(empty)
            resume.countDown()
            val tree = future.get(10, TimeUnit.SECONDS)
            val ids = listOf(tree.id, tree.children.single().id, tree.children.single().children.single().id)
            assertEquals(listOf("node-1", "node-2", "node-3"), ids)
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }
}
