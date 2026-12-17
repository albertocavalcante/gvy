// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.types.Position
import com.github.albertocavalcante.gvy.gls.compilation.ClassNameQuery
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.net.URI

/**
 * The use of a class that [member] (a field, a property, a parameter, a local variable, a method's return type or a cast) spells as its declared type, when the caret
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
        is VariableExpression -> member.originType
        is DeclarationExpression -> (member.leftExpression as? VariableExpression)?.originType
        is CastExpression -> member.type
        is MethodNode -> member.returnType
        else -> null
    }
    return use?.takeIf { it.isSimpleSourceName() && it.isWrittenAt(position) }
}

private fun ClassNode.isSimpleSourceName(): Boolean {
    if (ClassHelper.isCachedType(this) || isGenericsPlaceHolder || isCompound()) return false
    // A bare name, which Groovy may rewrite to its full name (`Lib` to `app.Lib`): the written width is that of the
    // name's last segment, an alias included; `app.Lib` spelled out is wider.
    val isBareName = lastColumnNumber - columnNumber == unresolvedName.substringAfterLast('.').length
    // A nested class is not covered yet, even when it is written bare inside its outer class.
    return redirect().isPrimaryClassNode && redirect().outerClass == null && isBareName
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
 * is the field (see [memberTypedBy]); the type of a parameter is not, and [found] is the parameter. A type that no
 * class declared in the workspace ([isDeclared]) is named by is not looked up: Groovy reads a bare name in the
 * package of the file, and a class of another package spelled the same must not open. The member answers there, as
 * before.
 */
internal fun typeCaretAt(
    found: ASTNode,
    parent: ASTNode?,
    position: Position,
    isDeclared: (ClassNode) -> Boolean,
): TypeCaret {
    val member = if (found is ClassNode) parent else found
    val accepted = member?.let { acceptedTypeUse(it, position, isDeclared) }
    return when {
        accepted != null -> TypeCaret(accepted, isMemberTypeUse = true)
        member != null && memberTypeUseAt(member, position) != null -> TypeCaret(member, isMemberTypeUse = false)
        else -> TypeCaret(found, isMemberTypeUse = false)
    }
}

/** [memberTypeUseAt], only for a class that [isDeclared] in the workspace: the one rule of what a type caret opens. */
internal fun acceptedTypeUse(member: ASTNode, position: Position, isDeclared: (ClassNode) -> Boolean): ClassNode? =
    memberTypeUseAt(member, position)?.takeIf(isDeclared)

/** Whether [use] names a class declared in the document [uri] or, by its full name, in a workspace file. */
internal fun isDeclaredInWorkspace(
    model: GroovyAstModel,
    compilationService: GroovyCompilationService?,
    use: ClassNode,
    uri: URI,
): Boolean = model.getAllClassNodes().any { it.name == use.name && model.getUri(it) == uri } ||
    compilationService?.symbolIndexingService
        ?.findClasses(ClassNameQuery.Exact(use.nameWithoutPackage))
        .orEmpty()
        .any { it.fullyQualifiedName == use.name }

/** The field or method of [module] whose declared (return) type is the node [type] itself; null for any other node. */
internal fun memberTypedBy(module: ModuleNode?, type: ASTNode): ASTNode? {
    if (type !is ClassNode) return null
    val classes = module?.classes.orEmpty().asSequence()
    return classes.flatMap { it.fields }.firstOrNull { it.originType === type }
        ?: classes.flatMap { it.methods }.firstOrNull { it.returnType === type }
}
