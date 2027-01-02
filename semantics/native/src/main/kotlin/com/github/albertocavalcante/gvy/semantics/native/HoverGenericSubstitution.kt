// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.semantics.SemanticType
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.runtime.FormatHelper
import org.codehaus.groovy.transform.stc.ExtensionMethodNode
import java.lang.reflect.Modifier

/** Maximum display length of a substituted type argument before reverting to its raw type variable. */
const val MAX_SUBSTITUTION_LENGTH = 28

private const val MAX_HIERARCHY_WALK_DEPTH = 32
private const val MAX_TYPE_FORMAT_DEPTH = 8
private const val DEFAULT_SIGNATURE_LINE_LENGTH = 56
private const val METHOD_SYNTHETIC_FLAGS = Modifier.VOLATILE or Modifier.TRANSIENT

/** Call-site argument expressions and optional explicit generic type arguments (`Foo.<T>bar(x)`). */
data class HoverCallSite(
    val arguments: List<Expression> = emptyList(),
    val explicitTypeArguments: List<GenericsType> = emptyList(),
)

/** Extracts the call-site argument expressions from [call], or empty when unavailable. */
fun extractCallArguments(call: MethodCallExpression): List<Expression> = when (val args = call.arguments) {
    is TupleExpression -> args.expressions.orEmpty()
    else -> listOf(args)
}

/** Extracts both positional arguments and explicit method type arguments (`call.genericsTypes`) from [call]. */
fun extractCallSite(call: MethodCallExpression): HoverCallSite = HoverCallSite(
    arguments = extractCallArguments(call),
    explicitTypeArguments = call.genericsTypes?.toList().orEmpty(),
)

/**
 * Formats a method or constructor signature with bounded call-site generic substitution.
 */
@Suppress("LongParameterList")
fun formatSubstitutedMethodSignature(
    method: MethodNode,
    receiver: ClassNode,
    arguments: List<Expression> = emptyList(),
    displayModifiers: Int = defaultHoverDisplayModifiers(method),
    parameterNameOverrides: List<String> = emptyList(),
    isVarArgsOverride: Boolean = false,
    showAnnotations: Boolean = true,
    maxLineLength: Int = DEFAULT_SIGNATURE_LINE_LENGTH,
    maxSubstitutionLength: Int = MAX_SUBSTITUTION_LENGTH,
    explicitTypeArguments: List<GenericsType> = emptyList(),
): String = GenericSignatureFormatter.formatMethod(
    method = method,
    receiver = receiver,
    callSite = HoverCallSite(arguments, explicitTypeArguments),
    displayModifiers = displayModifiers,
    parameterNameOverrides = parameterNameOverrides,
    isVarArgsOverride = isVarArgsOverride,
    showAnnotations = showAnnotations,
    maxLineLength = maxLineLength,
    maxSubstitutionLength = maxSubstitutionLength,
)

/**
 * Formats a decompiled static GDK extension method (where parameter 0 is `self`) for an instance
 * call on [receiver] with bounded call-site generic substitution.
 */
@Suppress("LongParameterList")
fun formatSubstitutedExtensionSignature(
    extensionMethod: MethodNode,
    receiver: ClassNode,
    arguments: List<Expression> = emptyList(),
    parameterNameOverrides: List<String> = emptyList(),
    isVarArgsOverride: Boolean = false,
    maxLineLength: Int = DEFAULT_SIGNATURE_LINE_LENGTH,
    maxSubstitutionLength: Int = MAX_SUBSTITUTION_LENGTH,
    explicitTypeArguments: List<GenericsType> = emptyList(),
): String = GenericSignatureFormatter.formatDecompiledExtension(
    extensionMethod = extensionMethod,
    receiver = receiver,
    callSite = HoverCallSite(arguments, explicitTypeArguments),
    parameterNameOverrides = parameterNameOverrides,
    isVarArgsOverride = isVarArgsOverride,
    maxLineLength = maxLineLength,
    maxSubstitutionLength = maxSubstitutionLength,
)

/**
 * Attaches inferred generic [SemanticType.Known.typeArgs] onto a fresh copy of [receiver] when
 * [receiver] carries no AST generic arguments (e.g., `def orders = [new Order()]`).
 */
fun attachInferredTypeArguments(receiver: ClassNode, semanticType: SemanticType): ClassNode {
    if (receiver !== receiver.redirect() && !receiver.genericsTypes.isNullOrEmpty()) return receiver
    val known = semanticType as? SemanticType.Known ?: return receiver
    if (known.typeArgs.isEmpty()) return receiver
    val converted = known.typeArgs.map { arg -> semanticTypeToGenericsType(arg, depth = 0) ?: return receiver }
    return receiver.plainNodeReference.apply { setGenericsTypes(converted.toTypedArray()) }
}

/**
 * Matches a reflected binary method by [methodName], [isStatic], and erased [qualifiedParameters]
 * against non-synthetic, non-bridge methods declared on [decompiledOwner].
 */
fun matchDecompiledMethod(
    decompiledOwner: ClassNode,
    methodName: String,
    qualifiedParameters: List<String>,
    isStatic: Boolean,
): MethodNode? {
    val ownerGenerics = decompiledOwner.genericsTypes
    val sameShape = decompiledOwner.getDeclaredMethods(methodName).orEmpty().filter { candidate ->
        candidate.isStatic == isStatic && candidate.parameters.size == qualifiedParameters.size
    }
    val nonBridge = sameShape.filter { !it.isSynthetic && (it.modifiers and Modifier.VOLATILE) == 0 }
    val pool = if (nonBridge.isNotEmpty()) {
        nonBridge
    } else {
        // Visibility bridges (e.g., StringBuilder.length() -> package-private AbstractStringBuilder)
        // have ACC_BRIDGE and no non-bridge peer with the same name and arity.
        sameShape.filter { (it.modifiers and Modifier.VOLATILE) != 0 }
    }
    return pool.firstOrNull { candidate ->
        val scopes = listOf(candidate.genericsTypes, ownerGenerics)
        candidate.parameters.indices.all { index ->
            val actual = erasedJvmTypeName(candidate.parameters[index].type, scopes)
            actual == normalizeQualifiedParam(qualifiedParameters[index])
        }
    }
}

