// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.typedefinition

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TypeDefinitionParams
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TypeDefinitionProviderTest {
    private val testUri = URI.create("file:///test.groovy")

    @Test
    fun `typeDefinitions returns empty list when no compilation context`(): Unit = runBlocking {
        val provider = TypeDefinitionProvider(
            semanticResolver = mockk<SemanticTypeResolver>(relaxed = true),
            contextProvider = { _: URI -> null },
            compilationService = GroovyCompilationService(),
        )
        val params = TypeDefinitionParams(TextDocumentIdentifier(testUri.toString()), Position(5, 10))

        assertTrue(provider.typeDefinitions(params).isEmpty())
    }

    @Test
    fun `typeDefinitions resolves after a supplementary character on the line`(): Unit = runBlocking {
        val compilationService = GroovyCompilationService()
        val uri = URI.create("file:///TypeEmoji.groovy")
        val source = "class Foo {}\ndef s = '\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00'; Foo f = new Foo(); println f"
        assertTrue(compilationService.compile(uri, source).isSuccess)
        val provider = TypeDefinitionProvider(
            semanticResolver = SemanticTypeResolver(compilationService.classpathService.getTypeSolver()),
            contextProvider = { compilationService.createContextWithSource(it) },
            compilationService = compilationService,
        )
        val position = Position(1, source.lines()[1].lastIndexOf('f'))
        val params = TypeDefinitionParams(TextDocumentIdentifier(uri.toString()), position)

        assertEquals(listOf(0), provider.typeDefinitions(params).map { it.range.start.line })
    }

    @Test
    fun `typeDefinitions returns a UTF-16 range after supplementary characters on the class line`(): Unit =
        runBlocking {
            // The emoji pair and "abcd" occupy the same UTF-16 columns, but Groovy counts the emoji as two columns.
            suspend fun rangeFor(name: String, filler: String): Range {
                val compilationService = GroovyCompilationService()
                val uri = URI.create("file:///$name.groovy")
                val source = "def s = '$filler'; class Foo {}\nFoo f = new Foo(); println f"
                assertTrue(compilationService.compile(uri, source).isSuccess)
                val provider = TypeDefinitionProvider(
                    semanticResolver = SemanticTypeResolver(compilationService.classpathService.getTypeSolver()),
                    contextProvider = { compilationService.createContextWithSource(it) },
                    compilationService = compilationService,
                )
                val position = Position(1, source.lines()[1].lastIndexOf('f'))
                val params = TypeDefinitionParams(TextDocumentIdentifier(uri.toString()), position)
                return provider.typeDefinitions(params).single().range
            }

            assertEquals(rangeFor("ascii", "abcd"), rangeFor("emoji", "\uD83D\uDE00\uD83D\uDE00"))
        }

    private val order = "package shop\nclass Order { }"
    private val use =
        "package shop\nclass Use {\n    void run() {\n        Order typed = null\n        println typed\n    }\n}"

    private suspend fun workspace(
        vararg files: Pair<String, String>,
    ): Pair<GroovyCompilationService, TypeDefinitionProvider> {
        val compilationService = GroovyCompilationService()
        files.forEach { (name, text) ->
            // A file that names a class of another file may not compile cleanly; its AST is still cached.
            compilationService.compile(URI.create("file:///$name"), text)
        }
        return compilationService to TypeDefinitionProvider(
            semanticResolver = SemanticTypeResolver(compilationService.classpathService.getTypeSolver()),
            contextProvider = { compilationService.createContextWithSource(it) },
            compilationService = compilationService,
        )
    }

    private fun answers(provider: TypeDefinitionProvider, name: String, line: Int, column: Int) = runBlocking {
        provider.typeDefinitions(
            TypeDefinitionParams(TextDocumentIdentifier("file:///$name"), Position(line, column)),
        )
    }

    @Test
    fun `typeDefinitions finds a type declared in another workspace file`(): Unit = runBlocking {
        val (compilationService, provider) = workspace("Order.groovy" to order, "Use.groovy" to use)
        val lines = use.lines()
        val declaration = answers(provider, "Use.groovy", 3, lines[3].indexOf("typed") + 1)
        val usage = answers(provider, "Use.groovy", 4, lines[4].indexOf("typed") + 1)

        assertEquals(listOf("file:///Order.groovy"), declaration.map { it.uri })
        assertEquals(listOf(1), declaration.map { it.range.start.line })
        assertEquals(declaration, usage)
        compilationService.clearCaches()
    }

    @Test
    fun `typeDefinitions still finds a type declared in the same file`(): Unit = runBlocking {
        val source =
            "package shop\nclass Order { }\nclass Use {\n    void run() {\n        Order typed = null\n    }\n}"
        val (compilationService, provider) = workspace("Both.groovy" to source)

        val found = answers(provider, "Both.groovy", 4, source.lines()[4].indexOf("typed") + 1)

        assertEquals(listOf("file:///Both.groovy"), found.map { it.uri })
        assertEquals(listOf(1), found.map { it.range.start.line })
        compilationService.clearCaches()
    }

    @Test
    fun `typeDefinitions for a JDK type answers no location`(): Unit = runBlocking {
        val source = "class Jdk {\n    void run() {\n        String s = ''\n        println s\n    }\n}"
        val (compilationService, provider) = workspace("Jdk.groovy" to source)

        val found = answers(provider, "Jdk.groovy", 2, source.lines()[2].indexOf("s =") + 1)

        assertEquals(emptyList<org.eclipse.lsp4j.Location>(), found)
        compilationService.clearCaches()
    }

    @Test
    fun `typeDefinitions does not answer a workspace class that only shares the simple name`(): Unit = runBlocking {
        val source = "package other\nclass Holder {\n    void run() {\n        java.util.Date d = null\n    }\n}"
        val (compilationService, provider) = workspace(
            "my/Date.groovy" to "package my\nclass Date { }",
            "other/Holder.groovy" to source,
        )

        val found = answers(provider, "other/Holder.groovy", 3, source.lines()[3].indexOf("d =") + 1)

        assertEquals(emptyList<org.eclipse.lsp4j.Location>(), found)
        compilationService.clearCaches()
    }

    @Test
    fun `typeDefinitions answers the class of the requested package among same-name classes`(): Unit = runBlocking {
        val source = "package b\nclass Holder {\n    void run() {\n        Order own = null\n" +
            "        a.Order other = null\n    }\n}"
        val (compilationService, provider) = workspace(
            "a/Order.groovy" to "package a\nclass Order { }",
            "b/Order.groovy" to "package b\nclass Order { }",
            "b/Holder.groovy" to source,
        )
        val lines = source.lines()

        val own = answers(provider, "b/Holder.groovy", 3, lines[3].indexOf("own") + 1)
        val other = answers(provider, "b/Holder.groovy", 4, lines[4].indexOf("other") + 1)

        assertEquals(listOf("file:///b/Order.groovy"), own.map { it.uri })
        assertEquals(listOf("file:///a/Order.groovy"), other.map { it.uri })
        compilationService.clearCaches()
    }

    @Test
    fun `typeDefinitions for an array of a workspace type`(): Unit = runBlocking {
        val source = "package shop\nclass Holder {\n    void run() {\n        Order[] many = null\n    }\n}"
        val (compilationService, provider) = workspace("Order.groovy" to order, "Holder.groovy" to source)

        val found = answers(provider, "Holder.groovy", 3, source.lines()[3].indexOf("many") + 1)

        assertEquals(listOf("file:///Order.groovy"), found.map { it.uri })
        compilationService.clearCaches()
    }
}
