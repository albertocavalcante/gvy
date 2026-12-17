// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.groovyparser.ast.types.Position
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode

/**
 * The use of a class that [member] (a field, a property or a parameter) spells as its declared type, when the caret
 * at [position] is on that written name; null when it is on anything else, so the member keeps its own meaning.
 *
 * Only a simple name that means one class is answered: an array, a generic, a qualified name, a primitive, a
 * placeholder and a class that is not declared in source stay the member's. A class of the JDK or a library would
 * otherwise be looked up in the workspace by its simple name, and open a class of another package spelled the same.
 */
internal fun memberTypeUseAt(member: ASTNode, position: Position): ClassNode? {
    val use = when (member) {
        is FieldNode -> member.originType
        is PropertyNode -> member.field?.originType
        is Parameter -> member.originType
        else -> null
    }
    return use?.takeIf { it.isSimpleSourceName() && it.isWrittenAt(position) }
}

private fun ClassNode.isSimpleSourceName(): Boolean {
    if (ClassHelper.isCachedType(this) || isGenericsPlaceHolder || isCompound()) return false
    val declared = redirect()
    val inSource = declared.isPrimaryClassNode || !isResolved
    return inSource && unresolvedName == nameWithoutPackage
}

private fun ClassNode.isCompound() = isArray || !genericsTypes.isNullOrEmpty()

/** Groovy columns are one-based with an exclusive end. */
private fun ClassNode.isWrittenAt(position: Position): Boolean = lineNumber > 0 &&
    lineNumber == lastLineNumber &&
    position.line + 1 == lineNumber &&
    position.character + 1 in columnNumber until lastColumnNumber
