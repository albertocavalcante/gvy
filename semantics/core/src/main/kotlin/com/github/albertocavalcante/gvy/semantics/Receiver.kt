// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import java.util.Collections
import java.util.IdentityHashMap

/** Receiver evidence before member lookup. An enclosing class alone cannot prove closure dispatch. */
sealed interface Receiver {
    data class Resolved(val type: QualifiedClassName) : Receiver
    data class ImplicitThis(val owner: QualifiedClassName) : Receiver
    data object OwnerOrDelegate : Receiver
    data class Unknown(val reason: String) : Receiver
}

/** The caller supplies document-specific parents and inference. Only the required callback runs. */
fun receiverOf(
    call: MethodCallExpression,
    parentOf: (ASTNode) -> ASTNode?,
    infer: (Expression) -> SemanticType,
): Receiver {
    val target = call.objectExpression
    return when {
        call.isSpreadSafe -> Receiver.Unknown("Spread calls require the element type")
        target is ClassExpression -> Receiver.Resolved(QualifiedClassName(target.type.name))
        call.isImplicitThis -> implicitReceiver(call, parentOf)
        else -> infer(target).asReceiver()
    }
}

private fun implicitReceiver(call: MethodCallExpression, parentOf: (ASTNode) -> ASTNode?): Receiver {
    val seen = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
    val scope = generateSequence(parentOf(call), parentOf)
        .takeWhile(seen::add)
        // A script containing only methods can lack a tracked class parent.
        .map { if (it is MethodNode) it.declaringClass else it }
        .firstOrNull { it is ClosureExpression || it is ClassNode }
    return when (scope) {
        is ClosureExpression -> Receiver.OwnerOrDelegate
        is ClassNode -> Receiver.ImplicitThis(QualifiedClassName(scope.name))
        else -> Receiver.Unknown("Missing enclosing class")
    }
}

private tailrec fun SemanticType.asReceiver(suffix: String = ""): Receiver = when (this) {
    is SemanticType.Known -> Receiver.Resolved(QualifiedClassName(fqn + suffix))
    is SemanticType.Primitive -> Receiver.Resolved(QualifiedClassName(kind.name.lowercase() + suffix))
    is SemanticType.Dynamic -> Receiver.Unknown(hint ?: "Dynamic receiver")
    is SemanticType.Unknown -> Receiver.Unknown(reason)
    is SemanticType.Null -> Receiver.Unknown("Null receiver")
    is SemanticType.Union -> Receiver.Unknown("Multiple possible receiver types")
    is SemanticType.Array -> componentType.asReceiver(suffix + "[]")
}
