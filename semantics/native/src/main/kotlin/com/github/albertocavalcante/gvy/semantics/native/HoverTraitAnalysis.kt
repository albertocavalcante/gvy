// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.api.internal.ast.allInterfacesChecked
import com.github.albertocavalcante.groovyparser.api.internal.ast.methodsSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.transform.trait.Traits

private val NOTABLE_INTERFACE_FQNS = linkedSetOf(
    "java.lang.Iterable",
    "java.io.Closeable",
    "java.lang.AutoCloseable",
    "java.lang.Comparable",
    "groovy.lang.GroovyInterceptable",
)

/** Summary of traits and transitive notable interfaces discovered across a type's hierarchy. */
data class TypeHierarchySummary(val traits: List<String>, val notableInterfaces: List<String>)

/** Composite trait coercion or `withTraits(...)` view of an expression or variable binding. */
data class CompositeTraitInfo(val baseType: String, val traits: List<String>, val compositeSignature: String)

/** Returns true when [ClassNode] declares or compiles to a Groovy `trait`. */
fun ClassNode.isGroovyTrait(): Boolean = try {
    val target = redirect()
    Traits.isTrait(target) || target.annotations.orEmpty().any { annotation ->
        val annClass = annotation.classNode
        annClass.name == "groovy.transform.Trait" || (!annClass.isResolved && annClass.name == "Trait")
    }
} catch (_: LinkageError) {
    false
} catch (_: TypeNotPresentException) {
    false
}

/**
 * Walks the cycle-safe superclass and interface hierarchy of [node] to surface implemented Groovy
 * traits and transitive notable interfaces not already obvious on the signature line.
 */
fun analyzeTypeHierarchy(node: ClassNode): TypeHierarchySummary = try {
    analyzeTypeHierarchyUnsafe(node)
} catch (_: LinkageError) {
    TypeHierarchySummary(emptyList(), emptyList())
} catch (_: TypeNotPresentException) {
    TypeHierarchySummary(emptyList(), emptyList())
}

private fun analyzeTypeHierarchyUnsafe(node: ClassNode): TypeHierarchySummary {
    val target = node.redirect()
    val directInterfaceNames = target.interfaces.orEmpty().mapTo(HashSet()) { it.redirect().name }
    val traits = LinkedHashSet<String>()
    val notableByFqn = LinkedHashMap<String, String>()

    val classesToWalk = buildList {
        add(target)
        target.superClassChain()
            .map { it.redirect() }
            .filter { it.name != "java.lang.Object" }
            .forEach(::add)
    }

    for (cls in classesToWalk) {
        collectHierarchyInterfaces(cls, target, directInterfaceNames, traits, notableByFqn)
    }

    // `Closeable` extends `AutoCloseable`; omit `AutoCloseable` when `Closeable` is already shown.
    val hasCloseable = "java.io.Closeable" in directInterfaceNames || "java.io.Closeable" in notableByFqn
    if (hasCloseable) {
        notableByFqn.remove("java.lang.AutoCloseable")
    }

    return TypeHierarchySummary(
        traits = traits.toList(),
        notableInterfaces = notableByFqn.values.toList(),
    )
}

private fun collectHierarchyInterfaces(
    cls: ClassNode,
    target: ClassNode,
    directInterfaceNames: Set<String>,
    traits: MutableSet<String>,
    notableByFqn: MutableMap<String, String>,
) {
    for (iface in cls.allInterfacesChecked().interfaces) {
        val resolved = iface.redirect()
        val fqn = resolved.name
        if (fqn != target.name) {
            if (resolved.isGroovyTrait()) {
                traits += resolved.displayName()
            }
            val isNotable = fqn in NOTABLE_INTERFACE_FQNS &&
                fqn !in directInterfaceNames &&
                !(target.isEnum && fqn == "java.lang.Comparable")
            if (isNotable) {
                notableByFqn.putIfAbsent(fqn, resolved.displayName())
            }
        }
    }
}

/**
 * Detects Groovy composite trait expressions (`base as TraitA`, `(base as TraitA) as TraitB`,
 * and `base.withTraits(TraitA, TraitB)`) and builds a clean composite signature.
 */
fun detectCompositeTraitExpression(
    node: ASTNode,
    resolveReceiverClass: ((Expression) -> ClassNode?)? = null,
    resolveBaseType: (Expression) -> String?,
): CompositeTraitInfo? = when (node) {
    is CastExpression -> detectTraitCoercion(node, resolveBaseType)
    is MethodCallExpression -> detectWithTraitsCall(node, resolveReceiverClass, resolveBaseType)
    else -> null
}

/**
 * Detects when [variable] refers to (or declares) a dynamically typed local variable initialized
 * by a composite trait coercion (`def x = base as TraitA` or `def x = base.withTraits(TraitA, TraitB)`).
 */
fun detectCompositeTraitBinding(
    variable: VariableExpression,
    moduleNode: ModuleNode?,
    resolveReceiverClass: ((Expression) -> ClassNode?)? = null,
    resolveBaseType: (Expression) -> String?,
): CompositeTraitInfo? {
    val decl = findVariableDeclarationInModule(variable, moduleNode) ?: return null
    val left = decl.leftExpression as? VariableExpression ?: return null
    if (!left.isDynamicTyped) return null
    return detectCompositeTraitExpression(decl.rightExpression, resolveReceiverClass, resolveBaseType)
}

