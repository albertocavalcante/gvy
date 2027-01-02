// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isDerivedFromSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.lang.reflect.Modifier

private const val OUTER_INSTANCE_PARAM = "\$p\$"
private const val DEFAULT_CTOR_LINE_LENGTH = 56
private val MAP_TYPE: ClassNode = ClassHelper.makeWithoutCaching("java.util.Map")

/**
 * Returns a one-line class context header for generic, subtyped, anonymous, `super(...)`, or
 * `this(...)` constructor hovers, or null for plain non-generic, non-subtyped constructors.
 */
fun constructorContextHeader(
    constructed: ClassNode,
    enclosing: ClassNode?,
    isSuperCall: Boolean,
    isThisCall: Boolean,
    isAnonymous: Boolean,
): String? = try {
    buildConstructorContextHeader(constructed, enclosing, isSuperCall, isThisCall, isAnonymous)
} catch (_: LinkageError) {
    null
} catch (_: TypeNotPresentException) {
    null
}

private fun buildConstructorContextHeader(
    constructed: ClassNode,
    enclosing: ClassNode?,
    isSuperCall: Boolean,
    isThisCall: Boolean,
    isAnonymous: Boolean,
): String? {
    val target = when {
        isSuperCall || isThisCall -> (enclosing ?: constructed).redirect()
        else -> constructed.redirect()
    }
    val hasGenerics = !target.genericsTypes.isNullOrEmpty()
    val superClass = (target.getUnresolvedSuperClass(false) ?: target.superClass)
        ?.takeIf { ConstructorHeaderFormatter.shouldShowSuperClass(target, it) }
    val interfaces = ConstructorHeaderFormatter.visibleInterfaces(target)
    val isSubtyped = superClass != null || interfaces.isNotEmpty()
    val isSpecialOrAnonymous = isSuperCall || isThisCall || isAnonymous
    if (!isSpecialOrAnonymous && !hasGenerics && !isSubtyped) {
        return null
    }
    return ConstructorHeaderFormatter.format(target, superClass, interfaces)
}

/**
 * Extracts positional source arguments of [call], stripping any synthetic outer-instance `$p$`
 * argument Groovy prepends for non-static inner classes.
 */
fun extractConstructorCallArguments(call: ConstructorCallExpression): List<Expression> {
    val passed = when (val args = call.arguments) {
        is TupleExpression -> args.expressions.orEmpty()
        else -> listOf(args)
    }
    val first = passed.firstOrNull() as? VariableExpression
    return if (first?.isThisExpression == true && first.lineNumber <= 0) passed.drop(1) else passed
}

/**
 * Returns visible constructors on [owner] normalized by stripping synthetic `$p$` outer-instance
 * parameters so overload selection aligns with [extractConstructorCallArguments].
 */
fun visibleConstructors(
    owner: ClassNode,
    callerClass: ClassNode? = null,
    isSuperCall: Boolean = false,
    isThisCall: Boolean = false,
    isAnonymousSubclass: Boolean = false,
): List<MethodNode> = try {
    val target = owner.redirect()
    val samePackage = callerClass != null &&
        callerClass.redirect().packageName.orEmpty() == target.packageName.orEmpty()
    val sameNest = callerClass != null && isSameOuterNest(callerClass.redirect(), target)
    val allowProtected = isSuperCall || isAnonymousSubclass
    target.declaredConstructors.orEmpty()
        .filter { ctor ->
            !ctor.isSynthetic && isConstructorAccessible(ctor, isThisCall, allowProtected, samePackage, sameNest)
        }
        .map(::stripSyntheticOuterParam)
} catch (_: LinkageError) {
    emptyList()
} catch (_: TypeNotPresentException) {
    emptyList()
}

/**
 * Returns whether [owner] declares an explicit single-parameter constructor that accepts a `Map`,
 * meaning `new Owner(k: v)` invokes that constructor rather than Groovy's property-setting map ctor.
 */
fun hasExplicitMapConstructor(owner: ClassNode): Boolean = try {
    owner.redirect().declaredConstructors.orEmpty().any { ctor ->
        !ctor.isSynthetic && isExplicitSingleMapConstructor(stripSyntheticOuterParam(ctor))
    }
} catch (_: LinkageError) {
    false
} catch (_: TypeNotPresentException) {
    false
}

/**
 * Formats a resolved constructor signature with call-site generic substitution from [callSiteType].
 */
