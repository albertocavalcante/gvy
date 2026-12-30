// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import com.github.albertocavalcante.groovyparser.ast.groovydoc.Groovydoc
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.groovydoc.GroovyClassDoc
import org.codehaus.groovy.groovydoc.GroovyProgramElementDoc
import org.codehaus.groovy.tools.groovydoc.LinkArgument
import org.codehaus.groovy.tools.groovydoc.antlr4.GroovyDocParser
import java.util.Properties

/**
 * Extracts documentation from groovydoc/javadoc comments.
 *
 * Implementation note:
 * - We avoid relying on GroovyDocParser for all sources because real-world Groovy sources
 *   (especially Jenkins Pipeline Unit tests and scripts) frequently contain syntax that GroovyDocParser
 *   fails to parse, which would degrade hover/definition UX.
 * - Instead, we locate the closest preceding `/** ... */` block above the node declaration (skipping
 *   annotations and blank lines) and parse the raw comment contents.
 * - When a node does not have usable position metadata (rare in production; common in tests), we fall back
 *   to best-effort GroovyDocParser lookup.
 */
object DocExtractor {
    private val logger = KotlinLogging.logger {}

    private val COMMENT_OPEN = Regex("""^\s*/\*+""")
    private val COMMENT_CLOSE = Regex("""\*/\s*$""")

    /** Documentation retained by the compiler belongs to the declaration, including cross-file references. */
    fun extractAttachedDocumentation(node: AnnotatedNode): Documentation =
        node.groovydoc?.content?.takeIf { it.isNotBlank() }?.let(::parseDocComment) ?: Documentation.EMPTY

    /**
     * Extract documentation for a specific AST node from the source text.
     *
     * @param sourceText The complete source code
     * @param node The AST node to find documentation for
     * @return Extracted documentation or empty Documentation if none found
     */
    fun extractDocumentation(sourceText: String, node: ASTNode): Documentation {
        return runCatching {
            val rawComment =
                findRawDocComment(sourceText, node)
                    ?: findRawDocCommentWithGroovyDocParser(sourceText, node)
                    ?: return Documentation.EMPTY
            parseDocComment(rawComment)
        }.onFailure { e ->
            logger.debug(e) { "Failed to extract documentation" }
        }.getOrElse { Documentation.EMPTY }
    }

    private fun findRawDocComment(sourceText: String, node: ASTNode): String? {
        if (node !is AnnotatedNode || node.lineNumber <= 0) return null
        val lines = sourceText.lines()
        val lineIndex = node.lineNumber - 1
        return if (lineIndex in lines.indices) locateDocComment(lines, lineIndex) else null
    }

    private fun findRawDocCommentWithGroovyDocParser(sourceText: String, node: ASTNode): String? {
        if (!isDocumentableDeclaration(node) || node.lineNumber > 0) return null
        return runCatching {
            val parser = GroovyDocParser(emptyList<LinkArgument>(), Properties())
            val classDocs = parser.getClassDocsFromSingleSource(".", "Script.groovy", sourceText)
            findDocForNode(classDocs, node)?.rawCommentText
        }.onFailure { e ->
            logger.debug(e) { "GroovyDocParser failed; falling back to comment scan" }
        }.getOrNull()
            ?.takeUnless { it.isBlank() }
    }

    private fun isDocumentableDeclaration(node: ASTNode): Boolean =
        node is ClassNode || node is MethodNode || node is FieldNode || node is PropertyNode

    private fun findDocForNode(classDocs: Map<String, GroovyClassDoc>, node: ASTNode): GroovyProgramElementDoc? {
        val classDoc = findClassDoc(classDocs, node) ?: return null
        return when (node) {
            is ClassNode -> classDoc
            is MethodNode -> findMethodDoc(classDoc, node)
            is FieldNode -> findFieldDoc(classDoc, node)
            is PropertyNode -> findPropertyDoc(classDoc, node)
            else -> null
        }
    }

    private fun findClassDoc(classDocs: Map<String, GroovyClassDoc>, node: ASTNode): GroovyClassDoc? {
        val className = when (node) {
            is ClassNode -> node.name
            is MethodNode -> node.declaringClass?.name
            is FieldNode -> node.declaringClass?.name
            is PropertyNode -> node.declaringClass?.name
            else -> null
        } ?: return null

        classDocs[className]?.let { return it }

        val simpleName = className.substringAfterLast('.')
        return classDocs.values.find { it.name() == simpleName || it.qualifiedName() == className }
    }

    private fun findMethodDoc(classDoc: GroovyClassDoc, node: MethodNode): GroovyProgramElementDoc? =
        classDoc.methods().find { methodDoc ->
            methodDoc.name() == node.name &&
                methodDoc.parameters().size == node.parameters.size
        } ?: classDoc.constructors().find { constructorDoc ->
            constructorDoc.name() == classDoc.name() &&
                constructorDoc.parameters().size == node.parameters.size
        }

    private fun findFieldDoc(classDoc: GroovyClassDoc, node: FieldNode): GroovyProgramElementDoc? =
        classDoc.fields().find { it.name() == node.name }

    private fun findPropertyDoc(classDoc: GroovyClassDoc, node: PropertyNode): GroovyProgramElementDoc? =
        classDoc.properties().find { it.name() == node.name }

    /**
     * Parse a doc comment string into a Documentation object using [Groovydoc.parse].
     */
    private fun parseDocComment(docComment: String): Documentation = runCatching {
        val cleanedForParser = cleanDocCommentForParser(docComment)
        if (cleanedForParser.isEmpty()) {
            Documentation.EMPTY
        } else {
            GroovyDocAdapter.toDocumentation(Groovydoc.parse(cleanedForParser))
        }
    }.onFailure { e ->
        logger.debug(e) { "Failed to parse doc comment" }
    }.getOrElse { Documentation.EMPTY }

    /**
     * Clean a doc comment for parsing by removing delimiters and asterisks.
     */
    private fun cleanDocCommentForParser(docComment: String): String = docComment
        .lines()
        .joinToString("\n") { line ->
            line.trim()
                .replaceFirst(COMMENT_OPEN, "")
                .replaceFirst(COMMENT_CLOSE, "")
                .removePrefix("*")
                .trim()
        }
        .trim()
}

private fun locateDocComment(lines: List<String>, lineIndex: Int): String? {
    if (lines.isEmpty()) return null
    val commentEndIndex = findCommentEndIndex(lines, lineIndex) ?: return null
    if (!lines[commentEndIndex].contains("*/")) return null

    val startIndex = findCommentStartIndex(lines, commentEndIndex) ?: return null
    return lines.subList(startIndex, commentEndIndex + 1).joinToString("\n")
}

private fun findCommentEndIndex(lines: List<String>, lineIndex: Int): Int? {
    var i = (lineIndex - 1).coerceAtMost(lines.lastIndex)
    if (i < 0) return null

    while (i >= 0) {
        val trimmed = lines[i].trim()
        val isAnnotationLine = trimmed.startsWith("@") &&
            trimmed.drop(1).firstOrNull()?.isJavaIdentifierStart() == true

        // NOTE: Heuristic / tradeoff:
        // When scanning upward for a preceding doc comment, we skip annotations and blank lines.
        // This assumes conventional formatting where annotations immediately precede declarations.
        if (trimmed.isBlank() || isAnnotationLine) {
            i--
            continue
        }
        return i
    }
    return null
}

private fun findCommentStartIndex(lines: List<String>, commentEndIndex: Int): Int? {
    for (j in commentEndIndex downTo 0) {
        val line = lines[j]
        if (line.contains("/**")) {
            return j
        }
        if (line.contains("/*") && !line.contains("/**")) {
            // Non-doc block comment; do not treat it as documentation.
            return null
        }
    }
    return null
}
