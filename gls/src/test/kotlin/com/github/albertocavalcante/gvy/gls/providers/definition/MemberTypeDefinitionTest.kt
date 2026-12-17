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

/** Go to definition from the type a field or a parameter declares (#1532). */
class MemberTypeDefinitionTest {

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

    @Test
    fun `a field or parameter type navigates to its class and the names to their members`(): Unit = runBlocking {
        val content = """
            class Lib {}
            class Use {
                Lib field
                Lib build(Lib input) { input }
            }
        """.trimIndent()
        val uri = URI.create("file:///MemberTypes.groovy")
        compilationService.compile(uri, content)
        suspend fun lineOfDefinitionAt(line: Int, column: Int) =
            definitionProvider.provideDefinitions(uri.toString(), Position(line, column)).toList()
                .map { it.range.start.line }

        assertEquals(listOf(0), lineOfDefinitionAt(2, 5), "the type of a field")
        assertEquals(listOf(0), lineOfDefinitionAt(3, 15), "the type of a parameter")
        assertEquals(listOf(2), lineOfDefinitionAt(2, 9), "the name of a field is the field")
        assertEquals(listOf(3), lineOfDefinitionAt(3, 19), "the name of a parameter is the parameter")
        assertEquals(listOf(3), lineOfDefinitionAt(3, 27), "a use of the parameter is the parameter")
    }

    @Test
    fun `a field or parameter type navigates to a class of another file`(): Unit = runBlocking {
        val libUri = URI.create("file:///app/Lib.groovy")
        val useUri = URI.create("file:///app/Use.groovy")
        assertTrue(compilationService.compile(libUri, "package app\n\nclass Lib {}").isSuccess)
        val content = """
            package app

            class Use {
                Lib field
                Lib build(Lib input) { input }
            }
        """.trimIndent()
        compilationService.compile(useUri, content)
        suspend fun at(line: Int, column: Int) =
            definitionProvider.provideDefinitions(useUri.toString(), Position(line, column)).toList()
                .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

        assertEquals(listOf("Lib.groovy:2"), at(3, 5), "the type of a field")
        assertEquals(listOf("Lib.groovy:2"), at(4, 15), "the type of a parameter")
        assertEquals(listOf("Use.groovy:3"), at(3, 9), "the name of a field is the field")
        assertEquals(listOf("Use.groovy:4"), at(4, 19), "the name of a parameter is the parameter")
    }

    @Test
    fun `a field type that names a library class does not open a workspace class of the same simple name`(): Unit =
        runBlocking {
            val ownUri = URI.create("file:///my/Date.groovy")
            val useUri = URI.create("file:///app/Use.groovy")
            assertTrue(compilationService.compile(ownUri, "package my\n\nclass Date {}").isSuccess)
            val content = """
                package app

                class Use {
                    java.util.Date qualified
                    Date plain
                    void take(java.util.Date qualifiedParameter, Date plainParameter) {}
                }
            """.trimIndent()
            compilationService.compile(useUri, content)
            suspend fun ownDateAt(line: Int, word: String) = definitionProvider
                .provideDefinitions(useUri.toString(), Position(line, content.lines()[line].indexOf(word) + 1))
                .toList().filter { it.uri.endsWith("my/Date.groovy") }

            assertEquals(emptyList<Any>(), ownDateAt(3, "Date"), "a qualified field type")
            assertEquals(emptyList<Any>(), ownDateAt(4, "Date"), "a field type that is a default import")
            assertEquals(emptyList<Any>(), ownDateAt(5, "Date qualifiedParameter"), "a qualified parameter type")
            assertEquals(emptyList<Any>(), ownDateAt(5, "Date plainParameter"), "a plain parameter type")
        }
}