/**
 * Walks [type]'s actual supertype and interface hierarchy to [ancestorFqn] and returns its single
 * bound [GenericsType] (preserving wildcards inside nested invariant arguments), or null when
 * [ancestorFqn] is not an ancestor or has no concrete binding.
 */
internal fun resolveAncestorGenericsType(type: ClassNode, ancestorFqn: String): GenericsType? =
    AncestorGenericsResolver.resolve(type, ancestorFqn).values.singleOrNull()

internal fun resolveAncestorGenericsMap(type: ClassNode, ancestorFqn: String): Map<String, GenericsType> =
    AncestorGenericsResolver.resolve(type, ancestorFqn, preserveRootPlaceholders = true)

/**
 * Counts distinct non-synthetic, non-bridge callable overloads in [methods], deduplicating
 * overridden declarations by erased parameter signature.
 */
fun countDistinctMethodOverloads(methods: List<MethodNode>): Int = methods
    .asSequence()
    .filterNot { it.isSynthetic || (it.modifiers and Modifier.VOLATILE) != 0 }
    .map(::methodOverloadKey)
    .distinct()
    .count()

/** Returns a stable erased parameter-signature key for deduplicating method overloads. */
fun methodOverloadKey(method: MethodNode): String {
    val scopes = listOf(method.genericsTypes, method.declaringClass?.redirect()?.genericsTypes)
    return method.parameters.joinToString(",", prefix = "${method.name}(", postfix = ")") {
        erasedJvmTypeName(it.type, scopes)
    }
}

/**
 * Returns the effective call-site type of [expression], normalizing [ClassExpression] literals
 * (`String`, `int`) to parameterized `Class<T>` without mutating the AST.
 */
fun effectiveCallArgumentType(expression: Expression): ClassNode = GenericTypeHelpers.effectiveArgumentType(expression)

/** Returns whether [arguments] contain a dynamic or spread expression that prevents static overload disambiguation. */
fun hasDynamicOrSpreadArgument(arguments: List<Expression>): Boolean =
    arguments.any { it is SpreadExpression || ClassHelper.isDynamicTyped(effectiveCallArgumentType(it)) }

/** Returns whether [arguments] contain a Groovy spread argument (`*args`). */
fun hasSpreadArgument(arguments: List<Expression>): Boolean = arguments.any { it is SpreadExpression }

/** Returns the inclusive arity range accepted by [method], accounting for defaults and Groovy/Java varargs. */
fun methodArityRange(method: MethodNode): IntRange {
    val params = method.parameters.orEmpty()
    val hasVarargs = params.lastOrNull()?.let { it.isVarargs() || it.type.isArray } == true
    val requiredCount = params.count { !it.hasInitialExpression() }
    val min = if (hasVarargs && params.lastOrNull()?.hasInitialExpression() == false) {
        (requiredCount - 1).coerceAtLeast(0)
    } else {
        requiredCount
    }
    val max = if (hasVarargs) Int.MAX_VALUE else params.size
    return min..max
}

fun defaultHoverDisplayModifiers(method: MethodNode): Int {
    val extension = method as? ExtensionMethodNode
    val isInstanceExtension = extension != null && !extension.isStaticExtension
    val declared = if (isInstanceExtension) method.modifiers and Modifier.STATIC.inv() else method.modifiers
    val interfaceAbstract = if (method.declaringClass?.isInterface == true) Modifier.ABSTRACT else 0
    return declared and (Modifier.PUBLIC or METHOD_SYNTHETIC_FLAGS or interfaceAbstract).inv()
}

private object GenericBindingResolver {
    fun resolve(
        receiver: ClassNode,
        owner: ClassNode?,
        method: MethodNode?,
        callSite: HoverCallSite,
    ): Map<String, ClassNode> {
        val result = LinkedHashMap<String, ClassNode>()
        val extension = method as? ExtensionMethodNode
        val selfParamType = extension?.extensionMethodNode?.parameters?.firstOrNull()?.type
        if (selfParamType != null) {
            collectExtensionSelfBindings(receiver, selfParamType, result)
        } else {
            val targetOwner = owner ?: method?.declaringClass
            result.putAll(collectOwnerBindings(receiver, targetOwner))
        }

        val methodTypeParams = method?.genericsTypes.orEmpty()
        if (method != null && methodTypeParams.isNotEmpty()) {
            val shadowed = methodTypeParams.mapNotNull { it.name }.toSet()
            if (extension == null) {
                shadowed.forEach { result.remove(it) }
            }
            GenericTypeHelpers.bindExplicitMethodTypeArgs(methodTypeParams, callSite.explicitTypeArguments, result)
            val remainingParams = shadowed - result.keys
            if (remainingParams.isNotEmpty()) {
                inferMethodTypeParams(method.parameters, remainingParams, callSite.arguments, result)
            }
        }
        return result
    }

