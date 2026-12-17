// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.engine.config.EngineConfiguration
import com.github.albertocavalcante.gvy.gls.engine.config.EngineType
import com.github.albertocavalcante.gvy.gls.providers.resolverCorpus
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.source.DocumentVersion
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverExperienceTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    fun `explicit Object survives hover at the declaration and the read`(): Unit = runBlocking {
        val source = "Object item = 42\nprintln item"
        assertContains(hover(source, Position(0, 8)).contents.right.value, "Object item")
        assertContains(hover(source, Position(1, 9)).contents.right.value, "Object item")
    }

    @Test
    fun `default hover infers a def variable from the compiled source`(): Unit = runBlocking {
        val hover = hover("def count = 42", Position(0, 5))

        assertContains(hover.contents.right.value, "int count")
    }

    @Test
    fun `native hover uses boxed Integer arguments for list and map literal cards`(): Unit = runBlocking {
        val source = "def values = [1, 2, 3]\ndef lookup = [a: 1, b: 2]"

        val list = hover(source, Position(0, 5), EngineType.Native)
        val map = hover(source, Position(1, 5), EngineType.Native)

        assertContains(list.contents.right.value, "ArrayList<Integer> values")
        assertContains(map.contents.right.value, "LinkedHashMap<String, Integer> lookup")
    }

    @Test
    fun `native hover uses Number for mixed numeric collection values without claiming coercion`(): Unit = runBlocking {
        val source = "def values = [1, 2L]\ndef lookup = [a: 1, b: 2L]"

        val list = hover(source, Position(0, 5), EngineType.Native)
        val map = hover(source, Position(1, 5), EngineType.Native)

        assertContains(list.contents.right.value, "ArrayList<Number> values")
        assertContains(map.contents.right.value, "LinkedHashMap<String, Number> lookup")
    }

    @Test
    fun `native hover highlights the reference rather than its declaration`(): Unit = runBlocking {
        val hover = hover("def greeting = 'hello'\nprintln greeting", Position(1, 10), EngineType.Native)

        assertContains(hover.contents.right.value, "greeting")
        assertEquals(Range(Position(1, 8), Position(1, 16)), hover.range)
    }

    @Test
    fun `native hover ranges use UTF16 columns and CRLF lines`(): Unit = runBlocking {
        val hover = hover("def café = 'hello'\r\nprintln café", Position(1, 10), EngineType.Native)

        assertEquals(Range(Position(1, 8), Position(1, 12)), hover.range)
    }

    @Test
    fun `native hover stays quiet inside comments`(): Unit = runBlocking {
        val hover =
            hoverOrNull("class Sample {\n    // a comment inside the class\n}", Position(1, 13), EngineType.Native)

        assertNull(hover)
    }

    @Test
    fun `native hover stays quiet on a blank line`(): Unit = runBlocking {
        val hover = hoverOrNull("class Sample {\n    \n}", Position(1, 2), EngineType.Native)

        assertNull(hover)
    }

    @Test
    fun `native hover stays quiet at the end of comments after supplementary characters`(): Unit = runBlocking {
        val source = "class Sample {\n    def icon = '😀'\n    // a comment\n}"
        val hover = hoverOrNull(source, Position(2, 15), EngineType.Native)

        assertNull(hover)
    }

    @Test
    fun `parameter type hover describes the class and parameter name keeps its own card`(): Unit = runBlocking {
        val source = "class Sample { void process(String input) {} }"
        val typeStart = source.indexOf("String")
        val typeHover = hover(source, Position(0, typeStart + 2), EngineType.Native)
        val nameHover = hover(source, Position(0, source.indexOf("input") + 2), EngineType.Native)

        assertContains(typeHover.contents.right.value, "class String")
        assertEquals(Range(Position(0, typeStart), Position(0, typeStart + "String".length)), typeHover.range)
        assertContains(nameHover.contents.right.value, "String input")
    }

    @Test
    fun `primitive parameter type hover does not invent a primitive class`(): Unit = runBlocking {
        val source = "class Sample { void process(int count) {} }"
        val hover = hover(source, Position(0, source.indexOf("int") + 1), EngineType.Native)

        assertContains(hover.contents.right.value, "Primitive Type")
        assertContains(hover.contents.right.value, "int")
        assertFalse(hover.contents.right.value.contains("class int"), hover.contents.right.value)
    }

    @Test
    fun `array parameter type token describes its component class`(): Unit = runBlocking {
        val source = "class Sample { void process(String[] input) {} }"
        val hover = hover(source, Position(0, source.indexOf("String") + 2), EngineType.Native)

        assertContains(hover.contents.right.value, "class String")
        assertFalse(hover.contents.right.value.contains("class String[]"), hover.contents.right.value)
        assertContains(hover.contents.right.value, "java.lang.String")
    }

    @Test
    fun `implicit calls show the inherited declaration on the lexical receiver`(): Unit = runBlocking {
        val source = resolverCorpus.single { it.file == "Box.groovy" }.source
        val value = hover(source, Position(7, 15), EngineType.Native).contents.right.value

        assertTrue(value.startsWith("```groovy\nint read()\n```\n\n---\n\n### Method Call"), value)
        assertContains(value, "**Owner**: Box")
    }

    @Test
    fun `explicit super inside a closure still uses the superclass`(): Unit = runBlocking {
        val value = memberHover("String read() { 'child' }; def run() { def task = { super.read() } }")

        assertContains(value, "String read()")
        assertContains(value, "Base")
    }

    @Test
    fun `implicit closure dispatch does not claim an owner method`(): Unit = runBlocking {
        val value = callHover("def task = { read() }")

        assertTrue(value.startsWith("### Method Call"), value)
        assertFalse("**Owner**" in value, value)
    }

    @Test
    fun `static this does not select an instance method`(): Unit = runBlocking {
        val value = callHover("this.read()", static = true)

        assertTrue(value.startsWith("### Method Call"), value)
        assertFalse("**Owner**" in value, value)
    }

    @Test
    fun `static field initializers cannot select an instance method`(): Unit = runBlocking {
        val value = memberHover("static def result = read()")

        assertTrue(value.startsWith("### Method Call"), value)
        assertFalse("**Owner**" in value, value)
    }

    @Test
    fun `static field initializers can select a static method`(): Unit = runBlocking {
        val value = memberHover("static int read(int n) { n }; static def result = read(1)")

        assertContains(value, "int read(int n)")
    }

    @Test
    fun `instance field initializers can select an inherited method`(): Unit = runBlocking {
        assertContains(memberHover("def result = read()"), "String read()")
    }

    @Test
    fun `reassignment invalidates the original receiver before a call`(): Unit = runBlocking {
        val value = callHover("def x = new Base(); x = 1; x.read()")

        assertContains(value, "Method Call")
        assertFalse("String read()" in value)
    }

    @Test
    fun `later writes preserve the receiver at an earlier call`(): Unit = runBlocking {
        assertContains(callHover("def x = new Base(); x.read(); x = 1"), "String read()")
    }

    @Test
    fun `an Object local with an integer initializer resolves boxed instance methods`(): Unit = runBlocking {
        val source = "class Sample { void go() { Object x = 1; x.hashCode() } }"
        val value = hover(source, Position(0, source.indexOf("hashCode") + 1), EngineType.Native).contents.right.value

        assertContains(value, "hashCode()")
        assertContains(value, "java.lang.Integer")
    }

    private suspend fun callHover(body: String, static: Boolean = false): String {
        val modifier = if (static) "static " else ""
        return memberHover("${modifier}def run() { $body }")
    }

    private suspend fun memberHover(member: String): String {
        val source = """
            class Base { String read() { 'ok' } }
            class Sample extends Base { $member }
        """.trimIndent()
        val position = Position(1, source.lines().last().lastIndexOf("read") + 1)
        return hover(source, position, EngineType.Native).contents.right.value
    }

    private suspend fun hover(source: String, position: Position, engine: EngineType? = null): Hover =
        assertNotNull(hoverOrNull(source, position, engine), "no hover at $position")

    private suspend fun hoverOrNull(source: String, position: Position, engine: EngineType? = null): Hover? {
        val uri = workspace.resolve("Sample.groovy").toUri()
        val documents = DocumentProvider().apply { put(uri, source, DocumentVersion.of(1)) }
        val config = engine?.let { EngineConfiguration(it) } ?: EngineConfiguration()
        val compilation = GroovyCompilationService(documentProvider = documents, engineConfig = config)
        try {
            compilation.workspaceManager.initializeWorkspace(workspace)
            assertTrue(compilation.compile(uri, source).isSuccess)
            return HoverRequestHandler(compilation, documents).getHover(
                HoverParams(TextDocumentIdentifier(uri.toString()), position),
            )
        } finally {
            compilation.shutdown()
        }
    }
}
