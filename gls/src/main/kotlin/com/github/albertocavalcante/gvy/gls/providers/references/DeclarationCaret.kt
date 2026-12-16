// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.declaredName
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.PropertyNode
import org.eclipse.lsp4j.Position

/**
 * Whether a caret at [position] can mean the declaration [this]. A declaration's range covers its whole body, so
 * the node found at a blank, a keyword or a type inside it is the declaration itself; only a caret on an identifier
 * names it. A member must be spelled by that identifier; a class may also be named by an import alias. Any other
 * node, a use of a symbol, always qualifies.
 */
internal fun ASTNode.isNamedAt(position: Position, source: TextIndex): Boolean {
    val word = source.identifierAt(position)
    return when (this) {
        is MethodNode -> isConstructor || word == declaredName()
        is FieldNode, is PropertyNode -> word == declaredName()
        is ClassNode -> word.isNotEmpty()
        else -> true
    }
}

/** The identifier that contains [position] or ends at it; empty when there is none. */
private fun TextIndex.identifierAt(position: Position): String {
    val at = offsetOf(position)
    var start = at
    while (start > 0 && Character.isJavaIdentifierPart(text[start - 1])) start--
    var end = at
    while (end < text.length && Character.isJavaIdentifierPart(text[end])) end++
    return text.substring(start, end)
}