private fun detectTraitCoercion(cast: CastExpression, resolveBaseType: (Expression) -> String?): CompositeTraitInfo? {
    if (!cast.isCoerce || !cast.type.isGroovyTrait()) return null
    val traits = mutableListOf<String>()
    var current: Expression = cast
    while (current is CastExpression && current.isCoerce && current.type.isGroovyTrait()) {
        traits.add(0, current.type.displayName())
        current = current.expression
    }
    val baseType = resolveBaseExpressionType(current, resolveBaseType)
    return CompositeTraitInfo(
        baseType = baseType,
        traits = traits,
        compositeSignature = "$baseType as ${traits.joinToString(", ")}",
    )
}

private fun detectWithTraitsCall(
    call: MethodCallExpression,
    resolveReceiverClass: ((Expression) -> ClassNode?)?,
    resolveBaseType: (Expression) -> String?,
): CompositeTraitInfo? {
    if (call.methodAsString != "withTraits") return null
    val args = (call.arguments as? TupleExpression)?.expressions.orEmpty()
    if (args.isEmpty() || !args.all { it is ClassExpression && it.type.isGroovyTrait() }) return null
    val receiverType = (
        call.objectExpression.type?.takeUnless { ClassHelper.isDynamicTyped(it) }
            ?: resolveReceiverClass?.invoke(call.objectExpression)
        )?.redirect()
    val isClassReceiver = call.objectExpression is ClassExpression
    val hasCustomWithTraits = receiverType != null &&
        !ClassHelper.isDynamicTyped(receiverType) &&
        hasDeclaredWithTraitsMethod(receiverType, args.size, isClassReceiver)
    if (hasCustomWithTraits) return null
    val traits = args.map { (it as ClassExpression).type.displayName() }
    val baseType = resolveBaseExpressionType(call.objectExpression, resolveBaseType)
    return CompositeTraitInfo(
        baseType = baseType,
        traits = traits,
        compositeSignature = "$baseType as ${traits.joinToString(", ")}",
    )
}

private fun hasDeclaredWithTraitsMethod(receiverType: ClassNode, argCount: Int, isClassReceiver: Boolean): Boolean =
    try {
        receiverType.methodsSafe("withTraits").any { method ->
            val ownerName = method.declaringClass?.name
            val staticMatches = !isClassReceiver || method.isStatic
            ownerName != "groovy.lang.GroovyObject" &&
                ownerName != "java.lang.Object" &&
                staticMatches &&
                acceptsClassArguments(method, argCount)
        }
    } catch (_: LinkageError) {
        false
    } catch (_: TypeNotPresentException) {
        false
    }

private fun acceptsClassArguments(method: MethodNode, argCount: Int): Boolean {
    val params = method.parameters.orEmpty()
    val defaultIndices = params.indices.filter { params[it].hasInitialExpression() }
    return (0..defaultIndices.size).any { omittedCount ->
        val omitted = defaultIndices.takeLast(omittedCount).toSet()
        val variant = params.filterIndexed { index, _ -> index !in omitted }
        variantAcceptsClassArguments(variant, argCount)
    }
}

private fun variantAcceptsClassArguments(params: List<Parameter>, argCount: Int): Boolean {
    val lastParam = params.lastOrNull()
    val hasVarargs = lastParam != null && (lastParam.isVarargs() || lastParam.type.isArray)
    val fixedCount = if (hasVarargs) params.lastIndex else params.size
    val arityMatches = if (hasVarargs) argCount >= fixedCount else argCount == fixedCount
    if (!arityMatches) return false
    val fixedOk = (0 until fixedCount).all { isClassCompatibleParam(params[it].type) }
    val varargSupplied = hasVarargs && argCount > fixedCount
    val varargOk = !varargSupplied || isClassCompatibleParam(lastParam.type.componentType)
    return fixedOk && varargOk
}

private fun isClassCompatibleParam(type: ClassNode): Boolean {
    val name = type.redirect().name
    return ClassHelper.isDynamicTyped(type) ||
        name == "java.lang.Object" ||
        name == "java.lang.Class" ||
        name == "java.io.Serializable" ||
        name == "java.lang.reflect.Type" ||
        name == "java.lang.reflect.AnnotatedElement" ||
        name == "java.lang.reflect.GenericDeclaration"
}

private fun resolveBaseExpressionType(expression: Expression, resolveBaseType: (Expression) -> String?): String {
    val resolved = resolveBaseType(expression)?.takeUnless { it.isBlank() || it == "def" || it == "Object" }
    if (resolved != null) return resolved
    val astType = expression.type
    return if (!ClassHelper.isDynamicTyped(astType)) astType.displayName() else "Object"
}

private fun findVariableDeclarationInModule(
    variable: VariableExpression,
    moduleNode: ModuleNode?,
): DeclarationExpression? {
    moduleNode ?: return null
    val targetVar = variable.accessedVariable
    var found: DeclarationExpression? = null
    val visitor = object : CodeVisitorSupport() {
        override fun visitDeclarationExpression(expression: DeclarationExpression) {
            if (found == null && !expression.isMultipleAssignmentDeclaration) {
                val left = expression.leftExpression as? VariableExpression
                if (left != null && (left === variable || left === targetVar)) {
                    found = expression
                    return
                }
            }
            super.visitDeclarationExpression(expression)
        }
    }
    moduleNode.statementBlock?.visit(visitor)
    if (found == null) {
        moduleNode.classes.forEach { cls ->
            cls.fields.forEach { it.initialExpression?.visit(visitor) }
            cls.objectInitializerStatements.orEmpty().forEach { it.visit(visitor) }
            cls.methods.forEach { it.code?.visit(visitor) }
            cls.declaredConstructors.forEach { it.code?.visit(visitor) }
        }
    }
    return found
}
