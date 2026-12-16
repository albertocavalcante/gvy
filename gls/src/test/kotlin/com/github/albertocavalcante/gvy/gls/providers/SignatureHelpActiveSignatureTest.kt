// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.ParameterInformation
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureInformation
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals

/** The active signature is the first overload that can take the arguments written so far (#2647). */
class SignatureHelpActiveSignatureTest {
    private val compilation = GroovyCompilationService()
    private val documents = DocumentProvider()
    private val provider = SignatureHelpProvider(
        compilation,
        documents,
        SemanticTypeResolver(compilation.classpathService.getTypeSolver()),
    )
    private val uri = URI.create("file:///ActiveSignature.groovy")
    private val source = """
        class Picker {
            def pick(int a) {}
            def pick(int a, int b) {}
            def pick(int a, int b, int c) {}
            def none() {}
            def none(int a) {}
            def join(String first) {}
            def join(String... parts) {}
            def run() {
                pick(1)
                pick(1, 2)
                pick(1, 2, 3)
                pick(7, )
                this.none()
                join('a', 'b', 'c')
            }
        }
    """.trimIndent()

    @Test
    fun `the active signature has room for the argument at the caret`(): Unit = runTest {
        assertEquals(1, activeParameterCount(after = "pick(1"), "first argument of a one-argument call")
        assertEquals(2, activeParameterCount(after = "pick(1, "), "second argument")
        assertEquals(3, activeParameterCount(after = "pick(1, 2, "), "third argument")
        assertEquals(2, activeParameterCount(after = "pick(7, "), "second argument not written yet")
    }

    @Test
    fun `a varargs signature takes any number of arguments`(): Unit = runTest {
        val help = helpAt(positionAfter("join('a', 'b', "))

        assertEquals("String... parts", help.signatures[help.activeSignature].parameters.single().label.left)
    }

    @Test
    fun `an open call without arguments keeps the first signature, as the closed call does`(): Unit = runTest {
        val open = "class Open {\n    def none() {}\n    def none(int a) {}\n    def run() {\n        none(\n    }\n}"
        val openUri = URI.create("file:///OpenCall.groovy")
        documents.put(openUri, open)

        val help = provider.provideSignatureHelp(openUri.toString(), Position(4, "        none(".length))

        assertEquals(2, help.signatures.size)
        assertEquals(0, help.activeSignature)
    }

    @Test
    fun `the active signature has room for every argument already written`(): Unit = runTest {
        val line = source.lines().indexOfFirst { "pick(1, 2, 3)" in it }
        val help = helpAt(Position(line, source.lines()[line].indexOf('(') + 1))

        assertEquals(0, help.activeParameter)
        assertEquals(3, help.signatures[help.activeSignature].parameters.size)
    }

    @Test
    fun `a call without arguments keeps the first signature`(): Unit = runTest {
        val help = helpAt(positionAfter("this.none("))

        assertEquals(0, help.activeSignature)
    }

    @Test
    fun `a signature fits by parameter count or by a trailing varargs parameter`() {
        val signatures = listOf(signature("int a"), signature("String... parts"), signature("int a", "int b"))

        assertEquals(0, activeSignatureIndex(signatures, argumentsNeeded = 0))
        assertEquals(0, activeSignatureIndex(signatures, argumentsNeeded = 1))
        assertEquals(1, activeSignatureIndex(signatures, argumentsNeeded = 2))
        assertEquals(1, activeSignatureIndex(signatures, argumentsNeeded = 5))
    }

    @Test
    fun `a default value that spells three dots is not varargs`() {
        val signatures = listOf(signature("String s = \"...\""), signature("int a", "int b"))

        assertEquals(1, activeSignatureIndex(signatures, argumentsNeeded = 2))
    }

    @Test
    fun `a call needs room for its written arguments and the one at the caret`() {
        assertEquals(0, argumentsNeeded(writtenArguments = 0, activeParameter = 0))
        assertEquals(1, argumentsNeeded(writtenArguments = 1, activeParameter = 0))
        assertEquals(2, argumentsNeeded(writtenArguments = 1, activeParameter = 1))
        assertEquals(3, argumentsNeeded(writtenArguments = 3, activeParameter = 0))
    }

    @Test
    fun `when no signature fits, the one with the most parameters is active`() {
        val signatures = listOf(signature("int a"), signature("int a", "int b"), signature())

        assertEquals(1, activeSignatureIndex(signatures, argumentsNeeded = 3))
        assertEquals(0, activeSignatureIndex(emptyList(), argumentsNeeded = 1))
    }

    private fun signature(vararg parameters: String) = SignatureInformation("m(${parameters.joinToString()})").apply {
        this.parameters = parameters.map { ParameterInformation(it) }
    }

    private suspend fun activeParameterCount(after: String): Int {
        val help = helpAt(positionAfter(after))
        return help.signatures[help.activeSignature].parameters.size
    }

    private suspend fun helpAt(position: Position): SignatureHelp {
        documents.put(uri, source)
        compilation.compile(uri, source)
        return provider.provideSignatureHelp(uri.toString(), position)
    }

    private fun positionAfter(snippet: String): Position {
        val line = source.lines().indexOfFirst { snippet in it }
        return Position(line, source.lines()[line].indexOf(snippet) + snippet.length)
    }
}
