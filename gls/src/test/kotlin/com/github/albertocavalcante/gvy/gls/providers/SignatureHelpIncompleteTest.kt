// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.source.DocumentVersion
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignatureHelpIncompleteTest {
    private val documents = DocumentProvider()
    private val compilation = GroovyCompilationService(documentProvider = documents)
    private val provider = SignatureHelpProvider(
        compilation,
        documents,
        SemanticTypeResolver(compilation.classpathService.getTypeSolver()),
    )

    @AfterEach
    fun clearCompilationCaches(): Unit = compilation.clearCaches()

    @Test
    fun `signature help uses incomplete current buffer after a different source was compiled for the uri`(): Unit =
        runTest {
            val uri = URI.create("file:///SignatureHelpCurrentSnapshot.groovy")
            val previousSource = """
                class Example {
                    def run() {
                        staleOnly("old")
                    }
                    def staleOnly(String value) {}
                }
            """.trimIndent()
            val currentSource = """
                class Example {
                    def run() {
                        println(
            """.trimIndent()

            documents.put(uri, previousSource, version = DocumentVersion.of(1))
            compilation.compile(uri, previousSource)
            documents.put(uri, currentSource, version = DocumentVersion.of(2))

            val position = positionAfter(currentSource, "println(")
            val result = provider.provideSignatureHelp(uri.toString(), position)
            val labels = result.signatures.map { it.label }

            assertTrue(labels.any { it.startsWith("void println") }, "Expected println signatures, got: $labels")
            assertFalse(labels.any { it.contains("staleOnly") }, "Stale compiled call leaked into help: $labels")
            assertEquals(0, result.activeParameter)
        }

    @Test
    fun `signature help recovers incomplete calls at eof and before class closers`(): Unit = runTest {
        val sources = listOf(
            """
                class Example {
                    def run() {
                        println(
            """.trimIndent(),
            """
                class Example {
                    def run() {
                        println(
                    }
                }
            """.trimIndent(),
        )

        sources.forEachIndexed { index, source ->
            val uri = URI.create("file:///SignatureHelpFreshIncomplete$index.groovy")
            documents.put(uri, source, version = DocumentVersion.of(1))

            val result = provider.provideSignatureHelp(uri.toString(), positionAfter(source, "println("))
            val labels = result.signatures.map { it.label }

            assertTrue(labels.any { it.startsWith("void println") }, "Expected println signatures, got: $labels")
            assertEquals(0, result.activeParameter)
        }
    }

    @Test
    fun `signature help recovers an open call that is followed by more code`(): Unit = runTest {
        fun source(openCall: String) = """
            class Example {
                int twice(int a) { a * 2 }
                int twice(int a, int b) { a * b }
                def run(String text) {
                    $openCall
                    def later = [1, 2].collect { it + 1 }
                    return later
                }
            }
        """.trimIndent()
        val ownUri = URI.create("file:///SignatureHelpOpenOwnCall.groovy")
        val jdkUri = URI.create("file:///SignatureHelpOpenJdkCall.groovy")
        documents.put(ownUri, source("twice("), version = DocumentVersion.of(1))
        documents.put(jdkUri, source("text.substring("), version = DocumentVersion.of(1))

        val own = provider.provideSignatureHelp(ownUri.toString(), positionAfter(source("twice("), "    twice("))
        val jdk = provider.provideSignatureHelp(
            jdkUri.toString(),
            positionAfter(source("text.substring("), "substring("),
        )

        assertEquals(listOf("int twice(int a)", "int twice(int a, int b)"), own.signatures.map { it.label })
        assertEquals(0, own.activeParameter)
        assertTrue(jdk.signatures.any { it.label.startsWith("String substring") }, "got ${jdk.signatures}")
    }

    @Test
    fun `signature help recovers an open call whose first arguments are written`(): Unit = runTest {
        fun source(openCall: String) = """
            class Example {
                int twice(int a) { a * 2 }
                int twice(int a, int b) { a * b }
                def run(String text) {
                    $openCall
                    return text
                }
            }
        """.trimIndent()
        val ownUri = URI.create("file:///SignatureHelpOpenOwnArguments.groovy")
        val jdkUri = URI.create("file:///SignatureHelpOpenJdkArguments.groovy")
        documents.put(ownUri, source("twice(1, "), version = DocumentVersion.of(1))
        documents.put(jdkUri, source("text.substring(1, "), version = DocumentVersion.of(1))

        val own = provider.provideSignatureHelp(ownUri.toString(), positionAfter(source("twice(1, "), "twice(1, "))
        val jdk = provider.provideSignatureHelp(jdkUri.toString(), positionAfter(source("text.substring(1, "), "(1, "))

        assertEquals(1, own.activeParameter)
        assertEquals("int twice(int a, int b)", own.signatures[own.activeSignature].label)
        assertEquals(1, jdk.activeParameter)
        assertEquals(2, jdk.signatures[jdk.activeSignature].parameters.size, "got ${jdk.signatures}")
    }

    @Test
    fun `the repair counts the arguments written before the caret`() {
        assertEquals(0, repaired("twice(")?.argumentIndex)
        assertEquals(1, repaired("twice(1, ")?.argumentIndex)
        assertEquals(2, repaired("twice(max(1, 2), [3, 4],")?.argumentIndex)
        assertEquals(1, repaired("twice('a, b', ")?.argumentIndex)
        assertEquals(1, repaired("outer(a, inner(b, ", after = "))")?.argumentIndex)
        assertEquals("def run() {\n    twice(1, null)\n}\n", repaired("twice(1, ")?.source)
        assertEquals(
            "def run() {\n    outer(a, inner(b, null))\n}\n",
            repaired("outer(a, inner(b, ", after = "))")?.source,
        )
    }

    @Test
    fun `no repair is made when the caret is not where an argument starts`() {
        assertNull(repaired("twice(1, 2"), "inside an argument")
        assertNull(repaired("def xs = [1, "), "inside a list")
        assertNull(repaired("twice(1, 'open, "), "inside a string")
        assertNull(repaired("if (a, "), "not a call")
    }

    @Test
    fun `the parsing copy closes an open call and leaves the following lines alone`() {
        val source = "def run() {\n    twice(\n    def later = [1]\n}\n"

        val copy = IncompleteCallRecovery.repair(source, Position(1, 10), tokenIndex = null)?.source

        assertEquals("def run() {\n    twice(null)\n    def later = [1]\n}\n", copy)
    }

    @Test
    fun `no parsing copy is made when code follows the caret on its line or the rest does not balance`() {
        val codeOnTheLine = "def run() {\n    twice( + other\n}\n"
        val unbalancedRest = "def run() {\n    twice(\n    def later = [1\n}\n"

        assertNull(IncompleteCallRecovery.repair(codeOnTheLine, Position(1, 10), tokenIndex = null)?.source)
        assertNull(IncompleteCallRecovery.repair(unbalancedRest, Position(1, 10), tokenIndex = null)?.source)
    }

    @Test
    fun `an open condition inside a closure does not answer for the enclosing call`(): Unit = runTest {
        val conditions = listOf("if (", "while (", "synchronized (", "def ok = 1 in (")
        conditions.forEachIndexed { index, condition ->
            val uri = URI.create("file:///SignatureHelpOpenCondition$index.groovy")
            val source = "def run(List items) {\n    items.each {\n        $condition\n" +
                "            println 1\n    }\n}\n"
            documents.put(uri, source, version = DocumentVersion.of(1))

            val result = provider.provideSignatureHelp(uri.toString(), Position(2, 8 + condition.length))

            assertTrue(result.signatures.none { "each" in it.label }, "$condition answered ${result.signatures}")
        }
    }

    @Test
    fun `missing closers go on a line of their own, after a final line comment`() {
        val source = "class Example {\n    def run() {\n        twice(\n// done"

        val copy = IncompleteCallRecovery.repair(source, Position(2, 14), tokenIndex = null)?.source

        assertEquals("class Example {\n    def run() {\n        twice(null)\n// done\n}}", copy)
    }

    @Test
    fun `signature help resolves explicit receivers from the transient current module`(): Unit = runTest {
        val uri = URI.create("file:///SignatureHelpCurrentReceiver.groovy")
        val previousSource = """
            class Example {
                def run() {
                    def text = 1
                    text.toString()
                }
            }
        """.trimIndent()
        val currentSource = """
            class Example {
                def run() {
                    def text = "}value{"
                    text.substring(
                }
            }
        """.trimIndent()
        documents.put(uri, previousSource, version = DocumentVersion.of(1))
        compilation.compile(uri, previousSource)
        documents.put(uri, currentSource, version = DocumentVersion.of(2))

        val result = provider.provideSignatureHelp(uri.toString(), positionAfter(currentSource, "substring("))
        val labels = result.signatures.map { it.label }

        assertTrue(
            labels.any { it.startsWith("String substring") },
            "Expected String receiver signatures, got: $labels",
        )
    }

    @Test
    fun `signature help does not recover call shaped text inside comments or strings`(): Unit = runTest {
        val examples = listOf(
            """
                class Example {
                    def run() {
                        "println("
                    }
                }
            """.trimIndent(),
            """
                class Example {
                    def run() {
                        def message = "prefix ${'$'}{'println('}"
                    }
                }
            """.trimIndent(),
            """
                class Example {
                    def run() {
                        // println(
                    }
                }
            """.trimIndent(),
            """
                class Example {
                    def run() {
                        "unclosed println(
            """.trimIndent(),
            "class Example {\n    def run() {\n        \"\"\"unclosed println(\n",
            """
                class Example {
                    def run() {
                        /* unclosed println(
            """.trimIndent(),
            """
                class Example {
                    def run() {
                        /println(/
                    }
                }
            """.trimIndent(),
            """
                class Example {
                    def run() {
                        $/println(/$
                    }
                }
            """.trimIndent(),
        )

        examples.forEachIndexed { index, source ->
            val uri = URI.create("file:///SignatureHelpLiteralContext$index.groovy")
            documents.put(uri, source, version = DocumentVersion.of(1))

            val result = provider.provideSignatureHelp(uri.toString(), positionAfter(source, "println("))

            assertTrue(result.signatures.isEmpty(), "Call shaped text in a literal context must not recover")
        }
    }

    /** The repair for a caret after [before] on a method's only line; [after] follows the caret on that line. */
    private fun repaired(before: String, after: String = ""): IncompleteCallRecovery.RepairedCall? =
        IncompleteCallRecovery.repair("def run() {\n    $before$after\n}\n", Position(1, 4 + before.length), null)

    private fun positionAfter(source: String, snippet: String): Position {
        val lineIndex = source.lines().indexOfFirst { snippet in it }
        check(lineIndex >= 0) { "Snippet '$snippet' not found" }
        val line = source.lines()[lineIndex]
        return Position(lineIndex, line.indexOf(snippet) + snippet.length)
    }
}
