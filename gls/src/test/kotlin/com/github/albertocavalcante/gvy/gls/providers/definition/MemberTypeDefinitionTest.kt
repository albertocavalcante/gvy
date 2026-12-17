// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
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

    @Test
    fun `an unresolved type name does not open a class of another package`(): Unit = runBlocking {
        val otherUri = URI.create("file:///other/Thing.groovy")
        val useUri = URI.create("file:///app/Use.groovy")
        assertTrue(compilationService.compile(otherUri, "package other\n\nclass Thing {}").isSuccess)
        val content = "package app\n\nclass Use {\n    Thing field\n    Missing gone\n}"
        compilationService.compile(useUri, content)
        suspend fun at(line: Int, column: Int) =
            definitionProvider.provideDefinitions(useUri.toString(), Position(line, column)).toList()
                .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

        assertEquals(listOf("Use.groovy:3"), at(3, 5), "an unresolved type keeps the member")
        assertEquals(listOf("Use.groovy:4"), at(4, 5), "a type that exists nowhere keeps the member")
    }

    @Test
    fun `a class of the same package in another file opens`(): Unit = runBlocking {
        val thingUri = URI.create("file:///app/Thing.groovy")
        val useUri = URI.create("file:///app/Use.groovy")
        assertTrue(compilationService.compile(thingUri, "package app\n\nclass Thing {}").isSuccess)
        compilationService.compile(useUri, "package app\n\nclass Use {\n    Thing field\n}")
        val found = definitionProvider.provideDefinitions(useUri.toString(), Position(3, 5)).toList()
            .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

        assertEquals(listOf("Thing.groovy:2"), found)
    }

    @Test
    fun `classes of the same simple name are told apart by package and import`(): Unit = runBlocking {
        assertTrue(
            compilationService.compile(URI.create("file:///a/Lib.groovy"), "package a\n\nclass Lib {}").isSuccess,
        )
        assertTrue(
            compilationService.compile(URI.create("file:///b/Lib.groovy"), "package b\n\nclass Lib {}").isSuccess,
        )
        val inB = URI.create("file:///b/Use.groovy")
        val inC = URI.create("file:///c/Use.groovy")
        compilationService.compile(inB, "package b\n\nclass Use {\n    Lib field\n}")
        compilationService.compile(inC, "package c\n\nimport a.Lib\n\nclass Use {\n    Lib field\n}")
        suspend fun at(uri: URI, line: Int) =
            definitionProvider.provideDefinitions(uri.toString(), Position(line, 5)).toList().map { it.uri }

        assertEquals(listOf("file:///b/Lib.groovy"), at(inB, 3), "the class of the own package")
        assertEquals(listOf("file:///a/Lib.groovy"), at(inC, 5), "the class that is imported")
    }

    @Test
    fun `a link from a type caret selects the type token`(): Unit = runBlocking {
        val uri = URI.create("file:///LinkOrigin.groovy")
        compilationService.compile(uri, "class Lib {}\nclass Use {\n    Lib field\n    void take(Lib input) {}\n}")
        suspend fun origin(line: Int, column: Int) = definitionProvider
            .lookupDefinitionLinks(uri.toString(), Position(line, column)).getOrThrow().single().originSelectionRange

        assertEquals(Range(Position(2, 4), Position(2, 7)), origin(2, 5), "a field type")
        assertEquals(Range(Position(3, 14), Position(3, 17)), origin(3, 15), "a parameter type")
    }

    @Test
    fun `an imported or default-import library field type keeps the member`(): Unit = runBlocking {
        assertTrue(
            compilationService.compile(URI.create("file:///my/Date.groovy"), "package my\n\nclass Date {}").isSuccess,
        )
        val money = "package my\n\nclass BigDecimal {}"
        assertTrue(compilationService.compile(URI.create("file:///my/BigDecimal.groovy"), money).isSuccess)
        val useUri = URI.create("file:///app/Use.groovy")
        val content = "package app\n\nimport java.util.Date\n\nclass Use {\n    Date when\n    BigDecimal amount\n}"
        compilationService.compile(useUri, content)
        suspend fun at(line: Int) = definitionProvider.provideDefinitions(useUri.toString(), Position(line, 5)).toList()
            .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

        assertEquals(listOf("Use.groovy:5"), at(5), "an imported JDK class")
        assertEquals(listOf("Use.groovy:6"), at(6), "a default-import JDK class")
    }

    @Test
    fun `two fields declared with one type navigate to the class`(): Unit = runBlocking {
        val uri = URI.create("file:///Shared.groovy")
        compilationService.compile(uri, "class Lib {}\nclass Use {\n    Lib a, b\n}")
        val found = definitionProvider.provideDefinitions(uri.toString(), Position(2, 5)).toList()
            .map { it.range.start.line }

        assertEquals(listOf(0), found)
    }
}
