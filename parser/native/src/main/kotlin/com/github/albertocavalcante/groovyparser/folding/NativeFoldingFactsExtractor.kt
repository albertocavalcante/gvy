// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.folding

import com.github.albertocavalcante.groovyparser.api.model.CommentFact
import com.github.albertocavalcante.groovyparser.api.model.DocumentFoldingFacts
import com.github.albertocavalcante.groovyparser.api.model.Position
import com.github.albertocavalcante.groovyparser.api.model.Range
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.isScriptSafe
import groovyjarjarantlr4.v4.runtime.CharStreams
import groovyjarjarantlr4.v4.runtime.Token
import org.apache.groovy.parser.antlr4.GroovyLangLexer
import org.apache.groovy.parser.antlr4.GroovyLexer
import org.apache.groovy.parser.antlr4.GroovySyntaxError
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import java.net.URI
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Native compiler adapter that projects Groovy AST nodes and Parrot lexer comment tokens into compiler-free
 * [DocumentFoldingFacts] (#2880, #2882).
 *
 * Keeps all `org.codehaus.groovy.*` and `org.apache.groovy.parser.antlr4.*` dependencies inside `:parser:native`.
 */
object NativeFoldingFactsExtractor {

    /**
     * Extracts folding facts for nodes belonging to [uri] and comment tokens lexed from [source].
     *
     * Only module-level class declaration identities represent class bodies, because `ClassNode.equals` is name-based
     * and the AST tracker also holds type references in imports, headers, and field declarations.
     */
    fun extract(
        uri: URI,
        source: String,
        model: GroovyAstModel,
        checkCancelled: () -> Unit = {},
    ): DocumentFoldingFacts {
        val declarations = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
        model.getAllClassNodes().forEach { classNode ->
            checkCancelled()
            if (model.getUri(classNode) == uri) {
                declarations.add(classNode)
            }
        }

        val structuralRanges = mutableListOf<Range>()
        val importRanges = mutableListOf<Range>()

        for (node in model.getNodes(uri)) {
            checkCancelled()
            val range = node.takeIf { isOwnedForFolding(it, uri, model, declarations) }?.toSyntaxRange()
            if (range != null) {
                when {
                    node is ImportNode -> importRanges.add(range)
                    isFoldableStructure(node) -> structuralRanges.add(range)
                }
            }
        }

        val comments = extractComments(source, checkCancelled)
        return DocumentFoldingFacts(
            structuralRanges = structuralRanges,
            importRanges = importRanges,
            comments = comments,
        )
    }

    private fun isOwnedForFolding(
        node: ASTNode,
        uri: URI,
        model: GroovyAstModel,
        declarations: Set<ClassNode>,
    ): Boolean = model.getUri(node) == uri && (node !is ClassNode || node in declarations)

    private fun isFoldableStructure(node: ASTNode): Boolean = when (node) {
        is MethodNode,
        is BlockStatement,
        is ClosureExpression,
        -> true
        is ClassNode -> !node.isScriptSafe()
        else -> false
    }

    private fun ASTNode.toSyntaxRange(): Range? {
        val hasValidStart = lineNumber >= 1 && columnNumber >= 1
        val hasValidEnd = lastLineNumber >= 1 && lastColumnNumber >= 1
        if (!hasValidStart || !hasValidEnd) return null
        return Range(
            start = Position(line = lineNumber, column = columnNumber),
            end = Position(line = lastLineNumber, column = lastColumnNumber),
        )
    }

    private fun extractComments(source: String, checkCancelled: () -> Unit): List<CommentFact> {
        checkCancelled()
        val lexer = GroovyLangLexer(CharStreams.fromString(source))
        lexer.removeErrorListeners()
        val comments = mutableListOf<CommentFact>()
        try {
            while (true) {
                checkCancelled()
                val token = lexer.nextToken()
                if (token.type == Token.EOF) break
                toCommentFact(token, lexer.vocabulary.getSymbolicName(token.type))?.let(comments::add)
            }
        } catch (_: GroovySyntaxError) {
            // Retain proven comments before malformed input; cancellation and fatal errors propagate.
        }
        return comments
    }

    private fun toCommentFact(token: Token, symbolicName: String?): CommentFact? {
        val text =
            token.takeIf { it.type == GroovyLexer.NL || symbolicName == "DELIMITED_COMMENT" }?.text ?: return null
        val isBlock = when {
            text.startsWith("/*") && text.endsWith("*/") -> true
            text.startsWith("//") || text.startsWith("#!") -> false
            else -> return null
        }
        return CommentFact(
            start = Position(line = token.line, column = token.charPositionInLine + 1),
            text = text,
            isBlock = isBlock,
        )
    }
}
