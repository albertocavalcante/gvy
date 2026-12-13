// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertTrue

/**
 * TDD tests for SignatureHelpProvider receiver type resolution using SemanticTypeResolver.
 * These tests ensure the migration from TypeInferencer to SemanticTypeResolver maintains correctness.
 */
class SignatureHelpReceiverTypeTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var documentProvider: DocumentProvider
    private lateinit var signatureHelpProvider: SignatureHelpProvider
    private lateinit var semanticResolver: SemanticTypeResolver

    @BeforeEach
    fun setup() {
        compilationService = GroovyCompilationService()
        documentProvider = DocumentProvider()
        semanticResolver = SemanticTypeResolver(compilationService.classpathService.getTypeSolver())
        signatureHelpProvider = SignatureHelpProvider(compilationService, documentProvider, semanticResolver)
    }

    @Test
    fun `resolves String receiver type for length method`(): Unit = runBlocking {
        val uri = URI.create("file:///StringReceiverTest.groovy")
        val source = """
            class StringTest {
                def run() {
                    String text = "hello"
                    text.length()
                }
            }
        """.trimIndent()

        compile(uri, source)
        val position = positionAfter(source, "text.length(")
        val result = signatureHelpProvider.provideSignatureHelp(uri.toString(), position)

        // Should find String.length() method from classpath
        assertTrue(result.signatures.isNotEmpty(), "Should find signatures for String.length()")
        val labels = result.signatures.map { it.label }
        assertTrue(
            labels.any { it.contains("length()") },
            "Should find length() method. Found: $labels",
        )
    }

    @Test
    fun `resolves ArrayList receiver type for add method`(): Unit = runBlocking {
        val uri = URI.create("file:///ArrayListReceiverTest.groovy")
        val source = """
            import java.util.ArrayList
            
            class ListTest {
                def run() {
                    ArrayList list = new ArrayList()
                    list.add("item")
                }
            }
        """.trimIndent()

        compile(uri, source)
        val position = positionAfter(source, "list.add(")
        val result = signatureHelpProvider.provideSignatureHelp(uri.toString(), position)

        assertTrue(result.signatures.isNotEmpty(), "Should find signatures for ArrayList.add()")
        val labels = result.signatures.map { it.label }
        assertTrue(
            labels.any { it.contains("add(") },
            "Should find add() method. Found: $labels",
        )
    }

    @Test
    fun `infers type from variable initializer for def variables`(): Unit = runBlocking {
        val uri = URI.create("file:///DefVariableInference.groovy")
        val source = """
            class DefTest {
                def run() {
                    def items = new ArrayList()
                    items.add("test")
                }
            }
        """.trimIndent()

        compile(uri, source)
        val position = positionAfter(source, "items.add(")
        val result = signatureHelpProvider.provideSignatureHelp(uri.toString(), position)

        // SemanticTypeResolver should infer ArrayList from the initializer
        assertTrue(result.signatures.isNotEmpty(), "Should infer ArrayList type and find add() signatures")
        val labels = result.signatures.map { it.label }
        assertTrue(
            labels.any { it.contains("add(") },
            "Should find ArrayList.add() through type inference. Found: $labels",
        )
    }

    @Test
    fun `resolves receiver type for chained expressions`(): Unit = runBlocking {
        val uri = URI.create("file:///ChainedExpression.groovy")
        val source = """
            class Chain {
                def run() {
                    String result = "hello".toUpperCase()
                    result.length()
                }
            }
        """.trimIndent()

        compile(uri, source)
        val position = positionAfter(source, "result.length(")
        val result = signatureHelpProvider.provideSignatureHelp(uri.toString(), position)

        assertTrue(result.signatures.isNotEmpty(), "Should resolve String type for chained method call")
    }

    @Test
    fun `handles primitive wrapper types correctly`(): Unit = runBlocking {
        val uri = URI.create("file:///PrimitiveWrapper.groovy")
        val source = """
            class PrimitiveTest {
                def run() {
                    Integer num = 42
                    num.toString()
                }
            }
        """.trimIndent()

        compile(uri, source)
        val position = positionAfter(source, "num.toString(")
        val result = signatureHelpProvider.provideSignatureHelp(uri.toString(), position)

        assertTrue(result.signatures.isNotEmpty(), "Should find Integer.toString() signatures")
        val labels = result.signatures.map { it.label }
        assertTrue(
            labels.any { it.contains("toString()") },
            "Should find toString() method. Found: $labels",
        )
    }

    @Test
    fun `unknown receivers do not offer Object methods`(): Unit = runBlocking {
        val uri = URI.create("file:///UnknownReceiver.groovy")
        val source = """
            class FallbackTest {
                def run() {
                    def unknown
                    unknown.toString()
                }
            }
        """.trimIndent()

        compile(uri, source)
        val position = positionAfter(source, "unknown.toString(")
        val result = signatureHelpProvider.provideSignatureHelp(uri.toString(), position)

        assertTrue(result.signatures.isEmpty(), "Unknown receiver should not imply Object")
    }

    @Test
    fun `Object construction is evidence even for a dynamic local`(): Unit = runBlocking {
        for (call in listOf("new Object().hashCode()", "def obj = new Object(); obj.hashCode()")) {
            val labels = labelsAt("class Sample { def run() { $call } }", "hashCode(")
            assertTrue(labels.any { "hashCode(" in it }, "Missing $call in $labels")
        }
    }

    @Test
    fun `a static this call cannot offer instance methods`(): Unit = runBlocking {
        val instance = "class Sample extends ArrayList { def go() { this.add(1) } }"
        val static = "class Sample extends ArrayList { static Object go() { this.add(1) } }"
        assertTrue(labelsAt(instance, "this.add(").any { "add(" in it })
        assertTrue(labelsAt(static, "this.add(").isEmpty())
    }

    @Test
    fun `child interface overrides take precedence in either declaration order`(): Unit = runBlocking {
        for (parents in listOf("Parent, Child", "Child, Parent")) {
            val source = """
                interface Parent { Number send(int oldName) }
                interface Child extends Parent { Integer send(int count) }
                abstract class Use implements $parents { void run() { send(1) } }
            """.trimIndent()
            val labels = labelsAt(source, "send(1")
            assertTrue(labels.any { "Integer send(int count)" in it }, "Missing override for $parents in $labels")
            assertTrue(labels.none { "oldName" in it }, "Overridden method in $labels")
        }
    }

    @Test
    fun `an Object local with an integer initializer retains hashCode`(): Unit = runBlocking {
        val source = "class Sample { void go() { Object x = 1; x.hashCode() } }"
        assertTrue(labelsAt(source, "x.hashCode(").any { "hashCode()" in it })
    }

    @Test
    fun `an Object local keeps its declared type after reassignment`(): Unit = runBlocking {
        val source = "class Sample { def go() { Object x = 'abc'; x = new Object(); x.wait(1); x.substring(1) } }"
        assertTrue(labelsAt(source, "x.wait(").any { "wait(" in it })
        assertTrue(labelsAt(source, "x.substring(").isEmpty())
    }

    @Test
    fun `an Object local can use its proven initializer before a write`(): Unit = runBlocking {
        val source = "class Sample { def go() { Object x = 'abc'; x.substring(1); x = new Object() } }"
        assertTrue(labelsAt(source, "x.substring(").any { "substring(" in it })
    }

    @Test
    fun `explicit Object parameters still have Object methods`(): Unit = runBlocking {
        val labels = labelsAt("class Sample { def run(Object obj) { obj.hashCode() } }", "obj.hashCode(")
        assertTrue(labels.any { "hashCode(" in it }, "Missing Object method in $labels")
    }

    @Test
    fun `an untyped parameter cannot borrow another method's initializer`(): Unit = runBlocking {
        val source = "class Sample { def a() { def text = 'x' }; def b(text) { text.substring(0) } }"
        assertTrue(labelsAt(source, "text.substring(").isEmpty())
    }

    @Test
    fun `a reassigned local cannot reuse an obsolete initializer`(): Unit = runBlocking {
        val source = "class Sample { def run() { def text = 'x'; text = 5; text.substring(0) } }"
        assertTrue(labelsAt(source, "text.substring(").isEmpty())
    }

    @Test
    fun `source overloads are limited to the receiver hierarchy`(): Unit = runBlocking {
        val source = """
            class Other { void send(int unrelated) {} }
            class Base { void send(String recipient) {} }
            class Sample extends Base { def run() { send('x') } }
        """.trimIndent()
        val labels = labelsAt(source, "send('")
        assertTrue(labels.any { "recipient" in it }, "Missing inherited overload in $labels")
        assertTrue(labels.none { "unrelated" in it }, "Unrelated overload in $labels")
    }

    @Test
    fun `static hiding keeps only the nearer declaration and distinct overloads`(): Unit = runBlocking {
        val source = """
            class Base { static void send(int oldName) {}; static void send(String recipient) {} }
            class Sample extends Base { static void send(int count) {}; static void go() { this.send(5) } }
        """.trimIndent()
        val labels = labelsAt(source, "this.send(")
        assertTrue(labels.any { "count" in it } && labels.any { "recipient" in it }, "Missing overload in $labels")
        assertTrue(labels.none { "oldName" in it }, "Hidden overload in $labels")
    }

    @Test
    fun `source interfaces supply inherited overloads without duplicating overrides`(): Unit = runBlocking {
        val source = """
            interface Sender { void send(String recipient); void send(int oldName) }
            interface Child extends Sender { void send(int count) }
            interface Other { void send(boolean unrelated) }
            class Use { void run(Child child) { child.send('x') } }
        """.trimIndent()
        val labels = labelsAt(source, "child.send(")
        assertTrue(labels.any { "recipient" in it }, "Missing parent interface in $labels")
        assertTrue(labels.any { "count" in it }, "Missing override in $labels")
        assertTrue(labels.none { "oldName" in it || "unrelated" in it }, "Unrelated or overridden in $labels")
    }

    @Test
    fun `explicit this retains inherited binary methods`(): Unit = runBlocking {
        val source = "class Sample extends ArrayList { def run() { this.ensureCapacity(1); this.hashCode() } }"
        for (method in listOf("ensureCapacity", "hashCode")) {
            val labels = labelsAt(source, "this.$method(")
            assertTrue(labels.any { "$method(" in it }, "Missing inherited $method in $labels")
        }
    }

    @Test
    fun `script methods belong to scripts only`(): Unit = runBlocking {
        assertTrue(labelsAt("class Sample { def run() { getBinding() } }", "getBinding(").isEmpty())
        val labels = labelsAt("this.getBinding()", "this.getBinding(")
        assertTrue(labels.any { "getBinding(" in it }, "Missing script method in $labels")
    }

    @Test
    fun `explicit this and super retain the enclosing hierarchy`(): Unit = runBlocking {
        for (target in listOf("this", "super")) {
            val source = """
                class Base { void send(String recipient) {} }
                class Sample extends Base { def run() { $target.send('x') } }
            """.trimIndent()
            val labels = labelsAt(source, "$target.send(")
            assertTrue(labels.any { "recipient" in it }, "Missing $target method in $labels")
        }
    }

    @Test
    fun `ambiguous calls do not borrow local declarations`(): Unit = runBlocking {
        for (call in listOf("missing.send(1)", "this*.send(1)", "def task = { send(1) }")) {
            val source = "class Sample { void send(int unrelated) {}; def run() { $call } }"
            assertTrue(labelsAt(source, "send(1").isEmpty(), call)
        }
    }

    private suspend fun labelsAt(source: String, snippet: String): List<String> {
        val uri = URI.create("file:///Receiver.groovy")
        compile(uri, source)
        return signatureHelpProvider.provideSignatureHelp(uri.toString(), positionAfter(source, snippet))
            .signatures.map { it.label }
    }

    // Helper methods
    private suspend fun compile(uri: URI, source: String) {
        documentProvider.put(uri, source)
        compilationService.compile(uri, source)
    }

    private fun positionAfter(source: String, snippet: String): Position {
        val lines = source.lines()
        lines.forEachIndexed { index, line ->
            if (line.contains(snippet)) {
                val column = line.indexOf(snippet) + snippet.length
                return Position(index, column)
            }
        }
        error("Snippet '$snippet' not found in source")
    }
}
