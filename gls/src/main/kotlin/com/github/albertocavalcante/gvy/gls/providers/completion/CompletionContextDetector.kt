// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.gls.providers.inferCallReceiver
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.utils.skipSourceTrivia
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.gvy.semantics.receiverOf
import groovyjarjarantlr4.v4.runtime.CharStreams
import groovyjarjarantlr4.v4.runtime.Token
import org.apache.groovy.parser.antlr4.GroovyLangLexer
import org.apache.groovy.parser.antlr4.GroovyLexer
import org.apache.groovy.parser.antlr4.GroovySyntaxError
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.eclipse.lsp4j.Position

private const val DUMMY_IDENTIFIER = CompletionProvider.DUMMY_IDENTIFIER

internal object CompletionContextDetector {

    fun isCleanInsertion(content: String, line: Int, character: Int): Boolean =
        isCleanInsertionPosition(content, line, character)

    fun repairsPreviousLineAssignment(content: String, line: Int): Boolean {
        if (line <= 0) return false
        val index = TextIndex(content)
        val previous = index.lineRange(line - 1) ?: return false
        return endsWithAssignmentOperator(content, index.offsetOf(previous.start), index.offsetOf(previous.end))
    }

    fun insertDummyIdentifier(content: String, line: Int, character: Int, withDef: Boolean): String {
        val index = TextIndex(content)
        val range = index.lineRange(line) ?: return content
        val offset = index.offsetOf(Position(line, character.coerceIn(0, range.end.character)))
        val insertion = if (withDef) "def $DUMMY_IDENTIFIER" else DUMMY_IDENTIFIER
        val copy = StringBuilder(content).insert(offset, insertion)
        if (line > 0) {
            val previous = checkNotNull(index.lineRange(line - 1))
            val start = index.offsetOf(previous.start)
            val end = index.offsetOf(previous.end)
            if (endsWithAssignmentOperator(content, start, end)) copy.insert(end, " null;")
        }
        return copy.toString()
    }

    fun constructorCompletionCopy(index: TextIndex, position: Position, checkCancelled: () -> Unit = {}): String? =
        ConstructorCompletionRecovery.repair(index, position, checkCancelled)

    fun findEnclosingMethodCall(node: ASTNode?, astModel: GroovyAstModel): MethodCallExpression? {
        var current: ASTNode? = node
        while (current != null) {
            if (current is MethodCallExpression) {
                return current
            }
            current = astModel.getParent(current)
        }
        return null
    }

    fun findNodeAtOrBefore(
        astModel: GroovyAstModel,
        uri: java.net.URI,
        content: String,
        line: Int,
        character: Int,
    ): ASTNode? {
        val lines = content.split('\n')
        if (lines.isEmpty()) return null

        val clampedLine = line.coerceIn(0, lines.lastIndex)
        val clampedChar = character.coerceAtLeast(0)
        val direct = astModel.getNodeAt(uri, clampedLine, clampedChar)
        if (direct != null) return direct

        return findNodeBefore(astModel, uri, lines, clampedLine, clampedChar - 1)
    }

    fun detectCompletionContext(
        nodeAtCursor: ASTNode?,
        astModel: GroovyAstModel,
        semantics: GroovySemantics,
        moduleNode: ModuleNode?,
    ): CompletionProvider.ContextType? {
        val node = nodeAtCursor ?: return null
        val parent = astModel.getParent(node)

        val access = when {
            node is MethodCallExpression && node.methodAsString?.contains(DUMMY_IDENTIFIER) == true -> node
            parent is MethodCallExpression && parent.methodAsString?.contains(DUMMY_IDENTIFIER) == true -> parent
            node is PropertyExpression -> node
            parent is PropertyExpression && parent.property === node -> parent
            else -> null
        }
        if (access != null) return memberAccess(access, astModel, semantics, moduleNode)

        return when (node) {
            is VariableExpression -> completionFromVariableExpression(node, parent)
            is ClassExpression -> completionFromClassExpression(node)
            else -> null
        }
    }

