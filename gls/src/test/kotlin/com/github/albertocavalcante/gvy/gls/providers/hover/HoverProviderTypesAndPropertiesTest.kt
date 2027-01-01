// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tests for HoverProvider covering receivers, property declarations, static fields, enums, primitives, and generics.
 */
class HoverProviderTypesAndPropertiesTest {

    private val compilationService = GroovyCompilationService()
    private val documentProvider = DocumentProvider()

    private val semantics = GroovySemantics(
        compilationService.classpathService.getTypeLookup(),
    )
    private val contentGenerator =
        HoverContentGenerator(semantics)
    private val hoverProvider = HoverProvider(compilationService, documentProvider, contentGenerator)

    /**
     * Hovering the name of a call on the implicit `this` shows that call, like the explicit `this.foo()`.
     * Before, the name resolved to the implicit receiver and the hover read `def this`.
     */
    @Test
    fun `hover on an implicit-this call name shows the method call`(): Unit = runTest {
        val script = hoverValue("implicit-script", "def foo(int x) { x }\nfoo(1)\n", Position(1, 1))
        val method = hoverValue(
            "implicit-method",
            "class A {\n  String bar(String s) { s }\n  def run() {\n    bar('x')\n  }\n}\n",
            Position(3, 5),
        )

        assertMethodCallHover(script, "foo")
        assertMethodCallHover(method, "bar")
    }

    /** Guard: the explicit receiver form was already the method-call hover and must stay so. */
    @Test
    fun `hover on an explicit this call name is unchanged`(): Unit = runTest {
        val explicit = hoverValue("explicit-this", "def foo(int x) { x }\nthis.foo(1)\n", Position(1, 6))

        assertMethodCallHover(explicit, "foo")
        assertTrue(explicit!!.contains("this.foo(1)"), explicit)
    }

    @Test
    fun `a declared type is shown even when the initialiser cannot be typed`(): Unit = runTest {
        val code = """
            enum Color { RED, GREEN }
            class Lib { int count() { 1 } }
            class Use {
                void run(Object o, Lib lib) {
                    Color c = Color.RED
                    Lib[] arr = [lib] as Lib[]
                    Lib casted = (Lib) o
                    int before = lib.count()
                    def inferred = lib
                }
            }
        """.trimIndent()
        suspend fun declaration(line: Int, column: Int) = hoverValue(
            "DeclaredTypes",
            code,
            Position(line, column),
        ).orEmpty().substringAfter("```groovy\n").substringBefore("\n```")

        assertEquals("Color c", declaration(4, 14))
        assertEquals("Lib[] arr", declaration(5, 14))
        assertEquals("Lib casted", declaration(6, 12))
        assertEquals("int before", declaration(7, 12))
        assertEquals("Lib inferred", declaration(8, 12))
    }

    @Test
    fun `the inferred type row keeps what the initialiser adds to the declared type`(): Unit = runTest {
        val code = """
            class Animal {}
            class Dog extends Animal {}
            enum Color { RED }
            class Use {
                void run(dynamic) {
                    Object o = "s"
                    Animal a = new Dog()
                    Color c = Color.RED
                    Dog none = null
                    Dog later = dynamic
                }
            }
        """.trimIndent()
        suspend fun hover(name: String): String {
            val line = code.lines().indexOfFirst { " $name = " in it }
            return hoverValue(
                "InferredRow",
                code,
                Position(line, code.lines()[line].indexOf(" $name = ") + 1),
            ).orEmpty()
        }
        fun String.declarationAndRow() = substringAfter("```groovy\n").substringBefore("\n```") to
            substringAfter("**Inferred Type**: ").substringBefore("\n")

        assertEquals("Object o" to "String", hover("o").declarationAndRow())
        assertEquals("Animal a" to "Dog", hover("a").declarationAndRow())
        assertEquals("Color c" to "Color", hover("c").declarationAndRow(), "an initialiser that cannot be typed")
        assertEquals("Dog none" to "Dog", hover("none").declarationAndRow(), "a null initialiser")
        assertEquals("Dog later" to "Dog", hover("later").declarationAndRow(), "a dynamic initialiser")
    }

