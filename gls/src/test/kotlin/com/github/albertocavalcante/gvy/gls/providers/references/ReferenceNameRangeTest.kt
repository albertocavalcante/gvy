// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.net.URI

/**
 * References report the identifier, not the whole node, and only for calls that can reach the
 * declaration. Each test lists the exact (line, column) of every expected name.
 */
class ReferenceNameRangeTest {
    private val service = GroovyCompilationService()
    private val uri = URI.create("file:///refs/Sample.groovy")
    private var includeDeclaration = true

    private suspend fun references(
        content: String,
        line: Int,
        column: Int,
        phase: Int? = null,
        indexed: Boolean = false,
    ): List<Pair<Int, Int>> {
        if (phase == null) service.compile(uri, content) else service.compile(uri, content, compilePhase = phase)
        val locations: List<Location> = ReferenceProvider(service, service.getWorkspaceSymbolIndex().takeIf { indexed })
            .provideReferences(uri.toString(), Position(line, column), includeDeclaration)
            .toList()
        return locations.map { loc ->
            val lines = content.lines()
            val text = lines[loc.range.start.line].substring(loc.range.start.character, loc.range.end.character)
            assertEquals(loc.range.start.line, loc.range.end.line, "a name spans one line: $loc")
            Pair(loc.range.start.line, loc.range.start.character).also { check(text.isNotEmpty()) }
                .also { assertEquals(nameAt(content, it), text, "range covers exactly the name") }
        }.sortedWith(compareBy({ it.first }, { it.second }))
    }

    private fun nameAt(content: String, at: Pair<Int, Int>): String =
        content.lines()[at.first].substring(at.second).takeWhile { Character.isJavaIdentifierPart(it) }

    @Test
    fun `method references are its name and calls that can reach it, not calls on other types`(): Unit = runBlocking {
        val content = """
                class Service {
                    void performAction() {
                        println "Action"
                    }
                    void run() {
                        performAction()
                        this.performAction()
                        "x".performAction()
                    }
                }
        """.trimIndent()

        val refs = references(content, 1, 12)

        assertEquals(listOf(1 to 9, 5 to 8, 6 to 13), refs)
    }

    @Test
    fun `a variable interpolated into a GString is a reference in every interpolation form`(): Unit = runBlocking {
        val content = "class G {\n" +
            "    String run(int count, String who) {\n" +
            "        def text = 'abc'\n" +
            "        return \"\$text \${text} \$who.length() \$count\" + text\n" +
            "    }\n" +
            "}\n"

        assertEquals(listOf(2 to 12, 3 to 17, 3 to 24, 3 to 54), references(content, 2, 12), "local")
        assertEquals(listOf(1 to 19, 3 to 45), references(content, 1, 19), "parameter")
        assertEquals(listOf(1 to 33, 3 to 31), references(content, 1, 33), "parameter with a property path")
    }

    @Test
    fun `a named constructor argument is a reference to the property it sets`(): Unit = runBlocking {
        val content = """
            class Example {
                static class Person {
                    String name
                    String describe() { return name }
                }
                static class Other { String name }
                void run() {
                    new Person(name: 'Fred')
                    new Other(name: 'x')
                    describe(name: 'y')
                }
            }
        """.trimIndent()

        assertEquals(listOf(2 to 15, 3 to 35, 7 to 19), references(content, 3, 36))
        assertEquals(listOf(5 to 32, 8 to 18), references(content, 5, 33))
    }

    @Test
    fun `an escaped dollar or a single-quoted string is text, not a reference`(): Unit = runBlocking {
        val content = "def text = 'abc'\n" +
            "def escaped = \"\\\$text\"\n" +
            "def plain = '\$text'\n" +
            "println text\n"

        assertEquals(listOf(0 to 4, 3 to 8), references(content, 0, 4))
    }

