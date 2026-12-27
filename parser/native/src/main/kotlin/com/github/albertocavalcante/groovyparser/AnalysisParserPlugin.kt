// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.api.DeclaredVarargs
import org.apache.groovy.parser.antlr4.Antlr4ParserPlugin
import org.apache.groovy.parser.antlr4.AstBuilder
import org.apache.groovy.parser.antlr4.GroovyParser
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.control.ParserPlugin
import org.codehaus.groovy.control.ParserPluginFactory
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.syntax.Reduction

/** Groovy's parser, building the AST with [AnalysisAstBuilder]. */
internal class AnalysisParserPluginFactory(val work: CompilationWorkRecorder) : ParserPluginFactory() {
    override fun createParserPlugin(): ParserPlugin = AnalysisParserPlugin(work)
}

private class AnalysisParserPlugin(private val work: CompilationWorkRecorder) : Antlr4ParserPlugin() {
    override fun buildAST(sourceUnit: SourceUnit, classLoader: ClassLoader?, cst: Reduction?): ModuleNode {
        work.started()
        val config = sourceUnit.configuration
        val result = AnalysisAstBuilder(
            sourceUnit,
            config.isGroovydocEnabled,
            config.isRuntimeGroovydocEnabled,
        ).buildAST()
        work.completed(sourceUnit)
        return result
    }
}

/**
 * Groovy's AST builder, without the parse state it leaves behind.
 *
 * Groovy stores each parameter's parse context and modifier manager on the parameter, to read them back while it
 * builds a record's header. They are never removed. The context leads to the file's whole parse tree, the manager to
 * the builder, its parser and every token, so one retained parameter kept all of it: most of the memory of a
 * retained AST (#3133). Every parameter that gets them comes from [visitFormalParameter], so they are remembered
 * there and cleaned when the module is complete.
 */
internal open class AnalysisAstBuilder(source: SourceUnit, groovydoc: Boolean, runtimeGroovydoc: Boolean) :
    AstBuilder(source, groovydoc, runtimeGroovydoc) {
    private val parameters = mutableListOf<Parameter>()

    override fun visitFormalParameter(ctx: GroovyParser.FormalParameterContext): Parameter {
        val parameter = super.visitFormalParameter(ctx)
        if (ctx.ELLIPSIS() != null) parameter.putNodeMetaData(DeclaredVarargs, DeclaredVarargs)
        parameters.add(parameter)
        return parameter
    }

    override fun buildAST(): ModuleNode = try {
        super.buildAST()
    } finally {
        parameters.forEach { parameter -> PARSE_STATE_KEYS.forEach(parameter::removeNodeMetaData) }
        parameters.clear()
    }

    private companion object {
        /** `AstBuilder.PARAMETER_CONTEXT` and `AstBuilder.PARAMETER_MODIFIER_MANAGER`, which are private. */
        val PARSE_STATE_KEYS = listOf("_PARAMETER_CONTEXT", "_PARAMETER_MODIFIER_MANAGER")
    }
}
