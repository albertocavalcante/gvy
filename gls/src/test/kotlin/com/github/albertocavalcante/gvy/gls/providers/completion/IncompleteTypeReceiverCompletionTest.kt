// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IncompleteTypeReceiverCompletionTest {
    private val compilation = GroovyCompilationService()
    private val resolver = SemanticTypeResolver(compilation.classpathService.getTypeSolver())

    @AfterEach
    fun close(): Unit = compilation.clearCaches()

    private fun complete(source: String, line: Int, character: Int): List<CompletionItem> = runBlocking {
        CompletionProvider.getContextualCompletions(
            uri = "file:///SaveCurrentBuffer.groovy",
            line = line,
            character = character,
            compilationService = compilation,
            semanticResolver = resolver,
            content = source,
        )
    }

    @Test
    fun `incomplete imported type receiver offers usable static methods`() {
        val source = """
            import java.time.Instant

            class SaveCurrentBuffer {
                void run() {
                    Instant.
                }
            }
        """.trimIndent()
        val items = complete(source, line = 4, character = 16)
        val now = items.firstOrNull { it.label == "now" && it.insertText == "now()" }
        assertTrue(now != null, "Missing static now: ${items.map { it.label }}")
        assertEquals(CompletionItemKind.Method, now.kind)
        assertEquals("now()", now.insertText)
        assertFalse(items.any { it.label == "getNano" })
    }

    @Test
    fun `an imported type alias offers static methods`() {
        val source = """
            import java.time.Instant as Moment
            Moment.
        """.trimIndent()
        val items = complete(source, line = 1, character = 7)
        assertTrue(items.any { it.label == "now" && it.insertText == "now()" }, "Missing alias static method")
        assertFalse(items.any { it.label == "getNano" })
    }

    @Test
    fun `imported type receiver offers inherited static methods`() {
        val source = """
            import java.util.GregorianCalendar
            GregorianCalendar.
        """.trimIndent()
        val items = complete(source, line = 1, character = 18)
        assertTrue(
            items.any { it.label == "getInstance" && it.insertText == "getInstance()" },
            "Missing inherited static getInstance: ${items.map { it.label }}",
        )
        assertFalse(items.any { it.label == "getTime" })
    }

    @Test
    fun `incomplete instance receiver keeps instance methods`() {
        val source = """
            import java.time.Instant
            Instant timestamp = Instant.EPOCH
            timestamp.
        """.trimIndent()
        val items = complete(source, line = 2, character = 10)
        assertTrue(items.any { it.label == "getNano" }, "Missing instance getNano: ${items.map { it.label }}")
        assertFalse(items.any { it.label == "now" })
    }

    @Test
    fun `a variable shadowing an imported type remains an instance receiver`() {
        val source = """
            import java.time.Instant
            def Instant = new Date()
            Instant.
        """.trimIndent()
        val items = complete(source, line = 2, character = 8)
        assertTrue(items.any { it.label == "getTime" }, "Missing Date instance method: ${items.map { it.label }}")
        assertFalse(items.any { it.label == "now" })
    }

    @Test
    fun `occupied call names use only the explicit receiver including at a partial prefix`() {
        val source = "class Box { int read() { 1 } }; class Use { int total(Box b) { b.read() } }"
        for (offset in 0..4) {
            val names = namesAt(source, "read()", offset)
            assertTrue("read" in names, "Missing read at $offset")
            assertFalse("total" in names, "Enclosing method at $offset")
        }
    }

    @Test
    fun `implicit calls include inherited members and retain local scope`() {
        val source = "class Box { int read() { 1 } }; class Use extends Box { int total(int count) { read() } }"
        val names = namesAt(source, "read()")
        assertTrue("read" in names)
        assertTrue("count" in names)
    }

    @Test
    fun `ordinary argument identifiers still see their local scope`() {
        val source = "class Use { int total(int count) { println(count) } }"
        assertTrue("count" in namesAt(source, "count) }"))
    }

    @Test
    fun `argument receiver retains initializer type before a later assignment`() {
        val source = "class Box { int read() { 1 } }; " +
            "class Use { def go() { def b = new Box(); println(b.read()); b = 1 } }"
        assertTrue("read" in namesAt(source, "read()"))
    }

    @Test
    fun `closure receiver remains conservative before a later assignment`() {
        val source = "class Box { int read() { 1 } }; " +
            "class Use { def go() { def b = new Box(); def f = { println(b.read()) }; b = 1 } }"
        assertFalse("read" in namesAt(source, "read()"))
    }

    @Test
    fun `scope completion uses parser coordinates after supplementary characters`() {
        val source = "class Use { int member() { 1 }; def go(int parameter) { '${"😀".repeat(30)}'; parameter } }"
        val names = namesAt(source, "parameter }")
        assertTrue("parameter" in names, "Missing parameter: $names")
        assertTrue("member" in names, "Missing enclosing member: $names")
    }

    @Test
    fun `reassigned receivers do not borrow the obsolete initializer or enclosing class`() {
        val source = "class Box { int read() { 1 } }; class Use { def go() { def b = new Box(); b = 1; b.read() } }"
        val names = namesAt(source, "read()")
        assertFalse("read" in names)
        assertFalse("go" in names)
    }

    @Test
    fun `class calls offer static methods without instance members`() {
        val source = "class Box { static int make() { 1 }; int read() { 1 } }; class Use { def go() { Box.make() } }"
        val names = namesAt(source, "make()")
        assertTrue("make" in names)
        assertFalse("read" in names)
        assertFalse("go" in names)
    }

    @Test
    fun `explicit super inside a closure keeps inherited members without child members`() {
        val source = "class Box { int read() { 1 } }; class Use extends Box { def go() { def f = { super.read() } } }"
        val names = namesAt(source, "read()")
        assertTrue("read" in names)
        assertFalse("go" in names)
    }

    @Test
    fun `a source subclass retains inherited binary static methods only`() {
        val source = "class Day extends java.util.GregorianCalendar {}; class Use { def go() { Day.getInstance() } }"
        val names = namesAt(source, "getInstance")
        assertTrue("getInstance" in names)
        assertFalse("getTime" in names)
    }

    @Test
    fun `a method named script with an explicit dot does not enable scope completions`() {
        val source = "class Use { String script() { 'abc' }; def go() { script().substring(1) } }"
        assertFalse("go" in namesAt(source, "substring"))
    }

    @Test
    fun `static this excludes instance methods`() {
        val source = "class Use { int read() { 1 }; static def go() { this.read() } }"
        val names = namesAt(source, "read()")
        assertTrue("go" in names)
        assertFalse("read" in names)
    }

    private fun namesAt(source: String, marker: String, offset: Int = 0): List<String> {
        val position = source.lastIndexOf(marker)
        require(position >= 0)
        return complete(source, 0, position + offset).map { (it.filterText ?: it.label).substringBefore('(') }
    }

    @Test
    fun `implicit calls retain generated singleton methods`() {
        val source = "@Singleton class Service { def run() { getInstance() } }"
        assertTrue("getInstance" in namesAt(source, "getInstance()"))
    }
}