    @Test
    fun `property access shows the property's declaration and documentation`(): Unit = runTest {
        val code = """
            class Animal {
                /** The display name. */
                String name
                static final int MAX = 10
                protected int legs = 4
            }
            class Dog extends Animal {}
            class Use {
                /** About the method. */
                String run(Animal pet, Dog dog, other) {
                    def limit = Animal.MAX
                    def inherited = dog.name
                    def count = pet.legs
                    /** About the statement. */
                    def unknown = other.name
                    def onClass = Animal.name
                    return pet.name
                }
            }
        """.trimIndent()
        suspend fun hover(access: String): String {
            val line = code.lines().indexOfFirst { access in it }
            val column = code.lines()[line].indexOf(access) + access.indexOf('.') + 1
            return hoverValue("PropertyDeclaration", code, Position(line, column)).orEmpty()
        }
        fun String.declaration() = if (startsWith("```groovy\n")) firstBlock() else ""

        assertEquals("String name", hover("return pet.name").declaration())
        assertTrue(hover("return pet.name").contains("```\n\nThe display name.\n\n---\n\n### Property Access"))
        assertEquals("static final int MAX", hover("Animal.MAX").declaration())
        assertEquals("String name", hover("dog.name").declaration(), "inherited property, not its private field")
        assertEquals("protected int legs", hover("pet.legs").declaration(), "a field shows its modifiers")
        assertEquals("", hover("other.name").declaration(), "unknown receiver")
        assertFalse(hover("other.name").contains("About the"), hover("other.name"))
        assertEquals("", hover("Animal.name").declaration(), "an instance property is not read from the class")
    }

    private val leadCode = """
        enum Color { RED, GREEN }
        abstract class Animal {
            /** The display name. */
            String name
            static final int MAX = 10
            String label() { return this.name }
        }
        class Dog extends Animal { }
        class Use {
            void run(Dog dog, def other) {
                println dog.name
                println Animal.MAX
                println Color.RED
                println other.name
            }
        }
    """.trimIndent()

    private suspend fun leadHover(access: String): String {
        val line = leadCode.lines().indexOfFirst { access in it }
        val column = leadCode.lines()[line].indexOf(access) + access.indexOf('.') + 1
        return hoverValue("PropertyLeads", leadCode, Position(line, column)).orEmpty()
    }

    private fun String.firstBlock() = substringAfter("```groovy\n").substringBefore("\n```")

    @Test
    fun `a typed property access leads with its declaration, then documentation, then the syntax`(): Unit = runTest {
        val named = leadHover("dog.name")
        assertEquals("String name", named.firstBlock(), named)
        assertTrue(named.indexOf("The display name.") in 0 until named.indexOf("Property Access"), named)
        assertTrue(named.contains("\n\n---\n\n### Property Access"), named)
        assertFalse(named.contains("**Declaration**"), named)
    }

    @Test
    fun `a static field access leads with its declaration`(): Unit = runTest {
        val hover = leadHover("Animal.MAX")
        assertEquals("static final int MAX", hover.firstBlock(), hover)
    }

    @Test
    fun `an enum constant access leads with its declaration without modifiers`(): Unit = runTest {
        val hover = leadHover("Color.RED")
        assertEquals("Color RED", hover.firstBlock(), hover)
    }

    @Test
    fun `a property read through this leads with its declaration and names the enclosing class`(): Unit = runTest {
        val hover = leadHover("this.name")
        assertEquals("String name", hover.firstBlock(), hover)
        assertTrue(hover.indexOf("The display name.") in 0 until hover.indexOf("Property Access"), hover)
        assertTrue("**Object Type**: Animal" in hover && "**Object Type**: def" !in hover, hover)
    }

    private suspend fun hoverAt(name: String, code: String, line: Int, marker: String): String {
        val column = code.lines()[line].indexOf(marker) + marker.indexOf('.') + 1
        return hoverValue(name, code, Position(line, column)).orEmpty()
    }

    @Test
    fun `this means the class it is written in when classes share a line`(): Unit = runTest {
        val code = "class A { String y }; class B { String y; String f() { return this.y } }"
        val hover = hoverAt("SameLine", code, 0, "this.y")
        assertEquals("String y", hover.firstBlock(), hover)
        assertTrue("**Object Type**: B" in hover, hover)
    }

    @Test
    fun `this in an inner class names the inner class`(): Unit = runTest {
        val code = "class O { String x\n  class I { String x; String g() { return this.x } } }"
        val hover = hoverAt("InnerThis", code, 1, "this.x")
        assertTrue("**Object Type**: O.I" in hover, hover)
    }