fun formatConstructorSignature(
    constructor: MethodNode,
    callSiteType: ClassNode,
    arguments: List<Expression>,
    maxLineLength: Int = DEFAULT_CTOR_LINE_LENGTH,
    maxSubstitutionLength: Int = MAX_SUBSTITUTION_LENGTH,
): String = formatSubstitutedMethodSignature(
    method = stripSyntheticOuterParam(constructor),
    receiver = callSiteType,
    arguments = arguments,
    displayModifiers = 0,
    maxLineLength = maxLineLength,
    maxSubstitutionLength = maxSubstitutionLength,
)

/**
 * Resolves the named keys of a Groovy map-style constructor call (`new Person(name: 'Ada', age: 30)`)
 * to their declared non-static property, field, or JavaBean setter types on [constructed].
 */
fun resolveMapConstructorProperties(constructed: ClassNode, call: ConstructorCallExpression): List<String> = try {
    val mapExpr = extractMapArgument(call) ?: return emptyList()
    val owner = constructed.redirect()
    mapExpr.mapEntryExpressions.orEmpty().mapNotNull { entry ->
        val key = (entry.keyExpression as? ConstantExpression)?.value as? String ?: return@mapNotNull null
        val type = MapConstructorPropertyResolver.resolve(owner, key, entry.valueExpression) ?: return@mapNotNull null
        val displayType = if (ClassHelper.isDynamicTyped(type)) "def" else type.displayNameWithArguments()
        "$key: $displayType"
    }
} catch (_: LinkageError) {
    emptyList()
} catch (_: TypeNotPresentException) {
    emptyList()
}

private fun isConstructorAccessible(
    ctor: ConstructorNode,
    isThisCall: Boolean,
    allowProtected: Boolean,
    samePackage: Boolean,
    sameNest: Boolean,
): Boolean = when {
    ctor.isPublic -> true
    isThisCall || sameNest -> true
    ctor.isPrivate -> false
    ctor.isProtected -> allowProtected || samePackage
    else -> samePackage
}

private fun isSameOuterNest(a: ClassNode, b: ClassNode): Boolean = outermostClass(a).name == outermostClass(b).name

private fun outermostClass(cls: ClassNode): ClassNode {
    var current = cls
    var depth = 0
    while (current.outerClass != null && depth < MAX_OUTER_DEPTH) {
        current = current.outerClass.redirect()
        depth++
    }
    return current
}

private const val MAX_OUTER_DEPTH = 16

private fun stripSyntheticOuterParam(ctor: MethodNode): MethodNode {
    val ownParams = ctor.parameters.dropWhile { it.name == OUTER_INSTANCE_PARAM }.toTypedArray()
    if (ownParams.size == ctor.parameters.size) return ctor
    return ConstructorNode(ctor.modifiers, ownParams, ctor.exceptions, ctor.code).apply {
        declaringClass = ctor.declaringClass
        genericsTypes = ctor.genericsTypes
        ctor.annotations.orEmpty().forEach(::addAnnotation)
        setSourcePosition(ctor)
    }
}

private fun isExplicitSingleMapConstructor(ctor: MethodNode): Boolean {
    val params = ctor.parameters
    if (params.size != 1) return false
    val param = params.single()
    if (ctor.lineNumber <= 0 && param.name in GENERATED_MAP_CTOR_PARAMS) return false
    val type = param.type.redirect()
    return type.name == "java.util.Map" ||
        type.name == "java.util.LinkedHashMap" ||
        type.implementsInterfaceSafe(MAP_TYPE)
}

private val GENERATED_MAP_CTOR_PARAMS = setOf("args", "__namedArgs")

private fun extractMapArgument(call: ConstructorCallExpression): MapExpression? = when (val args = call.arguments) {
    is MapExpression -> args
    is TupleExpression -> extractConstructorCallArguments(call).singleOrNull() as? MapExpression
    else -> null
}

private object MapConstructorPropertyResolver {
    fun resolve(owner: ClassNode, name: String, valueExpression: Expression?): ClassNode? {
        val chain = (sequenceOf(owner) + owner.superClassChain().map { it.redirect() }).toList()
        if (name.isNotEmpty()) {
            val setterName = "set${name.replaceFirstChar { it.uppercaseChar() }}"
            resolveSetterParamType(chain, setterName, valueExpression)?.let { return it }
        }
        return chain.firstNotNullOfOrNull { cls ->
            cls.getProperty(name)
                ?.takeUnless { it.isStatic || Modifier.isFinal(it.modifiers) || it.field?.isFinal == true }
                ?.type
                ?: cls.getDeclaredField(name)?.takeUnless { it.isStatic || it.isFinal }?.type
        }
    }