    fun resolveForDecompiledExtension(
        extensionMethod: MethodNode,
        receiver: ClassNode,
        callSite: HoverCallSite,
    ): Map<String, ClassNode> {
        val result = LinkedHashMap<String, ClassNode>()
        val selfParamType = extensionMethod.parameters.firstOrNull()?.type
        if (selfParamType != null) {
            collectExtensionSelfBindings(receiver, selfParamType, result)
        }
        val methodTypeParams = extensionMethod.genericsTypes.orEmpty()
        GenericTypeHelpers.bindExplicitMethodTypeArgs(methodTypeParams, callSite.explicitTypeArguments, result)
        val remaining = methodTypeParams.mapNotNull { it.name }.toSet() - result.keys
        if (remaining.isNotEmpty()) {
            val userParams = extensionMethod.parameters.drop(1).toTypedArray()
            inferMethodTypeParams(userParams, remaining, callSite.arguments, result)
        }
        return result
    }

    private data class AncestorQuery(val targetName: String, val owner: ClassNode?)

    fun collectOwnerBindings(receiver: ClassNode, owner: ClassNode?): Map<String, ClassNode> {
        val targetName = owner?.redirect()?.name
        val formalSource = if (owner != null && receiver.redirect().name == owner.redirect().name) owner else receiver
        val initialBindings = extractDirectBindings(receiver, formalSource, emptyMap())
        if (targetName == null || receiver.redirect().name == targetName) {
            return initialBindings
        }
        val query = AncestorQuery(targetName, owner)
        return bfsAncestorBindings(receiver, initialBindings, query).orEmpty()
    }

    private fun bfsAncestorBindings(
        receiver: ClassNode,
        initialBindings: Map<String, ClassNode>,
        query: AncestorQuery,
    ): Map<String, ClassNode>? {
        val visited = HashSet<String>()
        val queue = ArrayDeque<Pair<ClassNode, Map<String, ClassNode>>>()
        queue.addLast(receiver to initialBindings)
        var steps = 0

        while (queue.isNotEmpty() && steps < MAX_HIERARCHY_WALK_DEPTH) {
            val (current, bindings) = queue.removeFirst()
            val declared = current.redirect()
            if (visited.add(declared.name)) {
                steps++
                val match = expandSuperTypes(declared, bindings, query, queue)
                if (match != null) return match
            }
        }
        return null
    }

    private fun expandSuperTypes(
        declared: ClassNode,
        bindings: Map<String, ClassNode>,
        query: AncestorQuery,
        queue: ArrayDeque<Pair<ClassNode, Map<String, ClassNode>>>,
    ): Map<String, ClassNode>? {
        val superRefs = buildList {
            declared.getUnresolvedSuperClass(false)?.takeIf { it.name != "java.lang.Object" }?.let(::add)
            declared.interfaces.orEmpty().forEach(::add)
        }
        for (superRef in superRefs) {
            val isTarget = superRef.redirect().name == query.targetName
            val nextFormal = if (isTarget && query.owner != null) query.owner else superRef
            val nextBindings = extractDirectBindings(superRef, nextFormal, bindings)
            if (isTarget) return nextBindings
            queue.addLast(superRef to nextBindings)
        }
        return null
    }

    private fun collectExtensionSelfBindings(
        receiver: ClassNode,
        selfParamType: ClassNode,
        out: MutableMap<String, ClassNode>,
    ) {
        if (selfParamType.isGenericsPlaceHolder) {
            if (!ClassHelper.isDynamicTyped(receiver)) {
                out[selfParamType.unresolvedName] = receiver
            }
            return
        }
        val selfArgs = selfParamType.genericsTypes.orEmpty()
        if (selfArgs.isEmpty()) return

        val ownerBindings = collectOwnerBindings(receiver, selfParamType.redirect())
        val formalParams = selfParamType.redirect().genericsTypes.orEmpty()
        for (index in selfArgs.indices) {
            val formalName = formalParams.getOrNull(index)?.name
            val resolved = formalName?.let(ownerBindings::get)
            if (resolved != null) {
                val selfArg = selfArgs[index]
                if (selfArg.isPlaceholder) {
                    out[selfArg.name] = resolved
                } else if (selfArg.type?.isGenericsPlaceHolder == true) {
                    out[selfArg.type.unresolvedName] = resolved
                }
            }
        }
    }

    private fun extractDirectBindings(
        actualNode: ClassNode,
        formalNode: ClassNode,
        parentBindings: Map<String, ClassNode>,
    ): Map<String, ClassNode> {
        if (actualNode === actualNode.redirect()) return emptyMap()
        val formalParams = formalNode.redirect().genericsTypes.orEmpty()
        val actualArgs = actualNode.genericsTypes.orEmpty()
        if (formalParams.isEmpty() || actualArgs.isEmpty()) return emptyMap()

        val mapped = LinkedHashMap<String, ClassNode>()
        val count = minOf(formalParams.size, actualArgs.size)
        for (index in 0 until count) {
            val paramName = formalParams[index].name
            val arg = actualArgs[index]
            val resolved = if (paramName != null) {
                GenericTypeHelpers.resolveGenericArg(arg, parentBindings)
            } else {
                null
            }
            if (paramName != null && resolved != null &&
                !GenericTypeHelpers.isIdentityPlaceholder(resolved, paramName)
            ) {
                mapped[paramName] = resolved
            }
        }
        return mapped
    }