    @Test
    fun `this in an anonymous class does not name a generated class`(): Unit = runTest {
        val code = "class Outer {\n  void run() { new Runnable() { void run() { println this.foo } } }\n}"
        val hover = hoverAt("AnonThis", code, 1, "this.foo")
        assertFalse(hover.contains("$"), hover)
        assertFalse("**Object Type**: Outer" in hover, hover)
    }

    @Test
    fun `an unresolved property access keeps the syntax card first`(): Unit = runTest {
        val hover = leadHover("other.name")
        assertTrue(hover.startsWith("### Property Access"), hover)
        assertFalse(hover.contains("Declaration"), hover)
        assertFalse("**Object Type**: Dog" in hover, hover)
    }

    @Test
    fun `a def variable takes the type of a cast, a coercion or same-typed ternary branches`(): Unit = runTest {
        val code = """
            class Lib {}
            class Use {
                void run(Object o, boolean flag, Lib first) {
                    def coerced = o as Lib
                    def cast = (Lib) o
                    def chosen = flag ? first : new Lib()
                    def listed = [first] as Lib[]
                    def fallback = first ?: new Lib()
                    def nullable = flag ? null : first
                    def number = o as int
                    def unknown = flag ? missing() : first
                }
            }
        """.trimIndent()
        suspend fun declaration(name: String): String {
            val line = code.lines().indexOfFirst { "def $name = " in it }
            val column = code.lines()[line].indexOf(name)
            return hoverValue("InferredCasts", code, Position(line, column)).orEmpty()
                .substringAfter("```groovy\n").substringBefore("\n```")
        }

        assertEquals("Lib coerced", declaration("coerced"))
        assertEquals("Lib cast", declaration("cast"))
        assertEquals("Lib chosen", declaration("chosen"))
        assertEquals("Lib[] listed", declaration("listed"))
        assertEquals("Lib fallback", declaration("fallback"), "Elvis")
        assertEquals("Lib nullable", declaration("nullable"), "a null branch adds nothing")
        assertEquals("int number", declaration("number"), "a primitive coercion")
        assertEquals("def unknown", declaration("unknown"), "a branch that cannot be typed is not Object")
    }

    @Test
    fun `a use of a primitive variable shows the primitive type it was declared with`(): Unit = runTest {
        val code = """
            class Use {
                long total
                int run(int step, boolean flag) {
                    int before = 1
                    double ratio = 0.5d
                    Integer boxed = 2
                    def count = 3
                    println(before + ratio + boxed + count)
                    def later = { before * 2 }
                    return step + (flag ? 1 : 0) + total
                }
            }
        """.trimIndent()
        suspend fun use(name: String, marker: String = name): String {
            val line = code.lines().indexOfLast { marker in it }
            val column = code.lines()[line].lastIndexOf(name)
            return hoverValue("PrimitiveUses", code, Position(line, column + 1)).orEmpty()
                .substringAfter("```groovy\n").substringBefore("\n```")
        }

        assertEquals("int before", use("before", "println"))
        assertEquals("int before", use("before", "later"), "captured by a closure")
        assertEquals("double ratio", use("ratio"))
        assertEquals("Integer boxed", use("boxed"), "a boxed declaration stays boxed")
        val operator = code.lines()[7].indexOf("+")
        val operands = hoverValue("PrimitiveUses", code, Position(7, operator)).orEmpty()
        assertTrue("**Left Type**: int\n" in operands, operands)
        assertTrue(operands.trimEnd().endsWith("**Right Type**: double"), operands)

        // Parameters and fields have their own cards and already showed primitives; these guard that.
        assertEquals("int step", use("step"), "parameter")
        assertEquals("boolean flag", use("flag"), "parameter")
        assertEquals("long total", use("total").substringAfter("private "), "field")
    }

