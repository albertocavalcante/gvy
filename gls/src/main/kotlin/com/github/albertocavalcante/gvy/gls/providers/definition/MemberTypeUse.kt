// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.groovyparser.ast.types.Position
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode

/**
 * The use of a class that [member] (a field, a property or a parameter) spells as its declared type, when the caret
 * at [position] is on that written name; null when it is on anything else, so the member keeps its own meaning.
 *
 * Only a simple name that means one class is answered: an array, a generic, a qualified name, a primitive, a
 * placeholder, a name that resolves to no workspace class and a class that is not declared in source stay the
 * member's. A class of the JDK or a library would otherwise be looked up in the workspace by its simple name, and
 * open a class of another package spelled the same.
 * A nested class (`Outer.Inner`, or `Inner` inside its outer class) is not covered yet: it keeps the member's answer.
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
    return redirect().isPrimaryClassNode && unresolvedName == nameWithoutPackage
}

private fun ClassNode.isCompound() = isArray || !genericsTypes.isNullOrEmpty()

/** Groovy columns are one-based with an exclusive end. */
private fun ClassNode.isWrittenAt(position: Position): Boolean = lineNumber > 0 &&
    lineNumber == lastLineNumber &&
    position.line + 1 == lineNumber &&
    position.character + 1 in columnNumber until lastColumnNumber

/** What a caret means: [node] is resolved in its place, and [isMemberTypeUse] says it is a member's type use. */
internal class TypeCaret(val node: ASTNode, val isMemberTypeUse: Boolean)

/**
 * The node a caret at [position] on [found] resolves. The type of a field is tracked as a node of its own and [parent]
 * is the field (see [fieldTypedBy]); the type of a parameter is not, and [found] is the parameter. A type that no
 * class declared in the workspace ([isDeclared]) is named by is not looked up: Groovy reads a bare name in the
 * package of the file,
 * and a class of another package spelled the same must not open. The member answers there, as before.
 */
internal fun typeCaretAt(
    found: ASTNode,
    parent: ASTNode?,
    position: Position,
    isDeclared: (ClassNode) -> Boolean,
): TypeCaret {
    val member = if (found is ClassNode) parent else found
    val use = member?.let { memberTypeUseAt(it, position) }
    return when {
        member == null || use == null -> TypeCaret(found, isMemberTypeUse = false)
        isDeclared(use) -> TypeCaret(use, isMemberTypeUse = true)
        else -> TypeCaret(member, isMemberTypeUse = false)
    }
}

/** The field of [module] whose declared type is the node [type] itself; null for any other node. */
internal fun fieldTypedBy(module: ModuleNode?, type: ASTNode): FieldNode? {
    if (type !is ClassNode) return null
    return module?.classes.orEmpty().asSequence().flatMap { it.fields }.firstOrNull { it.originType === type }
}