    @Test
    fun `a position that is not on a symbol has no references, with or without the workspace index`(): Unit =
        runBlocking {
            val content = """
                class Main {
                    Main() {
                        println 'new'
                    }
                    static void main(String[] args) {
                        println 'Rex'
                        // bump
                    }
                    int bump() {
                        return 1
                    }
                    def "quoted name"() {}
                    String run() {
                        // run later
                        runner()
                        return "run"
                    }
                }
            """.trimIndent()
            val none = emptyList<Pair<Int, Int>>()

            for (indexed in listOf(false, true)) {
                suspend fun at(line: Int, column: Int) = references(content, line, column, indexed = indexed)
                if (indexed) assertNotNull(service.getWorkspaceSymbolIndex()?.getDocumentSnapshot(uri), "not indexed")

                assertEquals(none, at(13, 12), "the method's own name in a comment in its body, indexed=$indexed")
                assertEquals(none, at(14, 10), "a longer name that starts with the method's, indexed=$indexed")
                assertEquals(none, at(15, 17), "the method's own name in a string in its body, indexed=$indexed")
                assertEquals(listOf(12 to 11), at(12, 12), "that method's name, indexed=$indexed")

                assertEquals(none, at(5, 2), "indentation, indexed=$indexed")
                assertEquals(none, at(5, 10), "println, which the file does not declare, indexed=$indexed")
                assertEquals(none, at(5, 18), "string literal, indexed=$indexed")
                assertEquals(none, at(6, 12), "the method's name in a comment of another method, indexed=$indexed")
                assertEquals(none, at(9, 10), "keyword return, indexed=$indexed")
                assertEquals(none, at(2, 10), "a call inside a constructor, indexed=$indexed")
                assertEquals(none, at(0, 2), "keyword class, indexed=$indexed")
                assertEquals(listOf(8 to 8), at(8, 9), "the method's own name, indexed=$indexed")
                // The helper reads names as identifiers, so the quoted one is asked for directly.
                val quoted = ReferenceProvider(service, service.getWorkspaceSymbolIndex().takeIf { indexed })
                    .provideReferences(uri.toString(), Position(11, 16), includeDeclaration = true)
                    .toList()
                assertEquals(
                    listOf(Position(11, 9) to Position(11, 20)),
                    quoted.map { it.range.start to it.range.end },
                    "a caret on the second word of a quoted method name, indexed=$indexed",
                )
            }
        }

    @Test
    fun `a class named like its annotation is found by its own name`(): Unit = runBlocking {
        val content = """
            @groovy.transform.Canonical class Canonical {
                String name
            }
            def s = new Canonical()
        """.trimIndent()

        assertEquals(listOf(0 to 34, 3 to 12), references(content, 0, 37))
    }

    @Test
    fun `a call or type the file does not declare has no references, never the enclosing method's`(): Unit =
        runBlocking {
            val content = """
                class Lib {}
                class Use {
                    Lib build(Lib input, Object o, List<String> names, Closure onDone) {
                        String s = 'A'
                        s.toLowerCase()
                        names.each { }
                        def a = Use.make()
                        a.describe()
                        try { } catch (IllegalStateException e) { }
                        onDone.call('stick')
                        return input
                    }
                    static def make() { null }
                }
            """.trimIndent()
            val none = emptyList<Pair<Int, Int>>()
            fun column(line: Int, word: String) = content.lines()[line].indexOf(word) + 1

            for (indexed in listOf(false, true)) {
                suspend fun at(line: Int, word: String) =
                    references(content, line, column(line, word), indexed = indexed)

                assertEquals(none, at(4, "toLowerCase"), "a JDK method, indexed=$indexed")
                if (indexed) assertNotNull(service.getWorkspaceSymbolIndex()?.getDocumentSnapshot(uri), "not indexed")
                assertEquals(none, at(5, "each"), "a GDK method, indexed=$indexed")
                assertEquals(none, at(7, "describe"), "a call on an untyped receiver, indexed=$indexed")
                assertEquals(none, at(8, "IllegalStateException"), "a catch type, indexed=$indexed")
                assertEquals(none, at(9, "call"), "a call on a closure parameter, indexed=$indexed")
                assertEquals(listOf(2 to 18, 10 to 15), at(10, "input"), "control: a parameter, indexed=$indexed")
            }
        }