    private fun inferMethodTypeParams(
        parameters: Array<Parameter>,
        paramNames: Set<String>,
        arguments: List<Expression>,
        out: MutableMap<String, ClassNode>,
    ) {
        if (arguments.isEmpty() || parameters.isEmpty()) return
        val hasSpread = arguments.any { it is SpreadExpression }
        val lastParam = parameters.last()
        val hasVarArgs = lastParam.type.isArray
        val fixedCount = if (hasVarArgs) parameters.lastIndex else parameters.size
        val hasDefaults = (0 until fixedCount).any { parameters[it].hasInitialExpression() }
        if (hasSpread && hasDefaults) return

        val candidates = LinkedHashMap<String, MutableList<ClassNode>>()
        val positionalArgs = arguments.takeWhile { it !is SpreadExpression }
        val activeFixed = if (hasSpread) {
            parameters.take(fixedCount)
        } else {
            GenericTypeHelpers.selectActiveFixedParameters(parameters, fixedCount, positionalArgs.size)
        }

        for (index in 0 until minOf(activeFixed.size, positionalArgs.size)) {
            unifyArgumentIfConcrete(activeFixed[index].type, positionalArgs[index], paramNames, candidates)
        }
        if (hasVarArgs && positionalArgs.size >= parameters.size) {
            unifyVarargsArguments(lastParam.type, positionalArgs.drop(fixedCount), hasSpread, paramNames, candidates)
        }

        GenericTypeHelpers.commitUnambiguousInferred(candidates, out)
    }

    private fun unifyVarargsArguments(
        varargsArrayType: ClassNode,
        varargsArgs: List<Expression>,
        hasSpread: Boolean,
        paramNames: Set<String>,
        candidates: MutableMap<String, MutableList<ClassNode>>,
    ) {
        val singleArg = varargsArgs.singleOrNull()
        if (singleArg != null && singleArg.type.isArray) {
            if (!hasSpread) {
                unifyArgumentIfConcrete(varargsArrayType, singleArg, paramNames, candidates)
            }
        } else {
            val component = varargsArrayType.componentType
            for (arg in varargsArgs) {
                unifyArgumentIfConcrete(component, arg, paramNames, candidates)
            }
        }
    }

    private fun unifyArgumentIfConcrete(
        paramType: ClassNode,
        argExpr: Expression,
        paramNames: Set<String>,
        candidates: MutableMap<String, MutableList<ClassNode>>,
    ) {
        val isNull = argExpr is ConstantExpression && argExpr.isNullExpression
        if (isNull) return
        val argType = GenericTypeHelpers.effectiveArgumentType(argExpr)
        if (!ClassHelper.isDynamicTyped(argType)) {
            unifyParameterType(paramType, argType, paramNames, candidates, depth = 0)
        }
    }

    private fun unifyParameterType(
        paramType: ClassNode,
        argType: ClassNode,
        targetParams: Set<String>,
        out: MutableMap<String, MutableList<ClassNode>>,
        depth: Int,
    ) {
        if (depth >= MAX_TYPE_FORMAT_DEPTH) return
        val isPlaceholder = paramType.isGenericsPlaceHolder ||
            (!paramType.isResolved && paramType.unresolvedName in targetParams)
        if (isPlaceholder && paramType.unresolvedName in targetParams) {
            val boxed = if (ClassHelper.isPrimitiveType(argType)) ClassHelper.getWrapper(argType) else argType
            out.getOrPut(paramType.unresolvedName) { mutableListOf() }.add(boxed)
            return
        }
        if (paramType.isArray && argType.isArray) {
            unifyParameterType(paramType.componentType, argType.componentType, targetParams, out, depth + 1)
            return
        }
        val paramArgs = paramType.genericsTypes?.toList().orEmpty()
        if (paramArgs.isNotEmpty()) {
            unifyGenericArguments(paramType, paramArgs, argType, targetParams, out, depth)
        }
    }

    @Suppress("LongParameterList")
    private fun unifyGenericArguments(
        paramType: ClassNode,
        paramArgs: List<GenericsType>,
        argType: ClassNode,
        targetParams: Set<String>,
        out: MutableMap<String, MutableList<ClassNode>>,
        depth: Int,
    ) {
        val argBindings = collectOwnerBindings(argType, paramType.redirect())
        val formalParams = paramType.redirect().genericsTypes.orEmpty()
        for (index in paramArgs.indices) {
            val formalName = formalParams.getOrNull(index)?.name
            val actualArg = formalName?.let(argBindings::get)
            if (actualArg != null) {
                val pArg = paramArgs[index]
                if (pArg.isPlaceholder && pArg.name in targetParams) {
                    out.getOrPut(pArg.name) { mutableListOf() }.add(actualArg)
                } else if (!pArg.isWildcard && pArg.type != null) {
                    unifyParameterType(pArg.type, actualArg, targetParams, out, depth + 1)
                }
            }
        }
    }
}

private object GenericTypeHelpers {
    fun selectActiveFixedParameters(
        parameters: Array<out Parameter>,
        fixedCount: Int,
        argCount: Int,
    ): List<Parameter> {
        if (argCount >= fixedCount) return parameters.take(fixedCount)
        val defaultIndices = (0 until fixedCount).filter { parameters[it].hasInitialExpression() }
        val toOmit = fixedCount - argCount
        if (toOmit > defaultIndices.size) return emptyList()
        val omitted = defaultIndices.takeLast(toOmit).toSet()
        return (0 until fixedCount).filter { it !in omitted }.map { parameters[it] }
    }

    fun commitUnambiguousInferred(candidates: Map<String, List<ClassNode>>, out: MutableMap<String, ClassNode>) {
        for ((name, inferredTypes) in candidates) {
            val distinctKeys = inferredTypes.map { structuralTypeKey(it) }.distinct()
            if (distinctKeys.size == 1) {
                out[name] = inferredTypes.first()
            }
        }
    }