    @Test
    fun `a declared generic type keeps its arguments at the declaration and at a use`(): Unit = runTest {
        val code = """
            class Use {
                Map<String, List<Integer>> index
                void run(List<String> given) {
                    List<String> names = []
                    Map<String, Integer> counts = [:]
                    List raw = []
                    List<? extends Number> bounded = []
                    List<String>[] grid = null
                    Map<String, ?> open = [:]
                    println(names.size() + counts.size() + raw.size() + given.size() + index.size())
                }
            }
        """.trimIndent()
        suspend fun card(name: String, last: Boolean): String {
            val lines = code.lines()
            val line = if (last) lines.indexOfLast { name in it } else lines.indexOfFirst { name in it }
            val column = if (last) lines[line].lastIndexOf(name) else lines[line].indexOf(name)
            return hoverValue("DeclaredGenerics", code, Position(line, column + 1)).orEmpty()
                .substringAfter("```groovy\n").substringBefore("\n```")
        }

        val shown = listOf(
            card("names", last = false),
            card("names", last = true),
            card("counts", last = false),
            card("counts", last = true),
            card("raw", last = false),
            card("bounded", last = false),
            card("grid", last = false),
            card("open", last = false),
            card("given", last = false),
            card("given", last = true),
            card("index", last = true).substringAfter("private "),
        )

        assertEquals(
            listOf(
                "List<String> names",
                "List<String> names",
                "Map<String, Integer> counts",
                "Map<String, Integer> counts",
                "List raw",
                "List<? extends Number> bounded",
                "List<String>[] grid",
                "Map<String, ?> open",
                "List<String> given",
                "List<String> given",
                "Map<String, List<Integer>> index",
            ),
            shown,
            "names and counts (declaration, use); raw, bounded, array, wildcard; a parameter (twice); a field",
        )
    }

    @Test
    fun `a resolved class and method header keep the bounds of their type parameters`(): Unit = runTest {
        val code = """
            class Box<T extends Number> {
                public <K extends Comparable<K>> K pick(List<K> options, Map<String, List<T>> index) { null }
            }
        """.trimIndent()

        val box = hoverValue("BoundedBox", code, Position(0, 7)).orEmpty()
        val pick = hoverValue("BoundedBox", code, Position(1, 40)).orEmpty()

        assertTrue("class Box<T extends Number>" in box, box)
        assertTrue("public <K extends Comparable<K>> " in pick, pick)
        assertTrue("List<K> options" in pick && "Map<String, List<T>> index" in pick, pick)
    }

    @Test
    fun `a type variable used as a type reads as the variable, not as its bound`(): Unit = runTest {
        val code = """
            class Box<T extends Number> {
                T held
                public <K extends Comparable<K>> K pick(K first, T[] rest, List<K> options) {
                    K chosen = first
                    return chosen
                }
                def <U> U plain(U value) { value }
            }
        """.trimIndent()
        suspend fun card(line: Int, word: String) =
            hoverValue("TypeVariables", code, Position(line, code.lines()[line].indexOf(word) + 1)).orEmpty()
                .substringAfter("```groovy\n").substringBefore("\n```").replace(Regex("\\s+"), " ")

        assertEquals(
            listOf(
                "public <K extends Comparable<K>> K pick(K first, T[] rest, List<K> options)",
                "K first",
                "T[] rest",
                "K chosen",
                "K chosen",
                "private T held",
                "public <U> U plain(U value)",
            ),
            listOf(
                card(2, "pick"),
                card(2, "first"),
                card(2, "rest"),
                card(3, "chosen"),
                card(4, "chosen"),
                card(1, "held"),
                card(6, "plain"),
            ),
        )
    }

    @Test
    fun `a super or this constructor call names the class it constructs`(): Unit = runTest {
        val code = """
            abstract class Animal {
                Animal(String name) { }
            }
            class Dog extends Animal {
                Dog(String name) { super(name) }
                Dog() { this('Rex') }
            }
        """.trimIndent()

        val superCall = hoverValue("SuperCall", code, Position(4, code.lines()[4].indexOf("super") + 2)).orEmpty()
        val thisCall = hoverValue("SuperCall", code, Position(5, code.lines()[5].indexOf("this") + 2)).orEmpty()

        assertTrue("super(name)" in superCall && "**Class**: Animal" in superCall, superCall)
        assertFalse("Object" in superCall, superCall)
        assertTrue("this('Rex')" in thisCall && "**Class**: Dog" in thisCall, thisCall)
        assertFalse("Object" in thisCall, thisCall)
    }

    private suspend fun hoverValue(name: String, code: String, position: Position): String? {
        val uri = URI.create("file:///$name.groovy")
        documentProvider.put(uri, code)
        compilationService.compile(uri, code)
        return hoverProvider.provideHover(uri.toString(), position)?.contents?.right?.value
    }

    private fun assertMethodCallHover(value: String?, method: String) {
        assertNotNull(value)
        assertTrue(value.contains("### Method Call") && value.contains("**Method**: $method"), value)
        assertFalse(value.contains("def this"), value)
    }
}