    @Test
    fun `constructor references are its name, the new calls that select it and the super or this calls that run it`():
        Unit =
        runBlocking {
            val content = """
            class Animal {
                Animal(String name) { }
            }
            class Dog extends Animal {
                Dog(String name) { super(name) }
                Dog() { this('Rex') }
            }
            def d = new Dog('Fido')
            def e = new Dog()
            """.trimIndent()

            assertEquals(listOf(1 to 4, 4 to 23), references(content, 1, 6), "Animal(String)")
            assertEquals(listOf(4 to 4, 5 to 12, 7 to 12), references(content, 4, 5), "Dog(String)")
            assertEquals(listOf(5 to 4, 8 to 12), references(content, 5, 5), "Dog()")
            assertEquals(listOf(3 to 6, 7 to 12, 8 to 12), references(content, 3, 7), "control: the class itself")
        }

    @Test
    fun `a new call whose arguments do not single out a constructor references every one with that many parameters`():
        Unit =
        runBlocking {
            val content = """
            class Box {
                Box(String s) { }
                Box(int n) { }
            }
            def x
            def b = new Box(x)
            """.trimIndent()

            assertEquals(listOf(1 to 4, 5 to 12), references(content, 1, 5), "Box(String)")
            assertEquals(listOf(2 to 4, 5 to 12), references(content, 2, 5), "Box(int)")
        }

    @Test
    fun `a new call counts for a constructor when its arguments fit the parameters with defaults and varargs`(): Unit =
        runBlocking {
            val pet = """
                class Pet {
                    Pet(String name, int age = 1) { }
                }
                def a = new Pet('x')
                def b = new Pet('x', 2)
                def c = new Pet()
                def d = new Pet('x', 2, 3)
            """.trimIndent()
            assertEquals(listOf(1 to 4, 3 to 12, 4 to 12), references(pet, 1, 5), "default parameter value")
            includeDeclaration = false
            assertEquals(listOf(3 to 12, 4 to 12), references(pet, 1, 5), "calls only")
            includeDeclaration = true

            val bag = """
                class Bag {
                    Bag(String... items) { }
                }
                def a = new Bag()
                def b = new Bag('a')
                def c = new Bag('a', 'b')
            """.trimIndent()
            assertEquals(listOf(1 to 4, 3 to 12, 4 to 12, 5 to 12), references(bag, 1, 5), "varargs")

            val typed = """
                class Mix {
                    Mix(int a, String... rest) { }
                    Mix(String s) { }
                }
                def a = new Mix('a')
                def b = new Mix(1, 'a', 'b')
            """.trimIndent()
            assertEquals(listOf(1 to 4, 5 to 12), references(typed, 1, 5), "varargs with a leading parameter")
            assertEquals(listOf(2 to 4, 4 to 12), references(typed, 2, 5), "exact type narrows")
        }

    @Test
    fun `a new call with a spread argument counts for every constructor`(): Unit = runBlocking {
        val content = """
            class Pet {
                Pet(String s) { }
                Pet(int a, int b) { }
            }
            def args = ['x']
            def p = new Pet(*args)
        """.trimIndent()

        assertEquals(listOf(1 to 4, 5 to 12), references(content, 1, 5), "Pet(String)")
        assertEquals(listOf(2 to 4, 5 to 12), references(content, 2, 5), "Pet(int, int)")
    }

    @Test
    fun `a new call with named arguments runs the no-argument or the map constructor`(): Unit = runBlocking {
        val content = """
            class Dog {
                String name
                Dog() { }
                Dog(String s) { }
                Dog(Map m, int n) { }
            }
            class Cat {
                Cat(Map m) { }
                Cat(String s) { }
            }
            def a = new Dog(name: 'Rex')
            def b = new Dog(name: 'Rex', 3)
            def c = new Cat(name: 'Tom')
        """.trimIndent()

        assertEquals(listOf(2 to 4, 10 to 12), references(content, 2, 5), "Dog()")
        assertEquals(listOf(3 to 4), references(content, 3, 5), "Dog(String)")
        assertEquals(listOf(4 to 4, 11 to 12), references(content, 4, 5), "Dog(Map, int)")
        assertEquals(listOf(7 to 4, 12 to 12), references(content, 7, 5), "Cat(Map)")
        assertEquals(listOf(8 to 4), references(content, 8, 5), "Cat(String)")
    }