    fun detectImportCompletionContext(
        content: String,
        line: Int,
        character: Int,
        tokenIndex: GroovyTokenIndex?,
    ): CompletionProvider.ImportCompletionContext? = detectImportCompletion(content, line, character, tokenIndex)

    /**
     * True when the cursor is inside a (single-line) string literal. Triple-quoted strings are covered by the
     * same quote toggling; strings spanning several lines are not tracked.
     */
    fun isInsideStringLiteral(content: String, line: Int, character: Int): Boolean =
        isPositionInsideStringLiteral(content, line, character)

    /**
     * True when the text before the cursor is a paren-less call to [methodName] whose first positional
     * argument is a complete string literal, e.g. `sh 'ls' |` (optionally followed by a partially typed option
     * name, `sh 'ls' ret|`). Further named options must then be
     * introduced with a `, ` separator. False inside the literal, after an existing comma, or for
     * parenthesised calls.
     */
    fun isCommandExpression(content: String, line: Int, character: Int, methodName: String): Boolean =
        isCommandExpressionPosition(content, line, character, methodName)
}

private fun endsWithAssignmentOperator(content: String, lineStart: Int, lineEnd: Int): Boolean {
    val trimmedEnd = content.substring(lineStart, lineEnd).trimEnd()
    if (!trimmedEnd.endsWith('=')) return false
    val eqOffset = lineStart + trimmedEnd.length - 1
    if (GroovyCodeScanner.isInCommentOrString(content, eqOffset)) return false
    val tokens = GroovyTokenIndex.build(content)
    var matched = false
    tokens.visitDefaultChannelTokens { type, tokenStart, tokenEnd ->
        if (tokenStart == eqOffset && tokenEnd == eqOffset + 1 && type == GroovyLexer.ASSIGN) {
            matched = true
            false
        } else {
            tokenStart < eqOffset
        }
    }
    return matched
}

private fun findNodeBefore(
    astModel: GroovyAstModel,
    uri: java.net.URI,
    lines: List<String>,
    startLine: Int,
    startChar: Int,
): ASTNode? {
    var lineIndex = startLine
    var charIndex = startChar
    while (lineIndex >= 0) {
        val nonWhitespaceCol = lastNonWhitespaceCodePointColumn(lines[lineIndex], charIndex)
        if (nonWhitespaceCol >= 0) {
            val found = astModel.getNodeAt(uri, lineIndex, nonWhitespaceCol)
            if (found != null) return found
        }
        lineIndex--
        charIndex = Int.MAX_VALUE
    }
    return null
}

private fun lastNonWhitespaceCodePointColumn(lineText: String, maxCodePointColumn: Int): Int {
    val codePointLength = lineText.codePointCount(0, lineText.length)
    var column = minOf(maxCodePointColumn, codePointLength - 1)
    if (column < 0) return -1
    var utf16 = lineText.offsetByCodePoints(0, column)
    while (column >= 0 && Character.isWhitespace(lineText.codePointAt(utf16))) {
        column--
        if (column >= 0) utf16 = lineText.offsetByCodePoints(utf16, -1)
    }
    return column
}

internal fun memberAccess(
    access: Expression,
    model: GroovyAstModel,
    semantics: GroovySemantics,
    module: ModuleNode?,
): CompletionProvider.ContextType.MemberAccess? {
    fun infer(target: Expression): SemanticType = inferCallReceiver(target, access, model) { expression ->
        runCatching {
            module?.let { semantics.resolveType(expression, it) } ?: SemanticType.Unknown("No module context available")
        }.getOrElse { error ->
            rethrowIfCancellationOrError(error)
            SemanticType.Unknown("Completion receiver inference failed")
        }
    }

    val (receiver, target) = when (access) {
        is MethodCallExpression -> receiverOf(access, model::getParent, ::infer) to access.objectExpression
        is PropertyExpression -> receiverOf(access, model::getParent, ::infer) to access.objectExpression
        else -> return null
    }
    // Ambiguous closure calls still accept ordinary scope suggestions.
    val implicit = access is MethodCallExpression && access.isImplicitThis && receiver !is Receiver.ImplicitThis
    return if (implicit) {
        null
    } else {
        CompletionProvider.ContextType.MemberAccess(receiver, target)
    }
}

