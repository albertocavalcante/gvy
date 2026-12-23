// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

/**
 * The workspace class locator (#1425) attributes only the files it added as failing sources. A broken file Groovy
 * finds by its own name lookup is not the locator's: excluding it as located would cost a recompile.
 */
class WorkspaceClassLocatorTest {
    @TempDir
    lateinit var src: Path

    @Test
    fun `a broken source found by file name is not excluded as a located source`() {
        Files.writeString(src.resolve("Helper.groovy"), "class Helper {\n") // unbalanced: fails to parse
        val spec = src.resolve("TableSpec.groovy")
        val content = "class TableSpec extends Helper {}\n"
        Files.writeString(spec, content)

        // No workspace sources: only the locator could attribute Helper.groovy, and it never added it.
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = spec.toUri(),
                content = content,
                sourceRoots = listOf(src),
                parseMode = ParseMode.MINIMAL,
                workspaceClassLocator = { emptyList() },
            ),
        )

        assertEquals(emptyList(), result.outcome.excludedSources.map { it.source })
    }

    /**
     * Groovy finds `Circle.groovy` by its name, then asks for `Circle$String` while it resolves that file. The locator
     * must not answer with the file again: Groovy expects a new source and gives up on `Circle`.
     */
    @Test
    fun `a class found by file name resolves when its file names other types`() {
        val circle = src.resolve("Circle.groovy")
        Files.writeString(circle, "class Circle {\n    String label() { 'round' }\n}\n")
        val uses = src.resolve("Uses.groovy")
        val content = "class Uses {\n    def run() { new Circle().label() }\n}\n"
        Files.writeString(uses, content)

        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = uses.toUri(),
                content = content,
                sourceRoots = listOf(src),
                compilePhase = Phases.CANONICALIZATION,
                parseMode = ParseMode.MINIMAL,
                workspaceClassLocator = { name -> if (name == "Circle") listOf(circle) else emptyList() },
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
    }

    /** The same question about a class whose file was in the compile from the start, under any name. */
    @Test
    fun `a workspace source is not added again by the locator`() {
        val shapes = src.resolve("Shapes.groovy")
        Files.writeString(shapes, "class Circle {\n    String label() { 'round' }\n}\n")
        val uses = src.resolve("Uses.groovy")
        val content = "class Uses {\n    def run() { new Circle().label() }\n}\n"
        Files.writeString(uses, content)

        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = uses.toUri(),
                content = content,
                sourceRoots = listOf(src),
                workspaceSources = listOf(shapes),
                compilePhase = Phases.CANONICALIZATION,
                workspaceClassLocator = { name -> if (name == "Circle") listOf(shapes) else emptyList() },
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertEquals(2, result.compilationUnit.iterator().asSequence().count())
    }

    /** Another file declaring the class must not join the compile either: it would be a duplicate definition. */
    @Test
    fun `a second file declaring a class already in the compile is not added`() {
        val circle = src.resolve("Circle.groovy")
        Files.writeString(circle, "class Circle {\n    String label() { 'round' }\n}\n")
        val copy = src.resolve("Copy.groovy")
        Files.writeString(copy, "class Circle {\n    String label() { 'copied' }\n}\n")
        val uses = src.resolve("Uses.groovy")
        val content = "class Uses {\n    def run() { new Circle().label() }\n}\n"
        Files.writeString(uses, content)

        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = uses.toUri(),
                content = content,
                sourceRoots = listOf(src),
                compilePhase = Phases.CANONICALIZATION,
                parseMode = ParseMode.MINIMAL,
                workspaceClassLocator = { name -> if (name == "Circle") listOf(circle, copy) else emptyList() },
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertEquals(emptyList(), result.outcome.excludedSources.map { it.source })
        assertEquals(2, result.compilationUnit.iterator().asSequence().count())
    }

    /** A class past the cap of located files gets an empty stub, and stays reported as cut off. */
    @Test
    fun `a class past the cap is reported although its stub declares it`() {
        val cap = LocatingClassNodeResolver.MAX_LOCATED_SOURCES
        val files = (0..cap).associate { link ->
            val file = src.resolve("Link$link.groovy")
            Files.writeString(file, "class C$link extends C${link + 1} {\n    String s\n}\n")
            "C$link" to file
        }
        val spec = src.resolve("TableSpec.groovy")
        val content = "class TableSpec extends C0 {}\n"
        Files.writeString(spec, content)

        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = spec.toUri(),
                content = content,
                sourceRoots = listOf(src),
                compilePhase = Phases.CANONICALIZATION,
                parseMode = ParseMode.MINIMAL,
                workspaceClassLocator = { name -> listOfNotNull(files[name]) },
            ),
        )

        assertEquals(listOf("C$cap"), result.outcome.unlocatedClasses)
        assertEquals(listOf("C$cap"), result.outcome.stubbedClasses)
        assertEquals(emptyList(), result.outcome.excludedSources.map { it.source })
    }

    /** `$` is legal in a class name, so what looks like a nested class can be a top-level one. */
    @Test
    fun `a top-level class with a dollar in its name is located`() {
        val part = src.resolve("Parts.groovy")
        Files.writeString(part, "class Dollar\$Part {}\n")
        val uses = src.resolve("Uses.groovy")
        val content = "class Uses {\n    def run() { new Dollar\$Part() }\n}\n"
        Files.writeString(uses, content)

        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = uses.toUri(),
                content = content,
                sourceRoots = listOf(src),
                compilePhase = Phases.CANONICALIZATION,
                parseMode = ParseMode.MINIMAL,
                workspaceClassLocator = { name -> if (name == "Dollar\$Part") listOf(part) else emptyList() },
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
    }
}