    @Test
    fun `a new call prefers the constructor that needs no varargs expansion`(): Unit = runBlocking {
        val content = """
            class A {
                A(String s) { }
                A(String... x) { }
            }
            def a = new A('x')
            def b = new A('x', 'y')
            def c = new A()
        """.trimIndent()

        assertEquals(listOf(1 to 4, 4 to 12), references(content, 1, 5), "A(String)")
        assertEquals(listOf(2 to 4, 5 to 12, 6 to 12), references(content, 2, 5), "A(String...)")
    }

    @Test
    fun `a map literal or named arguments run the map constructor, else the no-argument one`(): Unit = runBlocking {
        val content = """
            class Dog {
                String name
                Dog() { }
                Dog(String s) { }
            }
            class Cat {
                String name
                Cat() { }
                Cat(Map m) { }
            }
            def a = new Dog([name: 'Rex'])
            def b = new Dog(name: 'Rex')
            def c = new Cat(name: 'Tom')
            def d = new Cat([name: 'Tom'])
        """.trimIndent()

        assertEquals(listOf(2 to 4, 10 to 12, 11 to 12), references(content, 2, 5), "Dog()")
        assertEquals(listOf(3 to 4), references(content, 3, 5), "Dog(String)")
        assertEquals(listOf(7 to 4), references(content, 7, 5), "Cat() is not run when Cat(Map) exists")
        assertEquals(listOf(8 to 4, 12 to 12, 13 to 12), references(content, 8, 5), "Cat(Map)")
    }

    @Test
    fun `named arguments to a class without a declared constructor keep its class references`(): Unit = runBlocking {
        val content = "class Plain {\n    String name\n}\ndef p = new Plain(name: 'x')"

        assertEquals(listOf(0 to 6, 3 to 12), references(content, 0, 7))
    }

    @Test
    fun `a class without a declared constructor keeps its class references`(): Unit = runBlocking {
        val content = "class Plain { }\ndef p = new Plain()"

        assertEquals(listOf(0 to 6, 1 to 12), references(content, 0, 7))
    }

    @Test
    fun `a map literal counts for a constructor that takes a map implementation`(): Unit = runBlocking {
        val content = "class D {\n    D(LinkedHashMap m) { }\n}\ndef d = new D([a: 1])\n"

        assertEquals(listOf(1 to 4, 3 to 12), references(content, 1, 4))
    }

    @Test
    fun `class references are the class name and its uses`(): Unit = runBlocking {
        val content = """
            class Service {
                String name
            }
            def s = new Service()
        """.trimIndent()

        val refs = references(content, 0, 7)

        assertEquals(listOf(0 to 6, 3 to 12), refs)
    }

    @Test
    fun `field references are the field name and its uses`(): Unit = runBlocking {
        val content = """
            class Holder {
                String label
                String show() { return label }
            }
        """.trimIndent()

        val refs = references(content, 1, 12)

        assertEquals(listOf(1 to 11, 2 to 27), refs)
    }

    @Test
    fun `nested class references use the simple name`(): Unit = runBlocking {
        val content = """
            class Outer {
                static class Inner {}
                def make() { new Inner() }
            }
            def i = new Outer.Inner()
        """.trimIndent()

        val refs = references(content, 1, 18)

        assertEquals(listOf(1 to 17, 2 to 21, 4 to 18), refs)
    }

    @Test
    fun `a trait method is reached through a class that implements the trait`(): Unit = runBlocking {
        val content = """
            trait T {
                String greet() { "hi" }
            }
            class C implements T {}
            def r = new C().greet()
        """.trimIndent()

        val refs = references(content, 1, 12)

        assertEquals(listOf(1 to 11, 4 to 16), refs)
    }

    @Test
    fun `typed calls still match when the file only compiled to conversion`(): Unit = runBlocking {
        val content = """
            package p
            import spock.lang.Specification
            class C extends Specification {
                void m() {}
            }
            def r = new C().m()
        """.trimIndent()

        val refs = references(content, 3, 10, phase = org.codehaus.groovy.control.Phases.CONVERSION)

        assertEquals(listOf(3 to 9, 5 to 16), refs)
    }