    fun structuralTypeKey(type: ClassNode, depth: Int = 0): String = when {
        depth >= MAX_TYPE_FORMAT_DEPTH -> type.redirect().name
        type.isArray -> "${structuralTypeKey(type.componentType, depth + 1)}[]"
        type.isGenericsPlaceHolder -> "?placeholder:${type.unresolvedName}"
        else -> {
            val base = type.redirect().name
            val args = type.genericsTypes?.takeIf { it.isNotEmpty() && type !== type.redirect() }
            if (args == null) {
                base
            } else {
                args.joinToString(",", "$base<", ">") { structuralGenericKey(it, depth + 1) }
            }
        }
    }

    private fun structuralGenericKey(gt: GenericsType, depth: Int): String = when {
        gt.isPlaceholder -> "?placeholder:${gt.name}"
        gt.isWildcard -> buildString {
            append('?')
            gt.lowerBound?.let { append(" super ").append(structuralTypeKey(it, depth + 1)) }
            gt.upperBounds
                ?.filter { it.isGenericsPlaceHolder || it.name != "java.lang.Object" }
                ?.takeIf { it.isNotEmpty() }
                ?.let { bounds ->
                    append(" extends ")
                    append(bounds.joinToString("&") { structuralTypeKey(it, depth + 1) })
                }
        }
        gt.type != null -> structuralTypeKey(gt.type, depth + 1)
        else -> gt.name.orEmpty()
    }

    fun formatModifiers(modifiers: Int): String {
        val parts = mutableListOf<String>()
        if (Modifier.isPrivate(modifiers)) parts += "private"
        if (Modifier.isProtected(modifiers)) parts += "protected"
        if (Modifier.isStatic(modifiers)) parts += "static"
        if (Modifier.isFinal(modifiers)) parts += "final"
        if (Modifier.isAbstract(modifiers)) parts += "abstract"
        if (Modifier.isSynchronized(modifiers)) parts += "synchronized"
        return parts.joinToString(" ")
    }

    fun isIdentityPlaceholder(node: ClassNode, paramName: String): Boolean =
        node.isGenericsPlaceHolder && node.unresolvedName == paramName

    fun bindExplicitMethodTypeArgs(
        formalParams: Array<out GenericsType>,
        explicitArgs: List<GenericsType>,
        out: MutableMap<String, ClassNode>,
    ) {
        if (explicitArgs.isEmpty()) return
        val count = minOf(formalParams.size, explicitArgs.size)
        for (index in 0 until count) {
            val paramName = formalParams[index].name
            val arg = explicitArgs[index]
            val isConcrete = !arg.isWildcard && !arg.isPlaceholder
            val argType = arg.type
            if (paramName != null && isConcrete && argType != null) {
                out[paramName] = argType
            }
        }
    }

    fun effectiveArgumentType(argExpr: Expression): ClassNode {
        if (argExpr is ClassExpression) {
            val rawTarget = argExpr.type
            val boxed = if (ClassHelper.isPrimitiveType(rawTarget)) ClassHelper.getWrapper(rawTarget) else rawTarget
            return ClassHelper.CLASS_Type.plainNodeReference.apply {
                setGenericsTypes(arrayOf(GenericsType(boxed)))
            }
        }
        return argExpr.type
    }

    fun resolveGenericArg(arg: GenericsType, bindings: Map<String, ClassNode>): ClassNode? = when {
        arg.isWildcard -> null
        arg.isPlaceholder -> bindings[arg.name]
        arg.type == null -> null
        arg.type.isGenericsPlaceHolder -> bindings[arg.type.unresolvedName]
        else -> substituteTypeNode(arg.type, bindings, depth = 0)
    }

    private fun substituteTypeNode(type: ClassNode, bindings: Map<String, ClassNode>, depth: Int): ClassNode {
        if (depth >= MAX_TYPE_FORMAT_DEPTH || bindings.isEmpty()) return type
        if (type.isGenericsPlaceHolder) return bindings[type.unresolvedName] ?: type
        if (type.isArray) {
            val substituted = substituteTypeNode(type.componentType, bindings, depth + 1)
            return if (substituted === type.componentType) type else substituted.makeArray()
        }
        val args = type.genericsTypes?.takeIf { it.isNotEmpty() } ?: return type
        var changed = false
        val newArgs = Array(args.size) { index ->
            val gt = args[index]
            val replaced = if (!gt.isWildcard) resolveGenericArg(gt, bindings) else null
            if (replaced != null && replaced !== gt.type) {
                changed = true
                GenericsType(replaced)
            } else {
                gt
            }
        }
        return if (changed) type.plainNodeReference.apply { setGenericsTypes(newArgs) } else type
    }
}

private object AncestorGenericsResolver {
    fun resolve(
        receiver: ClassNode,
        targetName: String,
        preserveRootPlaceholders: Boolean = false,
    ): Map<String, GenericsType> {
        val initial = extractBindings(receiver, emptyMap(), preserveRootPlaceholders)
        if (receiver.redirect().name == targetName) return initial
        return bfs(receiver, initial, targetName).orEmpty()
    }

    private fun bfs(
        receiver: ClassNode,
        initial: Map<String, GenericsType>,
        targetName: String,
    ): Map<String, GenericsType>? {
        val visited = HashSet<String>()
        val queue = ArrayDeque<Pair<ClassNode, Map<String, GenericsType>>>()
        queue.addLast(receiver to initial)
        var steps = 0

        while (queue.isNotEmpty() && steps < MAX_HIERARCHY_WALK_DEPTH) {
            val (current, bindings) = queue.removeFirst()
            val declared = current.redirect()
            if (visited.add(declared.name)) {
                steps++
                val match = expandSuperTypes(declared, bindings, targetName, queue)
                if (match != null) return match
            }
        }
        return null
    }