private fun completionFromVariableExpression(
    expression: VariableExpression,
    parent: ASTNode?,
): CompletionProvider.ContextType? {
    if (
        parent is BinaryExpression &&
        parent.operation.text == "<" &&
        expression.name.contains(DUMMY_IDENTIFIER)
    ) {
        val prefix = expression.name.substringBefore(DUMMY_IDENTIFIER)
        return CompletionProvider.ContextType.TypeParameter(prefix)
    }

    return null
}

private fun completionFromClassExpression(expression: ClassExpression): CompletionProvider.ContextType.TypeParameter? {
    val generics = expression.type.genericsTypes ?: return null
    val dummyGeneric = generics.find { it.name.contains(DUMMY_IDENTIFIER) } ?: return null
    val prefix = dummyGeneric.name.substringBefore(DUMMY_IDENTIFIER)
    return CompletionProvider.ContextType.TypeParameter(prefix)
}

/**
 * Represents the cursor position context for completion filtering.
 */
sealed class CursorPositionContext {
    /** Cursor is at block level (not inside any method call arguments) */
    object BlockLevel : CursorPositionContext()

    /** Cursor is inside a method call's argument list */
    data class InsideMethodCall(val methodName: String) : CursorPositionContext()
}

/**
 * Detect if the cursor is at block level or inside a method call's argument list.
 * This is used to filter completions appropriately.
 *
 * Block level means: cursor is inside a closure body or at the top level.
 * Inside method call means: cursor is in the argument list (map arguments, positional arguments),
 * but NOT inside a closure that's passed as an argument.
 *
 * Strategy: Walk up the AST. The FIRST context we encounter determines the result:
 * - If we hit a closure's code block first: Block Level
 * - If we hit method call arguments first (before any closure): Inside Method Call
 */
@Suppress("ReturnCount", "NestedBlockDepth") // AST traversal requires nested checks for different node types
fun detectCursorPositionContext(nodeAtCursor: ASTNode?, astModel: GroovyAstModel): CursorPositionContext {
    var current: ASTNode? = nodeAtCursor

    while (current != null) {
        val parent = astModel.getParent(current)

        // Check if current node is a BlockStatement inside a ClosureExpression
        if (current is BlockStatement) {
            val blockParent = parent
            if (blockParent is ClosureExpression) {
                // We're inside the code block of a closure - this is block level
                return CursorPositionContext.BlockLevel
            }
        }

        // Check if we're inside a closure expression at all
        if (current is ClosureExpression) {
            // We're at or inside a closure - block level
            return CursorPositionContext.BlockLevel
        }

        // Check if parent is a MethodCallExpression and current is in its arguments
        if (parent is MethodCallExpression) {
            val arguments = parent.arguments

            // Check various ways we might be in the arguments
            if (arguments === current) {
                // Don't treat closure arguments as "inside method call"
                if (current is ClosureExpression) {
                    return CursorPositionContext.BlockLevel
                }
                return CursorPositionContext.InsideMethodCall(parent.methodAsString ?: "")
            }

            // Check if we're inside a tuple/map/named argument list
            if (arguments is TupleExpression) {
                val isInNonClosureArg = arguments.expressions.any { expr ->
                    if (expr is ClosureExpression) {
                        false // Skip closures
                    } else {
                        isNodeOrDescendant(current, expr, astModel)
                    }
                }
                if (isInNonClosureArg) {
                    return CursorPositionContext.InsideMethodCall(parent.methodAsString ?: "")
                }
            }
        }

        current = parent
    }

    return CursorPositionContext.BlockLevel
}