    @Test
    fun `annotation strings are not mistaken for the field name`(): Unit = runBlocking {
        val content = """
            class Dto {
                @SuppressWarnings("id") Long id
                Long next() { return id }
            }
        """.trimIndent()

        val refs = references(content, 1, 33)

        assertEquals(listOf(1 to 33, 2 to 25), refs)
    }

    @Test
    fun `annotation arguments are not mistaken for the method name`(): Unit = runBlocking {
        val content = """
            class A {
                @Deprecated(since = "foo") void foo() {}
                void run() { foo() }
            }
        """.trimIndent()

        val refs = references(content, 1, 37)

        assertEquals(listOf(1 to 36, 2 to 17), refs)
    }

    @Test
    fun `a spread call reaches the method on each element`(): Unit = runBlocking {
        val content = """
            class C {
                void foo() {}
            }
            def r = [new C()]*.foo()
        """.trimIndent()

        val refs = references(content, 1, 10)

        assertEquals(listOf(1 to 9, 3 to 19), refs)
    }

    @Test
    fun `same-named nested classes in different outers are different classes`(): Unit = runBlocking {
        val content = """
            class X { static class Inner { void m() {} } }
            class Y { static class Inner { void m() {} } }
            def a = new X.Inner().m()
            def b = new Y.Inner().m()
        """.trimIndent()

        val refs = references(content, 0, 37)

        assertEquals(listOf(0 to 36, 2 to 22), refs)
    }

    @Test
    fun `a slashy-string annotation does not hide the declared name`(): Unit = runBlocking {
        val content = """
            class Form {
                @Deprecated(since = /^[^']+$/) String name
                String show() { return name }
            }
        """.trimIndent()

        val refs = references(content, 2, 27)

        assertEquals(listOf(1 to 42, 2 to 27), refs)
    }

    @Test
    fun `cross-file references find every call in other files`(): Unit = runBlocking {
        val definitions = URI.create("file:///refs/Definitions.groovy")
        val usages = URI.create("file:///refs/Usages.groovy")
        val definitionsText = """
            package com.example

            class Service {
                void performAction() {
                    println "Action"
                }
            }
        """.trimIndent()
        val usagesText = """
            package com.example

            class Client {
                void run() {
                    Service s = new Service()
                    s.performAction()
                    s.performAction() // Double usage
                }
            }
        """.trimIndent()
        val documents = com.github.albertocavalcante.gvy.gls.services.DocumentProvider()
        documents.put(definitions, definitionsText)
        documents.put(usages, usagesText)
        val crossFile = GroovyCompilationService(documentProvider = documents)
        crossFile.compile(definitions, definitionsText)
        crossFile.compile(usages, usagesText)

        val refs = ReferenceProvider(crossFile, crossFile.getWorkspaceSymbolIndex())
            .provideReferences(definitions.toString(), Position(3, 12), includeDeclaration = true)
            .toList()
            .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}:${it.range.start.character}" }
            .sorted()

        assertEquals(listOf("Definitions.groovy:3:9", "Usages.groovy:5:10", "Usages.groovy:6:10"), refs)
    }

    @Test
    fun `references to a local stay in its method even with the workspace index`(): Unit = runBlocking {
        val file = URI.create("file:///refs/Locals.groovy")
        val content = """
            class Locals {
                String x
                def a() {
                    def x = 1
                    x + 1
                }
                def b() {
                    def x = 2
                    x * 2
                }
            }
        """.trimIndent()
        val indexed = GroovyCompilationService()
        indexed.compile(file, content)

        val refs = ReferenceProvider(indexed, indexed.getWorkspaceSymbolIndex())
            .provideReferences(file.toString(), Position(3, 12), includeDeclaration = true)
            .toList()
            .map { it.range.start.line to it.range.start.character }
            .sortedWith(compareBy({ it.first }, { it.second }))

        assertEquals(listOf(3 to 12, 4 to 8), refs)
    }
}
