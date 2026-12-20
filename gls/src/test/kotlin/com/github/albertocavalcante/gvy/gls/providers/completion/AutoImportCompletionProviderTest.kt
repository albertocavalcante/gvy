// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.ClassInfo
import com.github.albertocavalcante.gvy.gls.services.ClasspathService
import com.github.albertocavalcante.gvy.gls.utils.ImportUtils
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.SourceUnit
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals

class AutoImportCompletionProviderTest {
    private val uri = URI.create("file:///script.groovy")
    private val compilationService = mockk<GroovyCompilationService> {
        every { symbolIndexingService.findClasses(any()) } returns emptyList()
    }
    private val classpathService = mockk<ClasspathService> {
        coEvery { findClassesByPrefix("ArrayL", any()) } returns listOf(
            ClassInfo("ArrayList", "java.util.ArrayList", "java.util"),
        )
    }

    @Test
    fun `inserts below a shebang with a parsed AST`() {
        val content = "#!/usr/bin/env groovy\nArrayL"
        assertEdit(content, module(content), 1, "\n")
    }

    @Test
    fun `inserts below a shebang without an AST`() {
        val content = "#!groovy\nArrayL"
        assertEdit(content, null, 1, "\n")
    }

    @Test
    fun `preserves CRLF in a completion import edit`() {
        val content = "#!groovy\r\nArrayL"
        assertEdit(content, module(content), 1, "\r\n")
        assertEdit(content, null, 1, "\r\n")
    }

    @Test
    fun `preserves ordinary CRLF file imports at the top`() {
        val content = "ArrayL\r\n"
        assertEdit(content, module(content), 0, "\r\n")
        assertEdit(content, null, 0, "\r\n")
    }

    @Test
    fun `inserts after existing imports below a shebang`() {
        val content = "#!groovy\nimport java.util.Map\nArrayL"
        assertEdit(content, module(content), 2, "\n")
        assertEdit(content, null, 2, "\n")
    }

    @Test
    fun `appends an LF import when the requested line is beyond EOF`() {
        val createEdit = ImportUtils.prepareImportEdit("package foo", Position(1, 0))
        val end = Position(0, 11)

        assertEquals(TextEdit(Range(end, end), "\nimport java.util.ArrayList"), createEdit("java.util.ArrayList"))
    }

    @Test
    fun `appends a CRLF import when the requested line is beyond EOF`() {
        val createEdit = ImportUtils.prepareImportEdit("#!groovy\r\npackage foo", Position(2, 0))
        val end = Position(1, 11)

        assertEquals(TextEdit(Range(end, end), "\r\nimport java.util.ArrayList"), createEdit("java.util.ArrayList"))
    }

    private fun assertEdit(content: String, ast: ModuleNode?, line: Int, eol: String) = runBlocking {
        every { compilationService.getAst(uri) } returns ast
        val edit = AutoImportCompletionProvider.getTypeCompletions(
            "ArrayL",
            uri,
            content,
            compilationService,
            classpathService,
        ).single().additionalTextEdits.single()

        assertEquals(TextEdit(Range(Position(line, 0), Position(line, 0)), "import java.util.ArrayList$eol"), edit)
    }

    private fun module(content: String): ModuleNode = SourceUnit.create("script.groovy", content).run {
        parse()
        completePhase()
        convert()
        ast
    }
}