/**
 * Check if targetNode is the same as or a descendant of potentialAncestor.
 */
private fun isNodeOrDescendant(targetNode: ASTNode?, potentialAncestor: ASTNode?, astModel: GroovyAstModel): Boolean {
    if (targetNode == null || potentialAncestor == null) return false
    if (targetNode === potentialAncestor) return true

    var current: ASTNode? = targetNode
    while (current != null) {
        if (current === potentialAncestor) return true
        current = astModel.getParent(current)
    }
    return false
}

/** Grammar recovery changes only a completion copy, never the original source or shared cache. */
private object ConstructorCompletionRecovery {
    private data class Slice(val type: Int, val start: Int, val end: Int)

    fun repair(index: TextIndex, position: Position, checkCancelled: () -> Unit): String? {
        val cursor = cursorOffset(index, position) ?: return null
        val end = constructorEnd(index, cursor, checkCancelled)?.takeUnless {
            index.text.getOrNull(skipSourceTrivia(index.text, it)) == '('
        } ?: return null
        return StringBuilder(index.text).insert(end, "()").insert(cursor, DUMMY_IDENTIFIER).toString()
    }

    private fun cursorOffset(index: TextIndex, position: Position): Int? {
        val range = index.lineRange(position.line) ?: return null
        return if (position.character < 0) {
            null
        } else {
            index.offsetOf(Position(position.line, position.character.coerceAtMost(range.end.character)))
        }
    }

    private fun constructorEnd(index: TextIndex, cursor: Int, checkCancelled: () -> Unit): Int? = try {
        val lexer = GroovyLangLexer(CharStreams.fromString(index.text))
        lexer.removeErrorListeners()
        collect(lexer, index, cursor, checkCancelled)
    } catch (_: GroovySyntaxError) {
        null
    }

    private fun collect(lexer: GroovyLangLexer, index: TextIndex, cursor: Int, checkCancelled: () -> Unit): Int? {
        val suffix = Suffix()
        checkCancelled()
        var token = lexer.nextToken()
        while (token.type != Token.EOF) {
            checkCancelled()
            val slice = slice(index, token) ?: return null
            // An unclosed /* can recover as DIV/MUL rather than throwing a lexer error.
            if (token.type == GroovyLexer.DIV && index.text.startsWith("/*", slice.start)) return null
            if (token.channel == Token.DEFAULT_CHANNEL && token.type != GroovyLexer.NL && slice.start < cursor) {
                suffix.accept(slice)
            }
            if (slice.end >= cursor) break
            token = lexer.nextToken()
        }
        return suffix.end(cursor)
    }

    private fun slice(index: TextIndex, token: Token): Slice? {
        val position = index.utf16Position(Position(token.line - 1, token.charPositionInLine)) ?: return null
        val text = token.text ?: return null
        val start = index.offsetOf(position)
        return Slice(token.type, start, start + text.length).takeIf {
            text.length <= index.text.length - start && index.text.regionMatches(start, text, 0, text.length)
        }
    }

    /** Only the trailing constructor state is retained; prior document tokens are discarded. */
    private class Suffix {
        private var active = false
        private var expectsIdentifier = false
        private var last: Slice? = null

        fun accept(slice: Slice) {
            when {
                slice.type == GroovyLexer.NEW -> {
                    active = true
                    expectsIdentifier = true
                    last = null
                }
                active && expectsIdentifier && identifier(slice.type) -> {
                    expectsIdentifier = false
                    last = slice
                }
                active && !expectsIdentifier && slice.type == GroovyLexer.DOT -> {
                    expectsIdentifier = true
                    last = null
                }
                else -> {
                    active = false
                    last = null
                }
            }
        }

        fun end(cursor: Int): Int? = last?.takeIf {
            active && !expectsIdentifier && it.start < cursor && it.end >= cursor
        }?.end

        private fun identifier(type: Int): Boolean =
            type == GroovyLexer.Identifier || type == GroovyLexer.CapitalizedIdentifier
    }
}
