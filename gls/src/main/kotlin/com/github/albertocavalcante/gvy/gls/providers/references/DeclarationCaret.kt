// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.converters.toGroovyPosition
import com.github.albertocavalcante.gvy.gls.utils.DeclarationRanges
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.declaredName
import com.github.albertocavalcante.gvy.gls.utils.firstNameOccurrence
import com.github.albertocavalcante.gvy.semantics.sourceSimpleName
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.PropertyNode
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.net.URI

/**
 * Whether a caret at [position] can mean the declaration [this]. A declaration's range covers its whole body, so
 * the node found at a blank, a keyword, a comment or a call the file does not declare is the declaration itself;
 * only a caret on its name means it. Where the name cannot be located in the source, the identifier under the
 * caret decides. Nodes of other kinds are not judged here and qualify.
 */
internal fun ASTNode.isNamedAt(position: Position, source: TextIndex): Boolean {
    val ranges = DeclarationRanges(source)
    fun written(name: String?): Range? =
        name?.let { ranges.range(this)?.let { all -> firstNameOccurrence(source, all, it) } }
    val word by lazy { source.identifierAt(position) }
    return when (this) {
        is MethodNode -> {
            val name = if (isConstructor) declaringClass?.sourceSimpleName() else name
            val nameRange = if (isConstructor) written(name) else ranges.methodName(this)
            nameRange?.holds(position) ?: (word == name)
        }
        is FieldNode, is PropertyNode -> written(declaredName())?.holds(position) ?: (word == declaredName())
        // A type use has a node of its own that covers just the use; an alias does not spell the class name.
        // The class of a script has no name in its source, and its range is the whole file.
        is ClassNode -> written(sourceSimpleName())?.holds(position) ?: (word.isNotEmpty() && !isScript)
        else -> true
    }
}

/** Whether the node at [position] is a declaration that the caret is inside of but does not name. */
internal fun CompiledDocumentSnapshot.isOffDeclarationName(documentUri: URI, position: Position): Boolean {
    val source = TextIndex(sourceText)
    val node = source.codePointPosition(position)?.toGroovyPosition()
        ?.let { parseResult.astModel.getNodeAt(documentUri, it) }
    return node != null && !node.isNamedAt(position, source)
}

/**
 * Whether a caret at [position] can mean a definition named [definitionName]: its text spells that name around the
 * caret. A definition whose name is unknown is not judged.
 */
internal fun TextIndex.namesDefinitionAt(position: Position, definitionName: String?): Boolean =
    definitionName.isNullOrEmpty() || spellsAt(position, definitionName)

/** Whether an occurrence of [name] contains [position] or ends at it. */
private fun TextIndex.spellsAt(position: Position, name: String): Boolean {
    val caret = offsetOf(position)
    val from = (caret - name.length).coerceAtLeast(0)
    val window = text.substring(from, (caret + name.length).coerceAtMost(text.length))
    return generateSequence(window.indexOf(name)) { at -> window.indexOf(name, at + 1).takeIf { it >= 0 } }
        .takeWhile { it >= 0 }
        .any { from + it <= caret && caret <= from + it + name.length }
}

/** Inclusive at both ends: a caret directly after the name still means it. */
private fun Range.holds(position: Position): Boolean = !position.isBefore(start) && !end.isBefore(position)

private fun Position.isBefore(other: Position): Boolean =
    line < other.line || (line == other.line && character < other.character)

/** The identifier that contains [position] or ends at it; empty when there is none. */
private fun TextIndex.identifierAt(position: Position): String {
    val at = offsetOf(position)
    var start = at
    while (start > 0 &&
        isIdentifierPart(text.codePointBefore(start))
    ) {
        start -= Character.charCount(text.codePointBefore(start))
    }
    var end = at
    while (end < text.length &&
        isIdentifierPart(text.codePointAt(end))
    ) {
        end += Character.charCount(text.codePointAt(end))
    }
    return text.substring(start, end)
}

private fun isIdentifierPart(codePoint: Int): Boolean =
    Character.isJavaIdentifierPart(codePoint) && !Character.isIdentifierIgnorable(codePoint)