    private fun expandSuperTypes(
        declared: ClassNode,
        bindings: Map<String, GenericsType>,
        targetName: String,
        queue: ArrayDeque<Pair<ClassNode, Map<String, GenericsType>>>,
    ): Map<String, GenericsType>? {
        val superRefs = buildList {
            declared.getUnresolvedSuperClass(false)?.takeIf { it.name != "java.lang.Object" }?.let(::add)
            declared.interfaces.orEmpty().forEach(::add)
        }
        for (superRef in superRefs) {
            val nextBindings = extractBindings(superRef, bindings)
            if (superRef.redirect().name == targetName) return nextBindings
            queue.addLast(superRef to nextBindings)
        }
        return null
    }

    private fun extractBindings(
        actualNode: ClassNode,
        parentBindings: Map<String, GenericsType>,
        preserveUnboundPlaceholders: Boolean = false,
    ): Map<String, GenericsType> {
        if (actualNode === actualNode.redirect()) return emptyMap()
        val formalParams = actualNode.redirect().genericsTypes.orEmpty()
        val actualArgs = actualNode.genericsTypes.orEmpty()
        if (formalParams.isEmpty() || actualArgs.isEmpty()) return emptyMap()

        val mapped = LinkedHashMap<String, GenericsType>()
        val count = minOf(formalParams.size, actualArgs.size)
        for (index in 0 until count) {
            val paramName = formalParams[index].name
            val resolved = if (paramName != null) {
                substituteGenericsType(actualArgs[index], parentBindings, depth = 0)
                    ?: actualArgs[index].takeIf { preserveUnboundPlaceholders }
            } else {
                null
            }
            if (paramName != null && resolved != null) {
                mapped[paramName] = resolved
            }
        }
        return mapped
    }

    private fun substituteGenericsType(
        arg: GenericsType,
        bindings: Map<String, GenericsType>,
        depth: Int,
    ): GenericsType? {
        if (depth >= MAX_TYPE_FORMAT_DEPTH) return null
        return when {
            arg.isWildcard -> substituteWildcard(arg, bindings, depth)
            arg.isPlaceholder -> bindings[arg.name]
            arg.type == null -> null
            arg.type.isGenericsPlaceHolder -> bindings[arg.type.unresolvedName]
            else -> substituteClassNode(arg.type, bindings, depth)?.let(::GenericsType)
        }
    }

    private fun substituteWildcard(arg: GenericsType, bindings: Map<String, GenericsType>, depth: Int): GenericsType {
        val lower = arg.lowerBound
        if (lower != null) {
            return substituteClassNode(lower, bindings, depth + 1)?.let { resolvedLower ->
                GenericsType(ClassHelper.OBJECT_TYPE.plainNodeReference, null, resolvedLower).apply {
                    isWildcard = true
                }
            } ?: unboundedWildcard()
        }
        val singleUpper = arg.upperBounds
            ?.filter { it.isGenericsPlaceHolder || it.name != "java.lang.Object" }
            .orEmpty()
            .singleOrNull()
            ?: return unboundedWildcard()
        return substituteWildcardUpper(singleUpper, bindings, depth)
    }

    private fun substituteWildcardUpper(
        upper: ClassNode,
        bindings: Map<String, GenericsType>,
        depth: Int,
    ): GenericsType = if (upper.isGenericsPlaceHolder) {
        val bound = bindings[upper.unresolvedName]
        when {
            bound == null -> unboundedWildcard()
            bound.isWildcard -> if (bound.lowerBound == null) bound else unboundedWildcard()
            else -> bound.type?.let(::covariantWildcard) ?: unboundedWildcard()
        }
    } else {
        substituteClassNode(upper, bindings, depth + 1)?.let(::covariantWildcard) ?: unboundedWildcard()
    }

    private fun substituteClassNode(type: ClassNode, bindings: Map<String, GenericsType>, depth: Int): ClassNode? =
        when {
            depth >= MAX_TYPE_FORMAT_DEPTH -> type
            type.isGenericsPlaceHolder ->
                bindings[type.unresolvedName]?.takeUnless { it.isWildcard || it.isPlaceholder }?.type
            type.isArray -> substituteClassNode(type.componentType, bindings, depth + 1)?.let { comp ->
                if (comp === type.componentType) type else comp.makeArray()
            }
            else -> substituteParameterizedClassNode(type, bindings, depth)
        }

    private fun substituteParameterizedClassNode(
        type: ClassNode,
        bindings: Map<String, GenericsType>,
        depth: Int,
    ): ClassNode {
        val args = type.genericsTypes?.takeIf { it.isNotEmpty() } ?: return type
        if (bindings.isEmpty()) return type
        var changed = false
        val newArgs = Array(args.size) { index ->
            val gt = args[index]
            val replaced = substituteGenericsType(gt, bindings, depth + 1) ?: unboundedWildcard()
            if (replaced !== gt) changed = true
            replaced
        }
        return if (changed) type.plainNodeReference.apply { setGenericsTypes(newArgs) } else type
    }

    private fun covariantWildcard(upper: ClassNode): GenericsType =
        GenericsType(ClassHelper.OBJECT_TYPE.plainNodeReference, arrayOf(upper), null).apply {
            isWildcard = true
        }

    private fun unboundedWildcard(): GenericsType =
        GenericsType(ClassHelper.OBJECT_TYPE.plainNodeReference).apply { isWildcard = true }
}