    private fun resolveSetterParamType(
        chain: List<ClassNode>,
        setterName: String,
        valueExpression: Expression?,
    ): ClassNode? {
        val paramTypes = chain.flatMap { cls ->
            cls.getDeclaredMethods(setterName).orEmpty().filter { method ->
                !method.isStatic && !method.isSynthetic && method.isPublic && method.parameters.size == 1
            }.map { it.parameters.single().type }
        }.distinctBy { it.redirect().name }
        if (paramTypes.size <= 1) return paramTypes.singleOrNull()

        val valueType = resolvedSetterValueType(valueExpression) ?: return null
        val assignable = paramTypes.filter { isAssignableToSetter(valueType, it) }
        return selectExactSetter(paramTypes, valueType)
            ?: assignable.filter { candidate ->
                assignable.none { other -> other !== candidate && isMoreSpecificSetter(other, candidate) }
            }.singleOrNull()
    }

    private fun resolvedSetterValueType(valueExpression: Expression?): ClassNode? {
        if (valueExpression == null || (valueExpression is ConstantExpression && valueExpression.isNullExpression)) {
            return null
        }
        val rawType = effectiveCallArgumentType(valueExpression)
        val explicitVarType = (valueExpression as? VariableExpression)
            ?.accessedVariable
            ?.takeUnless { it.isDynamicTyped }
            ?.originType
        val type = if (ClassHelper.isDynamicTyped(rawType)) explicitVarType ?: rawType else rawType
        val isExplicitObject = valueExpression is ConstructorCallExpression || explicitVarType != null
        return type.takeUnless { ClassHelper.isDynamicTyped(it) && !isExplicitObject }
    }

    private fun selectExactSetter(paramTypes: List<ClassNode>, valueType: ClassNode): ClassNode? {
        val direct = paramTypes.filter { it.redirect().name == valueType.redirect().name }
        if (direct.size == 1) return direct.single()
        val boxedValueName = ClassHelper.getWrapper(valueType).redirect().name
        val boxed = paramTypes.filter { ClassHelper.getWrapper(it).redirect().name == boxedValueName }
        return boxed.singleOrNull()
    }

    private fun isMoreSpecificSetter(candidate: ClassNode, other: ClassNode): Boolean =
        isAssignableToSetter(candidate, other) && !isAssignableToSetter(other, candidate)

    private fun isAssignableToSetter(valueType: ClassNode, paramType: ClassNode): Boolean {
        val actual = ClassHelper.getWrapper(valueType).redirect()
        val boxedTarget = ClassHelper.getWrapper(paramType.redirect()).redirect()
        return when {
            boxedTarget.name == "java.lang.Object" -> true
            actual.name == boxedTarget.name -> true
            boxedTarget.isInterface -> actual.implementsInterfaceSafe(boxedTarget)
            else -> actual.isDerivedFromSafe(boxedTarget)
        }
    }
}

private object ConstructorHeaderFormatter {
    fun format(classNode: ClassNode, superClass: ClassNode?, interfaces: List<ClassNode>): String = buildString {
        val mods = modifiersOf(classNode)
        if (mods.isNotEmpty()) {
            append(mods)
            append(' ')
        }
        append(kindPrefixOf(classNode))
        append(classNode.displayName())
        val generics = classNode.genericsTypes.orEmpty()
        if (generics.isNotEmpty()) {
            append(generics.joinToString(", ", "<", ">") { it.displayText() })
        }
        if (superClass != null) {
            append(" extends ")
            append(superClass.displayNameWithArguments())
        }
        if (interfaces.isNotEmpty()) {
            append(" implements ")
            append(interfaces.joinToString(", ") { it.displayNameWithArguments() })
        }
    }

    fun shouldShowSuperClass(classNode: ClassNode, superClass: ClassNode): Boolean =
        superClass.name != "java.lang.Object" &&
            superClass.name != "groovy.lang.Script" &&
            !(classNode.isEnum && superClass.name == "java.lang.Enum")

    fun visibleInterfaces(classNode: ClassNode): List<ClassNode> = classNode.interfaces.orEmpty().filterNot { iface ->
        iface.name == "groovy.lang.GroovyObject" ||
            (classNode.isAnnotationDefinition && iface.name == "java.lang.annotation.Annotation")
    }

    private fun modifiersOf(classNode: ClassNode): String = when {
        classNode.isAnnotationDefinition || classNode.isInterface || classNode.isGroovyTrait() || classNode.isEnum -> ""
        Modifier.isAbstract(classNode.modifiers) -> "abstract"
        else -> ""
    }

    private fun kindPrefixOf(classNode: ClassNode): String = when {
        classNode.isAnnotationDefinition -> "@interface "
        classNode.isGroovyTrait() -> "trait "
        classNode.isInterface -> "interface "
        classNode.isEnum -> "enum "
        else -> "class "
    }
}
