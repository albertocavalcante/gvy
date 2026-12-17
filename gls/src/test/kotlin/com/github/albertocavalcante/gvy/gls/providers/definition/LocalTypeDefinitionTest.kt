// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI

/** Go to definition from a type written in a local variable, a return type or a cast (#1532). */
class LocalTypeDefinitionTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var definitionProvider: DefinitionProvider

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        definitionProvider = DefinitionProvider(compilationService = compilationService)
    }

    @AfterEach
    fun tearDown() {
        compilationService.clearCaches()
    }

    private val source = """
        package app

        class Use {
            Lib make() { null }
            void run(Object x) {
                Lib local = new Lib()
                local = (Lib) x
                local = x as Lib
            }
        }
    """.trimIndent()

    private suspend fun at(uri: URI, line: Int, word: String, nth: Int = 0): List<String> {
        val text = source.lines()[line]
        var column = text.indexOf(word)
        repeat(nth) { column = text.indexOf(word, column + 1) }
        return definitionProvider.provideDefinitions(uri.toString(), Position(line, column + 1)).toList()
            .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }
    }

    private suspend fun compileLibs() {
        val lib = URI.create("file:///app/Lib.groovy")
        assertTrue(compilationService.compile(lib, "package app\n\nclass Lib {}").isSuccess)
    }

    @Test
    fun `types of locals, returns and casts open a class of another file`(): Unit = runBlocking {
        compileLibs()
        val uri = URI.create("file:///app/Use.groovy")
        compilationService.compile(uri, source)

        assertEquals(listOf("Lib.groovy:2"), at(uri, 3, "Lib"), "a return type")
        assertEquals(listOf("Lib.groovy:2"), at(uri, 5, "Lib"), "a local variable type")
        assertEquals(listOf("Lib.groovy:2"), at(uri, 6, "Lib"), "a cast")
        assertEquals(listOf("Lib.groovy:2"), at(uri, 7, "Lib"), "an as cast")
        assertEquals(listOf("Use.groovy:5"), at(uri, 5, "local"), "the name of a local is the local")
    }

    @Test
    fun `types of locals, returns and casts open a class of the same file`(): Unit = runBlocking {
        val uri = URI.create("file:///app/Use.groovy")
        val content = source + "\nclass Lib {}"
        compilationService.compile(uri, content)
        suspend fun line(line: Int, word: String) = definitionProvider
            .provideDefinitions(uri.toString(), Position(line, content.lines()[line].indexOf(word) + 1)).toList()
            .map { it.range.start.line }

        assertEquals(listOf(10), line(3, "Lib"), "a return type")
        assertEquals(listOf(10), line(5, "Lib"), "a local variable type")
        assertEquals(listOf(10), line(6, "Lib"), "a cast")
        assertEquals(listOf(10), line(7, "Lib"), "an as cast")
    }

    @Test
    fun `an unresolved or library type in these places does not open a class of another package`(): Unit = runBlocking {
        val other = URI.create("file:///other/Thing.groovy")
        val date = URI.create("file:///my/Date.groovy")
        assertTrue(compilationService.compile(other, "package other\n\nclass Thing {}").isSuccess)
        assertTrue(compilationService.compile(date, "package my\n\nclass Date {}").isSuccess)
        val uri = URI.create("file:///app/Use.groovy")
        val content = """
                package app

                class Use {
                    Thing make() { null }
                    void run(Object x) {
                        Thing local = null
                        Date when = null
                        def a = (Thing) x
                        def b = x as Date
                    }
                }
        """.trimIndent()
        compilationService.compile(uri, content)
        suspend fun foreign(line: Int, word: String) = definitionProvider
            .provideDefinitions(uri.toString(), Position(line, content.lines()[line].indexOf(word) + 1)).toList()
            .filter { it.uri.contains("/other/") || it.uri.contains("/my/") }

        assertEquals(emptyList<Any>(), foreign(3, "Thing"), "return type")
        assertEquals(emptyList<Any>(), foreign(5, "Thing"), "local")
        assertEquals(emptyList<Any>(), foreign(6, "Date"), "default-import local")
        assertEquals(emptyList<Any>(), foreign(7, "Thing"), "cast")
        assertEquals(emptyList<Any>(), foreign(8, "Date"), "as cast to a default import")
    }

    @Test
    fun `aliased names open the class and qualified, array and generic types keep the old answer`(): Unit =
        runBlocking {
            compileLibs()
            val uri = URI.create("file:///app/Use.groovy")
            val content = """
                package app

                import app.Lib as L
                import app.Lib as Foo

                class Use {
                    void run(Object x) {
                        L a = null
                        Foo b = null
                        app.Lib q = null
                        Lib[] arr = null
                        List<Lib> xs = null
                        Lib c = (Lib) x
                    }
                }
            """.trimIndent()
            compilationService.compile(uri, content)
            suspend fun at(line: Int, word: String, within: String = word) = definitionProvider
                .provideDefinitions(
                    uri.toString(),
                    Position(line, content.lines()[line].indexOf(within) + within.indexOf(word)),
                ).toList().map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

            assertEquals(listOf("Lib.groovy:2"), at(7, "L"), "an alias as long as the class's initial")
            assertEquals(listOf("Lib.groovy:2"), at(8, "Foo"), "an alias as long as the class name")
            assertEquals(listOf("Use.groovy:9"), at(9, "Lib", "app.Lib"), "a qualified name is the local")
            assertEquals(listOf("Use.groovy:10"), at(10, "Lib", "Lib[]"), "an array is the local")
            assertEquals(listOf("Use.groovy:11"), at(11, "Lib", "List<Lib>"), "a generic is the local")
            assertEquals(listOf("Use.groovy:6"), at(12, "x", "(Lib) x"), "a cast operand is the variable")
        }

    @Test
    fun `a nested class named bare inside its outer class keeps the old answer`(): Unit = runBlocking {
        val uri = URI.create("file:///app/Outer.groovy")
        val content = "package app\n\nclass Outer {\n    class Inner {}\n    Inner field\n" +
            "    void run() {\n        Inner local = null\n    }\n}"
        compilationService.compile(uri, content)
        // The caret is one character into the written `Inner` on each line.
        suspend fun at(line: Int) = definitionProvider
            .provideDefinitions(uri.toString(), Position(line, content.lines()[line].indexOf("Inner") + 1)).toList()
            .map { it.range.start.line }

        assertEquals(listOf(4), at(4), "a field type")
        assertEquals(listOf(6), at(6), "a local variable type")
    }
}
