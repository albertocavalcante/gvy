// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.util.Collections
import java.util.IdentityHashMap

/** Receiver evidence before member lookup. An enclosing class alone cannot prove closure dispatch. */
sealed interface Receiver {
    val isStatic: Boolean get() = false

    data class Resolved(val type: QualifiedClassName, override val isStatic: Boolean = false) : Receiver {
        /** A primitive value has instance methods on its wrapper. Array components stay unboxed. */
        val memberOwner: QualifiedClassName
            get() = if (!isStatic && type.value in PRIMITIVE_NAMES && type.value != "void") {
                QualifiedClassName(ClassHelper.getWrapper(ClassHelper.make(type.value)).name)
            } else {
                type
            }
    }

    data class ImplicitThis(val owner: QualifiedClassName, override val isStatic: Boolean = false) : Receiver
    data object OwnerOrDelegate : Receiver
    data class Unknown(val reason: String) : Receiver
}

/** The caller supplies document-specific parents and inference. Only the required callback runs. */
fun receiverOf(
    call: MethodCallExpression,
    parentOf: (ASTNode) -> ASTNode?,
    infer: (Expression) -> SemanticType,
): Receiver {
    if (call.isSpreadSafe) return Receiver.Unknown("Spread calls require the element type")
    val target = call.objectExpression
    return if (call.isImplicitThis && target !is ClassExpression) {
        lexicalReceiver(call, parentOf, null)
    } else {
        explicitReceiver(call, target, parentOf, infer)
    }
}

/** Completion sees a property while the user types a member name before adding parentheses. */
fun receiverOf(
    access: PropertyExpression,
    parentOf: (ASTNode) -> ASTNode?,
    infer: (Expression) -> SemanticType,
): Receiver = when {
    access.isSpreadSafe -> Receiver.Unknown("Spread access requires the element type")
    access.isImplicitThis -> lexicalReceiver(access, parentOf, null)
    else -> explicitReceiver(access, access.objectExpression, parentOf, infer)
}

private fun explicitReceiver(
    site: Expression,
    target: Expression,
    parentOf: (ASTNode) -> ASTNode?,
    infer: (Expression) -> SemanticType,
): Receiver = when {
    target is ClassExpression -> Receiver.Resolved(QualifiedClassName(target.type.name), isStatic = true)
    target is VariableExpression && (target.isThisExpression || target.isSuperExpression) ->
        lexicalReceiver(site, parentOf, target)
    else -> infer(target).asReceiver()
}

private fun lexicalReceiver(
    call: Expression,
    parentOf: (ASTNode) -> ASTNode?,
    explicit: VariableExpression?,
): Receiver {
    val seen = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
    val scope = generateSequence(parentOf(call), parentOf)
        .takeWhile(seen::add)
        .firstOrNull {
            when (it) {
                is ClassNode -> true
                is MethodNode -> it.declaringClass != null
                is FieldNode -> it.owner != null
                is ClosureExpression -> explicit == null
                else -> false
            }
        }
    // A script containing only methods can lack a tracked class parent. A method also carries
    // static context that Groovy can omit from the explicit this expression.
    return when (scope) {
        is ClosureExpression -> Receiver.OwnerOrDelegate
        is FieldNode -> scope.owner.receiver(explicit, scope.isStatic)
        is MethodNode -> scope.declaringClass.receiver(explicit, scope.isStatic)
        is ClassNode -> scope.receiver(explicit, explicit?.isInStaticContext == true)
        else -> Receiver.Unknown("Missing enclosing class")
    }
}

private fun ClassNode.receiver(explicit: VariableExpression?, static: Boolean): Receiver = when {
    explicit == null -> Receiver.ImplicitThis(QualifiedClassName(name), static)
    explicit.isThisExpression -> Receiver.Resolved(QualifiedClassName(name), static)
    else -> superClass?.let { Receiver.Resolved(QualifiedClassName(it.name), static) }
        ?: Receiver.Unknown("Missing superclass")
}

private const val MAX_ARRAY_DIMENSIONS = 255

private tailrec fun SemanticType.asReceiver(dimensions: Int = 0): Receiver = when (this) {
    is SemanticType.Known -> Receiver.Resolved(QualifiedClassName(fqn + "[]".repeat(dimensions)))
    is SemanticType.Primitive -> Receiver.Resolved(QualifiedClassName(kind.name.lowercase() + "[]".repeat(dimensions)))
    is SemanticType.Dynamic -> Receiver.Unknown(hint ?: "Dynamic receiver")
    is SemanticType.Unknown -> Receiver.Unknown(reason)
    is SemanticType.Null -> Receiver.Unknown("Null receiver")
    is SemanticType.Union -> Receiver.Unknown("Multiple possible receiver types")
    is SemanticType.Array -> if (dimensions == MAX_ARRAY_DIMENSIONS) {
        Receiver.Unknown("Array exceeds the JVM dimension limit")
    } else {
        componentType.asReceiver(dimensions + 1)
    }
}