private object GenericSignatureFormatter {
    @Suppress("LongParameterList")
    fun formatMethod(
        method: MethodNode,
        receiver: ClassNode,
        callSite: HoverCallSite,
        displayModifiers: Int,
        parameterNameOverrides: List<String>,
        isVarArgsOverride: Boolean,
        showAnnotations: Boolean,
        maxLineLength: Int,
        maxSubstitutionLength: Int,
    ): String {
        val bindings = GenericBindingResolver.resolve(
            receiver,
            method.declaringClass,
            method,
            callSite,
        )
        val effectiveBindings = filterBoundedBindings(bindings, maxSubstitutionLength)
        return renderSignature(
            method = method,
            receiver = receiver,
            parameters = method.parameters,
            effectiveBindings = effectiveBindings,
            displayModifiers = displayModifiers,
            parameterNameOverrides = parameterNameOverrides,
            isVarArgsOverride = isVarArgsOverride,
            showAnnotations = showAnnotations,
            maxLineLength = maxLineLength,
            maxSubstitutionLength = maxSubstitutionLength,
        )
    }

    @Suppress("LongParameterList")
    fun formatDecompiledExtension(
        extensionMethod: MethodNode,
        receiver: ClassNode,
        callSite: HoverCallSite,
        parameterNameOverrides: List<String>,
        isVarArgsOverride: Boolean,
        maxLineLength: Int,
        maxSubstitutionLength: Int,
    ): String {
        val bindings = GenericBindingResolver.resolveForDecompiledExtension(
            extensionMethod,
            receiver,
            callSite,
        )
        val effectiveBindings = filterBoundedBindings(bindings, maxSubstitutionLength)
        val userParams = extensionMethod.parameters.drop(1).toTypedArray()
        return renderSignature(
            method = extensionMethod,
            receiver = receiver,
            parameters = userParams,
            effectiveBindings = effectiveBindings,
            displayModifiers = 0,
            parameterNameOverrides = parameterNameOverrides,
            isVarArgsOverride = isVarArgsOverride,
            showAnnotations = false,
            maxLineLength = maxLineLength,
            maxSubstitutionLength = maxSubstitutionLength,
        )
    }

    @Suppress("LongParameterList")
    private fun renderSignature(
        method: MethodNode,
        receiver: ClassNode,
        parameters: Array<Parameter>,
        effectiveBindings: Map<String, ClassNode>,
        displayModifiers: Int,
        parameterNameOverrides: List<String>,
        isVarArgsOverride: Boolean,
        showAnnotations: Boolean,
        maxLineLength: Int,
        maxSubstitutionLength: Int,
    ): String = buildString {
        if (showAnnotations) appendAnnotations(method.annotations, "\n")
        val mods = GenericTypeHelpers.formatModifiers(displayModifiers)
        if (mods.isNotBlank()) {
            append(mods)
            append(' ')
        }

        val remainingTypeParams = method.genericsTypes.orEmpty().filter { it.name !in effectiveBindings }
        if (remainingTypeParams.isNotEmpty()) {
            append(
                remainingTypeParams.joinToString(", ", "<", ">") { param ->
                    formatTypeParamDeclaration(param, effectiveBindings, maxSubstitutionLength)
                },
            )
            append(' ')
        }

        if (method is ConstructorNode) {
            append(method.declaringClass?.displayName() ?: receiver.displayName())
        } else {
            append(formatType(method.returnType, effectiveBindings, maxSubstitutionLength, depth = 0))
            append(' ')
            append(method.name)
        }

        val params = formatParameters(
            parameters,
            effectiveBindings,
            parameterNameOverrides,
            isVarArgsOverride,
            showAnnotations,
            maxSubstitutionLength,
        )
        appendParameters(params, maxLineLength)

        val exceptions = method.exceptions.orEmpty()
        if (exceptions.isNotEmpty()) {
            append(" throws ")
            append(exceptions.joinToString(", ") { it.displayName() })
        }
    }

    fun formatType(type: ClassNode, bindings: Map<String, ClassNode>, maxSubstitutionLength: Int, depth: Int): String =
        when {
            depth >= MAX_TYPE_FORMAT_DEPTH -> type.displayName()
            type.isArray -> formatType(type.componentType, bindings, maxSubstitutionLength, depth + 1) + "[]"
            type.isGenericsPlaceHolder || (!type.isResolved && type.unresolvedName in bindings) ->
                substitutePlaceholder(type.unresolvedName, bindings, maxSubstitutionLength)
            else -> {
                val args = type.genericsTypes?.takeIf { it.isNotEmpty() }
                if (args == null) {
                    type.displayName()
                } else {
                    val renderedArgs = args.joinToString(", ") { gt ->
                        formatGenericArg(gt, bindings, maxSubstitutionLength, depth + 1)
                    }
                    "${type.displayName()}<$renderedArgs>"
                }
            }
        }

    private fun substitutePlaceholder(
        name: String,
        bindings: Map<String, ClassNode>,
        maxSubstitutionLength: Int,
    ): String {
        val bound = bindings[name] ?: return name
        val formatted = bound.displayNameWithArguments()
        return if (formatted.length <= maxSubstitutionLength) formatted else name
    }

    private fun formatGenericArg(
        gt: GenericsType,
        bindings: Map<String, ClassNode>,
        maxSubstitutionLength: Int,
        depth: Int,
    ): String = when {
        gt.isPlaceholder -> substitutePlaceholder(gt.name, bindings, maxSubstitutionLength)
        gt.isWildcard -> formatWildcard(gt, bindings, maxSubstitutionLength, depth)
        else -> gt.type?.let { formatType(it, bindings, maxSubstitutionLength, depth) } ?: gt.displayText()
    }

