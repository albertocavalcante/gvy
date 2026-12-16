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
        // The call typed so far, and the parameter that should be active for it.
        val openCalls = listOf(
            "pick(1, " to 1,
            "pick(1, 2, " to 2,
            "pick(new HashMap<String, Integer>(), " to 1,
            "pick(max(1, 2), [3, 4], " to 2,
            "pick('a, b', " to 1,
            "pick(1, /* first */ " to 1,
            "pick(1,\n        " to 1,
        )
        openCalls.forEachIndexed { index, (openCall, parameter) ->
            val uri = URI.create("file:///SignatureHelpOpenArguments$index.groovy")
            val source = "class Example {\n" +
                "    int pick(a) { 1 }\n    int pick(a, b) { 2 }\n    int pick(a, b, c) { 3 }\n" +
                "    def run(String text) {\n        $openCall\n        return text\n    }\n}\n"
            documents.put(uri, source, version = DocumentVersion.of(1))
            val caret = source.indexOf(openCall) + openCall.length
            val before = source.substring(0, caret)

            val help = provider.provideSignatureHelp(
                uri.toString(),
                Position(before.count { it == '\n' }, before.length - before.lastIndexOf('\n') - 1),
            )

            assertEquals(parameter, help.activeParameter, openCall)
            assertEquals(parameter + 1, help.signatures[help.activeSignature].parameters.size, openCall)
        }
    }

    @Test
    fun `named arguments are one argument of a recovered call`(): Unit = runTest {
        val uri = URI.create("file:///SignatureHelpOpenNamedArguments.groovy")
        val source = "class Example {\n" +
            "    int pick(Map options, int count) { 1 }\n    int pick(Map options, int count, int more) { 2 }\n" +
            "    def run() {\n        pick(a: 1, b: 2, \n    }\n}\n"
        documents.put(uri, source, version = DocumentVersion.of(1))

        val help = provider.provideSignatureHelp(uri.toString(), positionAfter(source, "b: 2, "))

        assertEquals("int pick(Map options, int count)", help.signatures[help.activeSignature].label)
        assertEquals(1, help.activeParameter)
    }

    @Test
    fun `the parsing copy puts the placeholder where the next argument starts`() {
        assertEquals("def run() {\n    twice(1, null)\n}\n", parsingCopy("twice(1, "))
        assertEquals("def run() {\n    outer(a, inner(b, null))\n}\n", parsingCopy("outer(a, inner(b, ", after = "))"))
        assertEquals("def run() {\n    twice(1, // one\n    null)\n}\n", parsingCopy("twice(1, // one\n    "))
        assertEquals("def run() {\n    twice(1, /* one */ null)\n}\n", parsingCopy("twice(1, /* one */ "))
    }

    @Test
    fun `no parsing copy is made when the caret is not where an argument starts`() {
        assertNull(parsingCopy("twice(1, 2"), "inside an argument")
        assertNull(parsingCopy("def xs = [1, "), "inside a list")
        assertNull(parsingCopy("twice(1, '''open,\n    ", after = "\n''')"), "inside a string")
        assertNull(parsingCopy("if (a, "), "not a call")
        assertNull(parsingCopy("twice(1, // later "), "inside a line comment")
    }

    @Test
    fun `the parsing copy closes an open call and leaves the following lines alone`() {
        val source = "def run() {\n    twice(\n    def later = [1]\n}\n"

        val copy = IncompleteCallRecovery.parsingCopy(source, Position(1, 10), tokenIndex = null)

        assertEquals("def run() {\n    twice(null)\n    def later = [1]\n}\n", copy)
    }

    @Test
    fun `no parsing copy is made when code follows the caret on its line or the rest does not balance`() {
        val codeOnTheLine = "def run() {\n    twice( + other\n}\n"
        val unbalancedRest = "def run() {\n    twice(\n    def later = [1\n}\n"

        assertNull(IncompleteCallRecovery.parsingCopy(codeOnTheLine, Position(1, 10), tokenIndex = null))
        assertNull(IncompleteCallRecovery.parsingCopy(unbalancedRest, Position(1, 10), tokenIndex = null))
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

        val copy = IncompleteCallRecovery.parsingCopy(source, Position(2, 14), tokenIndex = null)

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

    /** The copy for a caret after [before] inside a method body; [after] follows the caret. */
    private fun parsingCopy(before: String, after: String = ""): String? {
        val upToCaret = "def run() {\n    $before"
        val position = Position(upToCaret.count { it == '\n' }, upToCaret.length - upToCaret.lastIndexOf('\n') - 1)
        return IncompleteCallRecovery.parsingCopy("$upToCaret$after\n}\n", position, tokenIndex = null)
    }

    private fun positionAfter(source: String, snippet: String): Position {
        val lineIndex = source.lines().indexOfFirst { snippet in it }
        check(lineIndex >= 0) { "Snippet '$snippet' not found" }
        val line = source.lines()[lineIndex]
        return Position(lineIndex, line.indexOf(snippet) + snippet.length)
    }
}
