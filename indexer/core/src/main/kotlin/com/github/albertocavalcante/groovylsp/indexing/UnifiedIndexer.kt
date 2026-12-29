// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovylsp.indexing

import com.github.albertocavalcante.groovyparser.api.AnalysisCompilerPolicy
import com.github.albertocavalcante.groovyparser.api.GroovySourceNesting
import groovy.lang.GroovyClassLoader
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases

class UnifiedIndexer(
    private val writers: List<IndexWriter>,
    private val symbolGenerator: SymbolGenerator = SymbolGenerator(),
) {

    private val logger = KotlinLogging.logger {}

    fun indexDocument(path: String, content: String) {
        writers.forEach { it.visitDocumentStart(path, content) }

        if (GroovySourceNesting.scan(content, MAX_NESTING).exceededAt != null) {
            logger.warn { "Skipping $path: nesting exceeds maximum supported depth ($MAX_NESTING)" }
            writers.forEach { it.visitDocumentEnd() }
            return
        }

        runCatching {
            val config = CompilerConfiguration().also(AnalysisCompilerPolicy::apply)
            // Run in migration mode / lenient if possible, or just standard
            GroovyClassLoader().use { classLoader ->
                val unit = CompilationUnit(config, null, classLoader)
                unit.addSource(path, content)
                unit.compile(Phases.CONVERSION)

                unit.ast.modules.firstOrNull()?.let { module ->
                    visitModule(module)
                }
            }
        }.onFailure { throwable ->
            if (throwable is Error) throw throwable
            logger.warn(throwable) { "Failed to parse $path" }
        }

        writers.forEach { it.visitDocumentEnd() }
    }

    private fun visitModule(module: ModuleNode) {
        for (classNode in module.classes) {
            visitClass(classNode)
        }
    }

    private fun visitClass(classNode: ClassNode) {
        if (!classNode.isSynthetic && classNode.lineNumber > 0 && classNode.columnNumber > 0) {
            val range = toValidRange(
                classNode.lineNumber,
                classNode.columnNumber,
                classNode.lastLineNumber,
                classNode.lastColumnNumber,
            )
            val symbol = symbolGenerator.forClass(classNode)

            writers.forEach {
                // Definition of the class
                it.visitDefinition(range, symbol, false)
            }
        }

        for (method in classNode.methods) {
            visitMethod(classNode, method)
        }
    }

    private fun visitMethod(owner: ClassNode, method: MethodNode) {
        if (method.isSynthetic || method.lineNumber <= 0 || method.columnNumber <= 0) return

        val range = toValidRange(
            method.lineNumber,
            method.columnNumber,
            method.lastLineNumber,
            method.lastColumnNumber,
        )
        val symbol = symbolGenerator.forMethod(owner, method)

        writers.forEach {
            it.visitDefinition(range, symbol, false)
        }

        // Body visiting would go here with a CodeVisitor
        // method.code?.visit(object : CodeVisitorSupport() { ... })
    }

    private fun toValidRange(startLine: Int, startCol: Int, lastLine: Int, lastCol: Int): Range {
        val endLine = if (lastLine >= startLine) lastLine else startLine
        val endCol = when {
            lastLine < startLine -> startCol
            endLine == startLine -> lastCol.coerceAtLeast(startCol)
            else -> lastCol.coerceAtLeast(1)
        }
        return Range(startLine, startCol, endLine, endCol)
    }

    private companion object {
        const val MAX_NESTING = 100
    }
}
