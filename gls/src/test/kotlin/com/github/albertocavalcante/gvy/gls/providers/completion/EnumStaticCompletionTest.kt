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
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

/** An enum class offers the `values()` and `valueOf(String)` the compiler generates for it (#2646). */
class EnumStaticCompletionTest {
    private val compilation = GroovyCompilationService()
    private val resolver = SemanticTypeResolver(compilation.classpathService.getTypeSolver())
    private val color = "enum Color { RED, GREEN }"

    @TempDir
    lateinit var workspace: Path

    @AfterEach
    fun close() {
        compilation.clearCaches()
    }

    @Test
    fun `an enum declared in the same file offers its constants and generated methods`(): Unit = runBlocking {
        val items = staticMembers("package demo\n$color\n")

        assertEquals(listOf("GREEN", "RED"), items.filter { it.kind != CompletionItemKind.Method }.map { it.label })
        assertEquals(listOf("Color valueOf(String)", "Color[] values()"), generated(items))
    }

    @Test
    fun `an enum declared in another file offers its constants and generated methods`(): Unit = runBlocking {
        val sourceRoot = Files.createDirectories(workspace.resolve("src"))
        val file = Files.createDirectories(sourceRoot.resolve("palette")).resolve("Color.groovy")
        Files.writeString(file, "package palette\n$color\n")
        compilation.updateWorkspaceModel(workspace, emptyList(), listOf(sourceRoot))
        check(compilation.compile(file.toUri(), Files.readString(file)).isSuccess)

        val items = staticMembers("package demo\nimport palette.Color\n", sourceRoot.resolve("demo/Use.groovy").toUri())

        assertEquals(listOf("GREEN", "RED"), items.filter { it.kind != CompletionItemKind.Method }.map { it.label })
        assertEquals(listOf("Color valueOf(String)", "Color[] values()"), generated(items))
    }

    @Test
    fun `a nested enum is named by its source name, not its binary name`(): Unit = runBlocking {
        val items = staticMembers("package demo\nimport demo.Outer.Color\nclass Outer { $color }\n")

        assertEquals(listOf("Outer.Color valueOf(String)", "Outer.Color[] values()"), generated(items))
    }

    @Test
    fun `an enum from the classpath keeps one of each generated method`(): Unit = runBlocking {
        val items = staticMembers("package demo\nimport java.time.DayOfWeek as Color\n")

        assertEquals(listOf("DayOfWeek valueOf(String)", "DayOfWeek[] values()"), generated(items))
    }

    @Test
    fun `an overload the enum declares is offered beside the generated method`(): Unit = runBlocking {
        val items = staticMembers("package demo\nenum Color { RED; static String values(int skip) { '' } }\n")

        assertEquals(listOf("Color[] values()", "String values(int skip)"), generated(items).filter { "values" in it })
    }

    private fun generated(items: List<CompletionItem>): List<String> = items
        .filter { it.kind == CompletionItemKind.Method && it.label in setOf("values", "valueOf") }
        .map { it.detail.orEmpty() }
        .filterNot { "Class" in it }
        .sorted()

    private suspend fun staticMembers(
        head: String,
        uri: URI = URI.create("file:///demo/Use.groovy"),
    ): List<CompletionItem> {
        val upToCaret = "${head}class Use {\n    void run() {\n        Color."
        val caretLine = upToCaret.lines()
        return CompletionProvider.getContextualCompletions(
            uri = uri.toString(),
            line = caretLine.lastIndex,
            character = caretLine.last().length,
            compilationService = compilation,
            semanticResolver = resolver,
            content = "$upToCaret\n    }\n}\n",
        ).sortedBy { it.label }
    }
}