    private fun formatWildcard(
        gt: GenericsType,
        bindings: Map<String, ClassNode>,
        maxSubstitutionLength: Int,
        depth: Int,
    ): String {
        val lower = gt.lowerBound
        val upper = gt.upperBounds?.filter { it.isGenericsPlaceHolder || it.name != "java.lang.Object" }.orEmpty()
        return when {
            lower != null -> "? super ${formatType(lower, bindings, maxSubstitutionLength, depth)}"
            upper.isNotEmpty() -> "? extends " + upper.joinToString(" & ") {
                formatType(it, bindings, maxSubstitutionLength, depth)
            }
            else -> "?"
        }
    }

    private fun filterBoundedBindings(
        bindings: Map<String, ClassNode>,
        maxSubstitutionLength: Int,
    ): Map<String, ClassNode> {
        if (bindings.isEmpty()) return emptyMap()
        val filtered = LinkedHashMap<String, ClassNode>()
        for ((name, bound) in bindings) {
            if (!bound.isGenericsPlaceHolder && bound.displayNameWithArguments().length <= maxSubstitutionLength) {
                filtered[name] = bound
            }
        }
        return filtered
    }

    @Suppress("LongParameterList")
    private fun formatParameters(
        parameters: Array<Parameter>,
        bindings: Map<String, ClassNode>,
        nameOverrides: List<String>,
        isVarArgsOverride: Boolean,
        showAnnotations: Boolean,
        maxSubstitutionLength: Int,
    ): List<String> = parameters.mapIndexed { index, param ->
        buildString {
            if (showAnnotations) appendAnnotations(param.annotations, " ")
            val isVarArgs =
                param.isVarargs() || (isVarArgsOverride && index == parameters.lastIndex && param.type.isArray)
            val renderedType = if (isVarArgs) {
                formatType(param.type.componentType, bindings, maxSubstitutionLength, depth = 0) + "..."
            } else {
                formatType(param.type, bindings, maxSubstitutionLength, depth = 0)
            }
            append(renderedType)
            append(' ')
            append(nameOverrides.getOrNull(index)?.takeIf { it.isNotBlank() } ?: param.name)
            if (param.hasInitialExpression()) {
                val constant = param.initialExpression as? ConstantExpression
                val valueText = if (constant != null && constant.value is String) {
                    FormatHelper.inspect(constant.value)
                } else {
                    param.initialExpression.text
                }
                append(" = ")
                append(valueText)
            }
        }
    }

    private fun StringBuilder.appendParameters(params: List<String>, maxLineLength: Int) {
        val oneline = params.joinToString(", ")
        if (length + oneline.length + 2 > maxLineLength && params.size > 1) {
            append("(\n")
            params.forEachIndexed { index, param ->
                append("    ")
                append(param)
                if (index < params.lastIndex) append(',')
                append('\n')
            }
            append(')')
        } else {
            append('(')
            append(oneline)
            append(')')
        }
    }

    private fun StringBuilder.appendAnnotations(annotations: List<AnnotationNode>, trailing: String) {
        for (annotation in annotations) {
            append('@')
            append(annotation.classNode.displayName())
            if (annotation.members.isNotEmpty()) {
                append('(')
                append(annotation.members.entries.joinToString(", ") { (k, v) -> "$k = ${v.text}" })
                append(')')
            }
            append(trailing)
        }
    }

    private fun formatTypeParamDeclaration(
        param: GenericsType,
        bindings: Map<String, ClassNode>,
        maxSubstitutionLength: Int,
    ): String {
        val bounds = param.upperBounds?.filter { it.isGenericsPlaceHolder || it.name != "java.lang.Object" }.orEmpty()
        if (bounds.isEmpty()) return param.name
        val formattedBounds = bounds.joinToString(" & ") { bound ->
            formatType(bound, bindings, maxSubstitutionLength, depth = 0)
        }
        return "${param.name} extends $formattedBounds"
    }
}

private fun semanticTypeToGenericsType(type: SemanticType, depth: Int): GenericsType? {
    if (depth >= MAX_TYPE_FORMAT_DEPTH) return null
    return when (type) {
        is SemanticType.Known -> {
            val base = ClassHelper.make(type.fqn).plainNodeReference
            val args = type.typeArgs.mapNotNull { semanticTypeToGenericsType(it, depth + 1) }
            if (args.isNotEmpty()) base.setGenericsTypes(args.toTypedArray())
            GenericsType(base)
        }
        is SemanticType.Array -> {
            val comp = semanticTypeToGenericsType(type.componentType, depth + 1)?.type ?: return null
            GenericsType(comp.makeArray())
        }
        else -> null
    }
}

private fun erasedJvmTypeName(type: ClassNode, typeParamScopes: List<Array<GenericsType>?>): String {
    var current = type
    var dims = 0
    while (current.isArray) {
        dims++
        current = current.componentType
    }
    val base = if (current.isGenericsPlaceHolder) {
        resolvePlaceholderErasure(current, typeParamScopes)
    } else {
        current.redirect().name
    }
    return base + "[]".repeat(dims)
}

private fun resolvePlaceholderErasure(placeholder: ClassNode, typeParamScopes: List<Array<GenericsType>?>): String {
    val directBound = placeholder.genericsTypes?.firstOrNull()?.upperBounds?.firstOrNull()
    if (directBound != null) return directBound.redirect().name
    val name = placeholder.unresolvedName
    for (scope in typeParamScopes) {
        val decl = scope?.firstOrNull { it.name == name }
        val bound = decl?.upperBounds?.firstOrNull()
        if (bound != null) return bound.redirect().name
    }
    return "java.lang.Object"
}

private fun normalizeQualifiedParam(param: String): String =
    if (param.endsWith("...")) param.removeSuffix("...") + "[]" else param
