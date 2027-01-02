// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.api.internal.ast.allInterfacesChecked
import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isScriptSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.methodsSafe
import com.github.albertocavalcante.gvy.semantics.SemanticType
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.transform.stc.ExtensionMethodNode
import java.util.Collections
import java.util.IdentityHashMap

private const val STRATEGY_OWNER_FIRST = 0
private const val STRATEGY_DELEGATE_FIRST = 1
private const val STRATEGY_OWNER_ONLY = 2
private const val STRATEGY_DELEGATE_ONLY = 3
private const val STRATEGY_TO_SELF = 4

private const val DELEGATES_TO_FQN = "groovy.lang.DelegatesTo"
private const val DELEGATES_TO_TARGET_FQN = "groovy.lang.DelegatesTo\$Target"
private const val CLOSURE_PARAMS_FQN = "groovy.transform.stc.ClosureParams"

private val CLOSURE_SPECIAL_NAMES = setOf("it", "delegate", "owner", "thisObject")
private val RECEIVER_DELEGATING_METHODS = setOf("with", "tap", "identity")
private val COLLECTION_ELEMENT_METHODS = setOf(
    "each", "collect", "collectMany", "findAll", "find", "findResult", "findResults",
    "any", "every", "grep", "sort", "groupBy", "count", "countBy", "split",
    "takeWhile", "dropWhile", "min", "max", "sum", "unique", "removeAll", "retainAll",
    "forEach", "filter", "map", "flatMap", "peek", "ifPresent", "ifPresentOrElse",
)
private val INDEXED_COLLECTION_METHODS = setOf("eachWithIndex", "findIndexOf", "findLastIndexOf", "findIndexValues")
private val INT_ITERATION_METHODS = setOf("times", "upto", "downto", "step")

/** Groovy closure delegation strategy matching `groovy.lang.Closure` constants. */
enum class ClosureDelegationStrategy(val constantName: String) {
    OWNER_FIRST("OWNER_FIRST"),
    DELEGATE_FIRST("DELEGATE_FIRST"),
    OWNER_ONLY("OWNER_ONLY"),
    DELEGATE_ONLY("DELEGATE_ONLY"),
    TO_SELF("TO_SELF"),
}

/** Special closure-scoped variable names resolved by [analyzeClosureSpecialVariable]. */
enum class ClosureSpecialVariableKind(val label: String) {
    IT("it"),
    DELEGATE("delegate"),
    OWNER("owner"),
    THIS_OBJECT("thisObject"),
}

/** Context callbacks required to resolve closure delegates and parameter types across source and binary targets. */
data class ClosureHoverContext(
    val moduleNode: ModuleNode,
    val semantics: GroovySemantics,
    val loadClassFileNode: ((String) -> ClassNode?)? = null,
    val resolveCallTarget: ((MethodCallExpression) -> MethodNode?)? = null,
)

/** Resolved delegation and parameter type metadata for a [ClosureExpression]. */
data class ClosureHoverInfo(
    val closure: ClosureExpression,
    val delegateType: String?,
    val delegationStrategy: ClosureDelegationStrategy?,
    val ownerType: String?,
    val thisObjectType: String?,
    val inferredItType: String?,
    val inferredParamTypes: List<String> = emptyList(),
    val delegatesToSource: String? = null,
)

/** Resolved hover details for `it`, `delegate`, `owner`, or `thisObject` inside a closure. */
data class ClosureSpecialVariableInfo(
    val kind: ClosureSpecialVariableKind,
    val resolvedType: String?,
    val closureInfo: ClosureHoverInfo,
)

/**
 * If [node] is a call expression and the cursor is directly on the opening `{` of one of its
 * [ClosureExpression] arguments (where AST size ties can favor the enclosing call), returns that
 * [ClosureExpression]; otherwise returns [node].
 */
fun unwrapClosureAtOpenBrace(node: ASTNode, cursorLine1Based: Int, cursorCol1Based: Int): ASTNode {
    val args = when (node) {
        is MethodCallExpression -> extractCallArguments(node)
        is StaticMethodCallExpression -> (node.arguments as? TupleExpression)?.expressions.orEmpty()
        is ConstructorCallExpression -> (node.arguments as? TupleExpression)?.expressions.orEmpty()
        else -> return node
    }
    return args.filterIsInstance<ClosureExpression>().firstOrNull { closure ->
        closure.lineNumber == cursorLine1Based && closure.columnNumber == cursorCol1Based
    } ?: node
}

/**
 * Returns true when [node] is a [ClosureExpression] (or a call wrapping a trailing closure) and the cursor is
 * on a later line than `{` or directly on the closing `}` token, so hover does not jump backwards.
 */
fun isClosureClosingOrBodyPosition(node: ASTNode, cursorLine1Based: Int, cursorCol1Based: Int): Boolean {
    if (node is ClosureExpression) {
        return isAtClosureClosingOrLaterLine(node, cursorLine1Based, cursorCol1Based)
    }
    val callClosure = (node as? MethodCallExpression)
        ?.let(::extractCallArguments)
        ?.filterIsInstance<ClosureExpression>()
        ?.lastOrNull()
        ?: return false
    val closingCol = callClosure.lastColumnNumber - 1
    return callClosure.lastLineNumber > callClosure.lineNumber &&
        callClosure.lastLineNumber == cursorLine1Based &&
        cursorCol1Based == closingCol
}

private fun isAtClosureClosingOrLaterLine(
    closure: ClosureExpression,
    cursorLine1Based: Int,
    cursorCol1Based: Int,
): Boolean {
    if (closure.lineNumber <= 0) return false
    if (cursorLine1Based > closure.lineNumber) return true
    val closingCol = closure.lastColumnNumber - 1
    return closure.lastLineNumber == cursorLine1Based &&
        closingCol > closure.columnNumber &&
        cursorCol1Based == closingCol
}

/**
 * Returns true when [variable] refers to an unshadowed closure special variable (`it`, `delegate`,
 * `owner`, or `thisObject`) inside an enclosing [ClosureExpression].
 */
fun isClosureSpecialVariable(variable: VariableExpression, moduleNode: ModuleNode?): Boolean {
    if (moduleNode == null || variable.name !in CLOSURE_SPECIAL_NAMES) return false
    val site = ClosureSiteLocator(moduleNode).findForVariable(variable) ?: return false
    return isUnshadowedClosureSpecial(variable, site.closure)
}

/** Analyzes delegate, strategy, owner, `thisObject`, and inferred parameter types for [closure]. */
fun analyzeClosure(closure: ClosureExpression, context: ClosureHoverContext): ClosureHoverInfo {
    val site = ClosureSiteLocator(context.moduleNode).findForClosure(closure)
    return ClosureTypeSupport(context).analyze(closure, site)
}

/** Analyzes `it`, `delegate`, `owner`, or `thisObject` at [variable], or null if not a closure special variable. */
fun analyzeClosureSpecialVariable(
    variable: VariableExpression,
    context: ClosureHoverContext,
): ClosureSpecialVariableInfo? {
    if (variable.name !in CLOSURE_SPECIAL_NAMES) return null
    val site = ClosureSiteLocator(context.moduleNode).findForVariable(variable) ?: return null
    if (!isUnshadowedClosureSpecial(variable, site.closure)) return null
    val info = ClosureTypeSupport(context).analyze(site.closure, site)
    val kind = when (variable.name) {
        "it" -> ClosureSpecialVariableKind.IT
        "delegate" -> ClosureSpecialVariableKind.DELEGATE
        "owner" -> ClosureSpecialVariableKind.OWNER
        else -> ClosureSpecialVariableKind.THIS_OBJECT
    }
    val resolvedType = when (kind) {
        ClosureSpecialVariableKind.IT -> info.inferredItType
        ClosureSpecialVariableKind.DELEGATE -> info.delegateType
        ClosureSpecialVariableKind.OWNER -> info.ownerType
        ClosureSpecialVariableKind.THIS_OBJECT -> info.thisObjectType
    }
    return ClosureSpecialVariableInfo(kind = kind, resolvedType = resolvedType, closureInfo = info)
}

/** Infers the type of an untyped explicit closure [parameter] (e.g. `shapes.each { shape -> ... }`), or null. */
fun inferClosureParameterType(parameter: Parameter, context: ClosureHoverContext): String? {
    if (!parameter.isDynamicTyped) return null
    val found = ClosureSiteLocator(context.moduleNode).findForParameter(parameter) ?: return null
    val info = ClosureTypeSupport(context).analyze(found.site.closure, found.site)
    return info.inferredParamTypes.getOrNull(found.paramIndex)
}

private fun isUnshadowedClosureSpecial(variable: VariableExpression, closure: ClosureExpression): Boolean {
    val accessed = variable.accessedVariable
    if (variable.name == "it") {
        // Explicit `it` parameters (`{ String it -> }`) keep their own Parameter hover; only implicit `it` matches.
        val hasImplicitIt = closure.parameters != null && closure.parameters.isEmpty()
        val shadowedByLocal = accessed is VariableExpression ||
            (accessed is Parameter && accessed.lineNumber > 0)
        return hasImplicitIt && !shadowedByLocal
    }
    val shadowed = accessed is VariableExpression || accessed is Parameter
    return !shadowed && (accessed == null || accessed is DynamicVariable)
}

private data class EnclosingCall(
    val callNode: ASTNode,
    val methodName: String?,
    val receiverExpr: Expression?,
    val arguments: List<Expression>,
    val closureArgIndex: Int,
)

private data class ClosureSite(
    val closure: ClosureExpression,
    val enclosingClass: ClassNode?,
    val outerClosure: ClosureExpression?,
    val enclosingCall: EnclosingCall?,
    val inStaticContext: Boolean = false,
)

private data class ClosureParamMatch(val site: ClosureSite, val paramIndex: Int)

private data class DelegateResolution(
    val typeName: String,
    val strategy: ClosureDelegationStrategy,
    val source: String,
)

private class ClosureSiteLocator(private val module: ModuleNode) {
    fun findForClosure(target: ClosureExpression): ClosureSite? {
        var matched: ClosureSite? = null
        SiteWalker(
            onClosure = { site -> if (site.closure === target) matched = site },
            onVariable = { _, _ -> },
        ).visitModule(module)
        return matched
    }

    fun findForVariable(target: VariableExpression): ClosureSite? {
        var matched: ClosureSite? = null
        SiteWalker(
            onClosure = {},
            onVariable = { variable, currentSite ->
                if (variable === target && currentSite != null) matched = currentSite
            },
        ).visitModule(module)
        return matched
    }

    fun findForParameter(target: Parameter): ClosureParamMatch? {
        var matched: ClosureParamMatch? = null
        SiteWalker(
            onClosure = { site ->
                val idx = site.closure.parameters?.indexOfFirst { it === target } ?: -1
                if (idx >= 0) matched = ClosureParamMatch(site, idx)
            },
            onVariable = { _, _ -> },
        ).visitModule(module)
        return matched
    }

    private class SiteWalker(
        private val onClosure: (ClosureSite) -> Unit,
        private val onVariable: (VariableExpression, ClosureSite?) -> Unit,
    ) : CodeVisitorSupport() {
        private val classStack = ArrayDeque<ClassNode>()
        private val closureStack = ArrayDeque<ClosureSite>()
        private val callStack = ArrayDeque<EnclosingCall>()
        private val visitedMethods = Collections.newSetFromMap(IdentityHashMap<MethodNode, Boolean>())
        private var inStaticContext: Boolean = false

        fun visitModule(module: ModuleNode) {
            val scriptClass = module.classes.firstOrNull { it.isScriptSafe() }
            if (scriptClass != null) {
                classStack.addLast(scriptClass)
                module.statementBlock?.visit(this)
                visitScriptMethods(module, scriptClass)
                classStack.removeLast()
            } else {
                module.statementBlock?.visit(this)
                module.methods.orEmpty().forEach(::visitMethodOnce)
            }
            module.classes.orEmpty().filterNot { it === scriptClass }.forEach(::visitClassNode)
        }

        private fun visitScriptMethods(module: ModuleNode, scriptClass: ClassNode) {
            scriptClass.fields.orEmpty().forEach { field ->
                withStaticContext(field.isStatic) { field.initialExpression?.visit(this) }
            }
            module.methods.orEmpty().forEach(::visitMethodOnce)
            scriptClass.methods.orEmpty()
                .filterNot { it.isSynthetic || it.name == "run" || it.name == "main" }
                .forEach(::visitMethodOnce)
        }

        private fun visitMethodOnce(method: MethodNode) {
            if (!visitedMethods.add(method)) return
            withStaticContext(method.isStatic) {
                method.parameters?.forEach { it.initialExpression?.visit(this) }
                method.code?.visit(this)
            }
        }

        private fun visitClassNode(cls: ClassNode) {
            classStack.addLast(cls)
            cls.fields.orEmpty().forEach { field ->
                withStaticContext(field.isStatic) { field.initialExpression?.visit(this) }
            }
            withStaticContext(false) {
                cls.objectInitializerStatements.orEmpty().forEach { it.visit(this) }
            }
            cls.declaredConstructors.orEmpty().forEach(::visitMethodOnce)
            cls.methods.orEmpty().forEach(::visitMethodOnce)
            classStack.removeLast()
        }

        private inline fun withStaticContext(isStatic: Boolean, block: () -> Unit) {
            val previous = inStaticContext
            inStaticContext = isStatic
            try {
                block()
            } finally {
                inStaticContext = previous
            }
        }

        override fun visitMethodCallExpression(call: MethodCallExpression) {
            call.objectExpression?.visit(this)
            call.method?.visit(this)
            val args = extractCallArguments(call)
            callStack.addLast(EnclosingCall(call, call.methodAsString, call.objectExpression, args, -1))
            call.arguments?.visit(this)
            callStack.removeLast()
        }

        override fun visitStaticMethodCallExpression(call: StaticMethodCallExpression) {
            val args = (call.arguments as? TupleExpression)?.expressions.orEmpty()
            callStack.addLast(EnclosingCall(call, call.method, ClassExpression(call.ownerType), args, -1))
            call.arguments?.visit(this)
            callStack.removeLast()
        }

        override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
            val args = (call.arguments as? TupleExpression)?.expressions.orEmpty()
            callStack.addLast(EnclosingCall(call, "<init>", ClassExpression(call.type), args, -1))
            call.arguments?.visit(this)
            callStack.removeLast()
        }

        override fun visitClosureExpression(expression: ClosureExpression) {
            val activeCall = callStack.lastOrNull()?.let { call ->
                val argIdx = call.arguments.indexOfFirst { it === expression }
                if (argIdx >= 0) call.copy(closureArgIndex = argIdx) else null
            }
            val site = ClosureSite(
                closure = expression,
                enclosingClass = classStack.lastOrNull(),
                outerClosure = closureStack.lastOrNull()?.closure,
                enclosingCall = activeCall,
                inStaticContext = inStaticContext,
            )
            onClosure(site)
            closureStack.addLast(site)
            expression.parameters?.forEach { it.initialExpression?.visit(this) }
            expression.code?.visit(this)
            closureStack.removeLast()
        }

        override fun visitVariableExpression(expression: VariableExpression) {
            onVariable(expression, closureStack.lastOrNull())
            super.visitVariableExpression(expression)
        }

        override fun visitDeclarationExpression(expression: DeclarationExpression) {
            expression.rightExpression?.visit(this)
        }
    }
}

private class ClosureTypeSupport(val context: ClosureHoverContext) {
    private val delegateResolver = ClosureDelegateResolver(this)
    private val paramInferrer = ClosureParamTypeInferrer(this)

    fun analyze(closure: ClosureExpression, site: ClosureSite?): ClosureHoverInfo {
        val thisObjectType = formatEnclosingClass(site?.enclosingClass, site?.inStaticContext == true)
        val ownerType = if (site?.outerClosure != null) "Closure" else thisObjectType
        val call = site?.enclosingCall
        val receiverType = call?.receiverExpr?.let { resolveReceiverExpr(it, site.enclosingClass) }
        val targetMethod = call?.let { resolveEnclosingMethod(it, receiverType) }

        val delegateRes = call?.let { delegateResolver.resolve(it, targetMethod, receiverType) }
        val inferredParams = call?.let { paramInferrer.infer(closure, it, targetMethod, receiverType) }.orEmpty()
        val inferredIt = if (closure.parameters != null && closure.parameters.isEmpty()) {
            inferredParams.firstOrNull()
        } else {
            null
        }

        return ClosureHoverInfo(
            closure = closure,
            delegateType = delegateRes?.typeName ?: ownerType,
            delegationStrategy = delegateRes?.strategy ?: ClosureDelegationStrategy.OWNER_FIRST,
            ownerType = ownerType,
            thisObjectType = thisObjectType,
            inferredItType = inferredIt,
            inferredParamTypes = inferredParams,
            delegatesToSource = delegateRes?.source,
        )
    }

    fun resolveExpressionClassNode(expression: Expression): ClassNode? {
        if (expression is ClassExpression) return resolveClassNode(expression.type)
        val semantic = context.semantics.resolveType(expression, context.moduleNode)
        val base = resolveBaseClassNode(expression, semantic) ?: return null
        return if (base.genericsTypes.isNullOrEmpty()) attachInferredTypeArguments(base, semantic) else base
    }

    private fun resolveBaseClassNode(expression: Expression, semantic: SemanticType): ClassNode? {
        val astType = (expression as? VariableExpression)?.accessedVariable?.type
            ?.takeUnless { ClassHelper.isDynamicTyped(it) }
            ?: expression.type?.takeUnless { ClassHelper.isDynamicTyped(it) }
        return when {
            astType != null -> resolveClassNode(astType).plainNodeReference.also { copy ->
                if (astType !== astType.redirect() && !astType.genericsTypes.isNullOrEmpty()) {
                    copy.setGenericsTypes(astType.genericsTypes)
                }
            }
            semantic is SemanticType.Known -> {
                val found = lookupClassNode(semantic.fqn) ?: ClassHelper.makeWithoutCaching(semantic.fqn)
                attachInferredTypeArguments(found, semantic)
            }
            semantic is SemanticType.Array -> {
                val compFqn = (semantic.componentType as? SemanticType.Known)?.fqn
                compFqn?.let { (lookupClassNode(it) ?: ClassHelper.makeWithoutCaching(it)).makeArray() }
            }
            else -> null
        }
    }

    fun resolveClassNode(node: ClassNode): ClassNode {
        val redirected = node.redirect()
        if (redirected.isPrimaryClassNode || redirected.isResolved) return redirected
        return lookupClassNode(redirected.name) ?: redirected
    }

    fun enrichForGenerics(type: ClassNode): ClassNode {
        val redirected = type.redirect()
        if (redirected.isPrimaryClassNode || redirected.isResolved) return type
        val loaded = lookupClassNode(redirected.name) ?: return type
        return loaded.plainNodeReference.also { copy ->
            if (type !== redirected && !type.genericsTypes.isNullOrEmpty()) {
                copy.setGenericsTypes(type.genericsTypes)
            }
        }
    }

    fun extractElementType(type: ClassNode): String? {
        val fqn = type.redirect().name
        return when {
            type.isArray -> type.componentType.displayNameWithArguments()
            fqn == "java.lang.String" || fqn == "java.lang.CharSequence" -> "String"
            fqn == "groovy.lang.IntRange" -> "Integer"
            else -> {
                val resolved = enrichForGenerics(type)
                resolved.genericsTypes?.firstOrNull()?.takeUnless { it.isPlaceholder }?.displayText()
                    ?: ELEMENT_ANCESTOR_FQNS.firstNotNullOfOrNull { ancestor ->
                        resolveAncestorGenericsType(resolved, ancestor)?.takeUnless { it.isPlaceholder }?.displayText()
                    }
            }
        }
    }

    fun extractGenericArg(type: ClassNode, index: Int): String? {
        val resolved = enrichForGenerics(type)
        return resolved.genericsTypes?.getOrNull(index)?.takeUnless { it.isPlaceholder }?.displayText()
    }

    fun substituteTypeString(typeString: String, receiverType: ClassNode?): String {
        if (receiverType == null) return simplifyTypeName(typeString)
        val decl = resolveClassNode(receiverType)
        val typeParams = decl.genericsTypes.orEmpty()
        val typeArgs = receiverType.genericsTypes.orEmpty()
        val idx = typeParams.indexOfFirst { it.name == typeString }
        return if (idx >= 0 && idx < typeArgs.size) {
            typeArgs[idx].displayText()
        } else {
            simplifyTypeName(typeString)
        }
    }

    fun isGdkExtensionMethod(method: MethodNode, call: EnclosingCall): Boolean {
        if (method is ExtensionMethodNode) return false
        return method.isStatic &&
            call.receiverExpr !is ClassExpression &&
            method.parameters.size == call.arguments.size + 1
    }

    private fun resolveReceiverExpr(expr: Expression, enclosingClass: ClassNode?): ClassNode? =
        if ((expr as? VariableExpression)?.isThisExpression == true && enclosingClass != null) {
            enclosingClass
        } else {
            resolveExpressionClassNode(expr)
        }

    private fun resolveEnclosingMethod(call: EnclosingCall, receiverType: ClassNode?): MethodNode? =
        when (val node = call.callNode) {
            is MethodCallExpression -> {
                node.methodTarget
                    ?: context.resolveCallTarget?.invoke(node)
                    ?: resolveLocalOrBinaryMethod(call, receiverType)
            }
            is StaticMethodCallExpression -> {
                findMatchingMethod(node.ownerType.redirect(), node.method, call, isStatic = true)
            }
            is ConstructorCallExpression -> {
                val owner = resolveClassNode(node.type)
                val ctors = owner.declaredConstructors.orEmpty().filter { it.parameters.size == call.arguments.size }
                ctors.firstOrNull { acceptsClosureAt(it, call.closureArgIndex) } ?: ctors.firstOrNull()
            }
            else -> null
        }

    private fun resolveLocalOrBinaryMethod(call: EnclosingCall, receiverType: ClassNode?): MethodNode? {
        val methodName = call.methodName ?: return null
        val receiver = receiverType ?: call.receiverExpr?.let(::resolveExpressionClassNode) ?: return null
        val isStatic = call.receiverExpr is ClassExpression
        return findMatchingMethod(receiver, methodName, call, isStatic)
    }

    private fun findMatchingMethod(
        owner: ClassNode,
        name: String,
        call: EnclosingCall,
        isStatic: Boolean,
    ): MethodNode? {
        val resolved = resolveClassNode(owner)
        val candidates = resolved.methodsSafe(name).filter { !it.isSynthetic && (!isStatic || it.isStatic) }
        val exactArity = candidates.filter { it.parameters.size == call.arguments.size }
        val pool = exactArity.ifEmpty { candidates.filter { call.arguments.size in methodArityRange(it) } }
        return pool.firstOrNull { acceptsClosureAt(it, call.closureArgIndex) } ?: pool.firstOrNull()
    }

    private fun acceptsClosureAt(method: MethodNode, argIndex: Int): Boolean {
        val paramType = method.parameters.getOrNull(argIndex)?.type ?: return false
        val name = paramType.redirect().name
        return name == "groovy.lang.Closure" ||
            name == "java.lang.Object" ||
            resolveClassNode(paramType).isInterface
    }

    private fun lookupClassNode(fqn: String): ClassNode? = context.moduleNode.classes.firstOrNull { it.name == fqn }
        ?: context.loadClassFileNode?.invoke(fqn)

    private fun formatEnclosingClass(cls: ClassNode?, isStatic: Boolean): String? = when {
        cls == null -> null
        cls.isScriptSafe() -> if (isStatic) "Class<Script>" else "Script"
        isStatic -> "Class<${cls.displayName()}>"
        else -> cls.displayName()
    }

    companion object {
        private val ELEMENT_ANCESTOR_FQNS = listOf(
            "java.lang.Iterable",
            "java.util.Iterator",
            "java.util.stream.Stream",
            "java.util.Optional",
            "groovy.lang.Range",
        )
    }
}

private class ClosureDelegateResolver(private val support: ClosureTypeSupport) {
    fun resolve(call: EnclosingCall, targetMethod: MethodNode?, receiverType: ClassNode?): DelegateResolution? {
        val fromAnnotation = targetMethod?.let { resolveDelegatesToAnnotation(it, call, receiverType) }
        if (fromAnnotation != null) return fromAnnotation
        val allowBuiltInFallback = targetMethod == null || support.isGdkExtensionMethod(targetMethod, call)
        if (allowBuiltInFallback && call.methodName in RECEIVER_DELEGATING_METHODS && receiverType != null) {
            return DelegateResolution(
                typeName = receiverType.displayNameWithArguments(),
                strategy = ClosureDelegationStrategy.DELEGATE_FIRST,
                source = call.methodName ?: "with",
            )
        }
        return null
    }

    private fun resolveDelegatesToAnnotation(
        method: MethodNode,
        call: EnclosingCall,
        receiverType: ClassNode?,
    ): DelegateResolution? {
        val isStaticGdk = support.isGdkExtensionMethod(method, call)
        val paramIndex = if (isStaticGdk) call.closureArgIndex + 1 else call.closureArgIndex
        val ann = method.parameters?.getOrNull(paramIndex)
            ?.annotations.orEmpty()
            .firstOrNull(::isDelegatesToAnnotation)
            ?: return null

        val strategy = parseStrategy(ann.getMember("strategy")) ?: ClosureDelegationStrategy.OWNER_FIRST
        val genericIndex = (ann.getMember("genericTypeIndex") as? ConstantExpression)?.value as? Int
        val resolvedType = resolveDelegatesToType(ann, method, call, receiverType, genericIndex)
        return resolvedType?.let { DelegateResolution(typeName = it, strategy = strategy, source = "@DelegatesTo") }
    }

    private fun resolveDelegatesToType(
        ann: AnnotationNode,
        method: MethodNode,
        call: EnclosingCall,
        receiverType: ClassNode?,
        genericIndex: Int?,
    ): String? {
        val explicitClass = extractExplicitDelegatesToClass(ann)
        val typeString = (ann.getMember("type") as? ConstantExpression)?.value as? String
        return when {
            explicitClass != null -> applyGenericIndex(explicitClass, genericIndex)
            !typeString.isNullOrBlank() -> support.substituteTypeString(typeString.trim(), receiverType)
            else -> {
                val targetName = (ann.getMember("target") as? ConstantExpression)?.value as? String ?: ""
                findTargetArgument(method, call, targetName)
                    ?.let(support::resolveExpressionClassNode)
                    ?.let { applyGenericIndex(it, genericIndex) }
            }
        }
    }

    private fun findTargetArgument(method: MethodNode, call: EnclosingCall, targetName: String): Expression? {
        val isStaticGdk = support.isGdkExtensionMethod(method, call)
        val params = method.parameters.orEmpty()
        val matchedIndex = params.indexOfFirst { param ->
            param.annotations.orEmpty().any { ann ->
                isDelegatesToTargetAnnotation(ann) && targetAnnotationName(ann) == targetName
            }
        }
        if (matchedIndex < 0) return null
        return when {
            isStaticGdk && matchedIndex == 0 -> call.receiverExpr
            isStaticGdk -> call.arguments.getOrNull(matchedIndex - 1)
            else -> call.arguments.getOrNull(matchedIndex)
        }
    }

    private fun applyGenericIndex(type: ClassNode, genericIndex: Int?): String {
        if (genericIndex != null && genericIndex >= 0) {
            support.extractGenericArg(type, genericIndex)?.let { return it }
            if (genericIndex == 0) support.extractElementType(type)?.let { return it }
        }
        return type.displayNameWithArguments()
    }
}

private class ClosureParamTypeInferrer(private val support: ClosureTypeSupport) {
    private val genericBinder = ClosureGenericBinder(support)

    fun infer(
        closure: ClosureExpression,
        call: EnclosingCall,
        targetMethod: MethodNode?,
        receiverType: ClassNode?,
    ): List<String> {
        val expectedParamCount = closure.parameters?.size?.takeIf { it > 0 } ?: 1
        val fromAnnotation = targetMethod?.let {
            inferFromClosureParamsAnnotation(it, call, receiverType, expectedParamCount)
        }
        if (!fromAnnotation.isNullOrEmpty()) return fromAnnotation

        val fromSam = targetMethod?.let { inferFromSamParameter(it, call, receiverType) }
        if (!fromSam.isNullOrEmpty()) return fromSam

        val allowBuiltInFallback = targetMethod == null || support.isGdkExtensionMethod(targetMethod, call)
        return if (allowBuiltInFallback) {
            inferFromKnownGdkMethod(call, receiverType, expectedParamCount)
        } else {
            emptyList()
        }
    }

    private fun inferFromClosureParamsAnnotation(
        method: MethodNode,
        call: EnclosingCall,
        receiverType: ClassNode?,
        expectedParamCount: Int,
    ): List<String>? {
        val isStaticGdk = support.isGdkExtensionMethod(method, call)
        val paramIndex = if (isStaticGdk) call.closureArgIndex + 1 else call.closureArgIndex
        val ann = method.parameters?.getOrNull(paramIndex)
            ?.annotations.orEmpty()
            .firstOrNull(::isClosureParamsAnnotation)
            ?: return null
        val hintClass = (ann.getMember("value") as? ClassExpression)?.type?.name ?: return null
        val hintInput = ClosureParamsHintInput(
            hintShortName = hintClass.substringAfterLast('.'),
            options = extractStringOptions(ann.getMember("options")),
            method = method,
            call = call,
            receiverType = receiverType,
            isStaticGdk = isStaticGdk,
            expectedParamCount = expectedParamCount,
        )
        return dispatchClosureParamsHint(hintInput)
    }

    private fun dispatchClosureParamsHint(input: ClosureParamsHintInput): List<String>? {
        val firstType = resolveHintArgType(input, index = 0) ?: input.receiverType
        return when (input.hintShortName) {
            "SimpleType" -> resolveSimpleTypeOptions(input.options)
            "MapEntryOrKeyValue" -> resolveMapEntryOrKeyValue(input)
            "FromString" -> genericBinder.resolveFromStringOptions(
                method = input.method,
                call = input.call,
                receiverType = input.receiverType,
                options = input.options,
                expectedParamCount = input.expectedParamCount,
            )
            else -> resolveParamPositionHint(input.hintShortName, firstType, resolveHintArgType(input, index = 1))
        }
    }

    private fun resolveMapEntryOrKeyValue(input: ClosureParamsHintInput): List<String>? {
        var argNum = 0
        var withIndex = false
        val tokens = input.options.asSequence().flatMap { it.split(',').asSequence() }.map(String::trim)
        for (token in tokens) {
            when {
                token.startsWith("argNum=") -> token.substringAfter('=').trim().toIntOrNull()?.let { argNum = it }
                token.startsWith("index=") ->
                    withIndex = token.substringAfter('=').trim().equals("true", ignoreCase = true)
                token == "true" -> withIndex = true
            }
        }
        val mapType = resolveHintArgType(input, index = argNum) ?: input.receiverType ?: return null
        return extractMapClosureParams(mapType, input.expectedParamCount, withIndex)
    }

    private fun resolveHintArgType(input: ClosureParamsHintInput, index: Int): ClassNode? {
        val expr = when {
            input.isStaticGdk && index == 0 -> input.call.receiverExpr
            input.isStaticGdk -> input.call.arguments.getOrNull(index - 1)
            else -> input.call.arguments.getOrNull(index)
        }
        return expr?.let(support::resolveExpressionClassNode)
    }

    private fun resolveParamPositionHint(
        hintName: String,
        firstType: ClassNode?,
        secondType: ClassNode?,
    ): List<String>? = when (hintName) {
        "FirstParam" -> firstType?.displayNameWithArguments()?.let(::listOf)
        "FirstParam\$FirstGenericType" -> firstType?.let(support::extractElementType)?.let(::listOf)
        "FirstParam\$SecondGenericType" -> firstType?.let { support.extractGenericArg(it, 1) }?.let(::listOf)
        "FirstParam\$Component" -> firstType?.takeIf { it.isArray }?.componentType?.displayNameWithArguments()
            ?.let(::listOf)
        "SecondParam" -> secondType?.displayNameWithArguments()?.let(::listOf)
        "SecondParam\$FirstGenericType" -> secondType?.let(support::extractElementType)?.let(::listOf)
        else -> null
    }

    private fun resolveSimpleTypeOptions(options: List<String>): List<String>? = options
        .flatMap { opt -> splitTopLevelComma(opt).map(::simplifyTypeName) }
        .filter { it.isNotEmpty() }
        .takeIf { it.isNotEmpty() }

    private fun inferFromSamParameter(
        method: MethodNode,
        call: EnclosingCall,
        receiverType: ClassNode?,
    ): List<String>? {
        val isStaticGdk = support.isGdkExtensionMethod(method, call)
        val paramIndex = if (isStaticGdk) call.closureArgIndex + 1 else call.closureArgIndex
        val paramType = method.parameters?.getOrNull(paramIndex)?.type
            ?.takeUnless { it.name == "groovy.lang.Closure" }
        val resolvedIface = paramType?.let(support::resolveClassNode)?.takeIf { it.isInterface }
        val sam = resolvedIface?.let(::findSingleAbstractMethod) ?: return null
        val samScope = genericBinder.buildSamScope(
            SamBindingInput(resolvedIface, sam, paramType, method, call, receiverType),
        )
        val declaredVars = genericBinder.collectDeclaredTypeVars(method, resolvedIface, sam.declaringClass)
        val resolvedParams = sam.parameters.mapNotNull { samParam ->
            genericBinder.resolveSamParamType(samParam.type, samScope, declaredVars)
        }
        return resolvedParams.takeIf { it.size == sam.parameters.size && it.isNotEmpty() }
    }

    private fun findSingleAbstractMethod(resolvedIface: ClassNode): MethodNode? {
        val allIfaces = buildList {
            add(resolvedIface)
            resolvedIface.allInterfacesChecked().interfaces.forEach { add(support.resolveClassNode(it)) }
        }.distinctBy { it.name }
        val abstractBySignature = LinkedHashMap<String, MethodNode>()
        for (iface in allIfaces) {
            iface.methods.orEmpty()
                .filter { it.isAbstract && !it.isSynthetic && !it.isStatic && it.name !in OBJECT_METHODS }
                .forEach { m -> abstractBySignature.putIfAbsent("${m.name}#${m.parameters.size}", m) }
        }
        return abstractBySignature.values.singleOrNull()
    }

    private fun inferFromKnownGdkMethod(
        call: EnclosingCall,
        receiverType: ClassNode?,
        expectedParamCount: Int,
    ): List<String> {
        val methodName = call.methodName ?: return emptyList()
        if (methodName in INT_ITERATION_METHODS) return listOf("int")
        if (receiverType == null) return emptyList()

        return when {
            methodName in RECEIVER_DELEGATING_METHODS -> listOf(receiverType.displayNameWithArguments())
            methodName == "inject" -> inferInjectParams(call, receiverType)
            else -> inferCollectionOrMapGdkParams(methodName, receiverType, expectedParamCount)
        }
    }

    private fun inferCollectionOrMapGdkParams(
        methodName: String,
        receiverType: ClassNode,
        expectedParamCount: Int,
    ): List<String> = when {
        isMapType(receiverType) && methodName in INDEXED_COLLECTION_METHODS ->
            extractMapClosureParams(receiverType, expectedParamCount, withIndex = true)
        isMapType(receiverType) && (methodName in COLLECTION_ELEMENT_METHODS || methodName == "collectEntries") ->
            extractMapClosureParams(receiverType, expectedParamCount)
        methodName in INDEXED_COLLECTION_METHODS ->
            support.extractElementType(receiverType)?.let { listOf(it, "int") }.orEmpty()
        methodName in COLLECTION_ELEMENT_METHODS ->
            support.extractElementType(receiverType)?.let(::listOf).orEmpty()
        else -> emptyList()
    }

    private fun inferInjectParams(call: EnclosingCall, receiverType: ClassNode): List<String> {
        val elem = support.extractElementType(receiverType) ?: return emptyList()
        val accType = if (call.arguments.size >= 2) {
            support.resolveExpressionClassNode(call.arguments[0])?.displayNameWithArguments() ?: "Object"
        } else {
            elem
        }
        return listOf(accType, elem)
    }

    private fun extractMapClosureParams(
        type: ClassNode,
        expectedParamCount: Int,
        withIndex: Boolean = false,
    ): List<String> {
        val resolved = support.enrichForGenerics(type)
        val mapBindings = resolveAncestorGenericsMap(resolved, "java.util.Map")
        val keyGt = mapBindings["K"] ?: resolved.genericsTypes?.getOrNull(0)
        val valueGt = mapBindings["V"] ?: resolved.genericsTypes?.getOrNull(1)
        val keyType = keyGt?.takeUnless { it.isPlaceholder }?.displayText() ?: "Object"
        val valueType = valueGt?.takeUnless { it.isPlaceholder }?.displayText() ?: "Object"
        return when {
            withIndex && expectedParamCount >= MAP_KEY_VALUE_INDEX_ARITY -> listOf(keyType, valueType, "int")
            withIndex -> listOf("Map.Entry<$keyType, $valueType>", "int")
            expectedParamCount >= 2 -> listOf(keyType, valueType)
            else -> listOf("Map.Entry<$keyType, $valueType>")
        }
    }

    private fun isMapType(type: ClassNode): Boolean {
        val fqn = type.redirect().name
        if (fqn == "java.util.Map" || fqn == "java.util.LinkedHashMap" || fqn == "java.util.HashMap") return true
        return support.enrichForGenerics(type).implementsInterfaceSafe(MAP_TYPE)
    }

    companion object {
        private const val MAP_KEY_VALUE_INDEX_ARITY = 3
        private val MAP_TYPE: ClassNode = ClassHelper.makeWithoutCaching("java.util.Map")
        private val OBJECT_METHODS = setOf("equals", "hashCode", "toString")
    }
}

private data class ClosureParamsHintInput(
    val hintShortName: String,
    val options: List<String>,
    val method: MethodNode,
    val call: EnclosingCall,
    val receiverType: ClassNode?,
    val isStaticGdk: Boolean,
    val expectedParamCount: Int,
)

private data class SamBindingInput(
    val resolvedIface: ClassNode,
    val sam: MethodNode,
    val paramType: ClassNode,
    val method: MethodNode,
    val call: EnclosingCall,
    val receiverType: ClassNode?,
)

private class ClosureGenericBinder(private val support: ClosureTypeSupport) {
    fun buildSamScope(input: SamBindingInput): Map<String, String> {
        val methodBindings = buildMethodTypeBindings(input.method, input.call, input.receiverType)
        val ifaceParams = input.resolvedIface.genericsTypes.orEmpty()
        val ifaceArgs = input.paramType.genericsTypes.orEmpty()
        val ifaceBindings = LinkedHashMap<String, String>()
        for (i in ifaceParams.indices) {
            val rawArg = ifaceArgs.getOrNull(i) ?: continue
            resolveGenericsTypeToName(rawArg, methodBindings)?.let { ifaceBindings[ifaceParams[i].name] = it }
        }
        val samOwner = input.sam.declaringClass?.redirect()
        if (samOwner == null || samOwner.name == input.resolvedIface.name) {
            return ifaceBindings
        }
        val ancestorMap = resolveAncestorGenericsMap(support.enrichForGenerics(input.paramType), samOwner.name)
        val resolvedOwnerScope = LinkedHashMap<String, String>(ifaceBindings)
        for ((varName, gt) in ancestorMap) {
            val resolved = resolveGenericsTypeToName(gt, methodBindings)
                ?: resolveGenericsTypeToName(gt, ifaceBindings)
            if (resolved != null) resolvedOwnerScope[varName] = resolved
        }
        return resolvedOwnerScope
    }

    fun collectDeclaredTypeVars(method: MethodNode, resolvedIface: ClassNode?, samOwner: ClassNode?): Set<String> =
        buildSet {
            method.genericsTypes.orEmpty().forEach { add(it.name) }
            method.declaringClass?.redirect()?.genericsTypes.orEmpty().forEach { add(it.name) }
            resolvedIface?.genericsTypes.orEmpty().forEach { add(it.name) }
            samOwner?.redirect()?.genericsTypes.orEmpty().forEach { add(it.name) }
        }

    fun resolveSamParamType(type: ClassNode, samScope: Map<String, String>, declaredVars: Set<String>): String? {
        val resolved = substituteClassNode(type, samScope)
        return resolved.takeUnless { containsUnresolvedVar(it, declaredVars) }
    }

    fun resolveFromStringOptions(
        method: MethodNode,
        call: EnclosingCall,
        receiverType: ClassNode?,
        options: List<String>,
        expectedParamCount: Int,
    ): List<String>? {
        val parsed = options.map(::splitTopLevelComma).filter { it.isNotEmpty() }
        val chosen = parsed.firstOrNull { it.size == expectedParamCount } ?: parsed.singleOrNull() ?: return null
        val bindings = buildMethodTypeBindings(method, call, receiverType)
        val declaredVars = collectDeclaredTypeVars(method, null, null)
        val substituted = chosen.map { raw -> substituteTypeExpression(raw.trim(), bindings) }
        return substituted.takeUnless { list -> list.any { containsUnresolvedVar(it, declaredVars) } }
    }

    private fun buildMethodTypeBindings(
        method: MethodNode,
        call: EnclosingCall,
        receiverType: ClassNode?,
    ): Map<String, String> {
        val bindings = LinkedHashMap<String, String>()
        if (receiverType != null) {
            bindOwnerTypeVars(method, receiverType, bindings)
        }
        val isStaticGdk = support.isGdkExtensionMethod(method, call)
        val params = method.parameters.orEmpty()
        for (i in params.indices) {
            val argExpr = when {
                isStaticGdk && i == 0 -> call.receiverExpr
                isStaticGdk -> call.arguments.getOrNull(i - 1)
                else -> call.arguments.getOrNull(i)
            }
            if (argExpr != null && argExpr !is ClosureExpression) {
                support.resolveExpressionClassNode(argExpr)?.let { actual ->
                    bindFromFormalActual(params[i].type, actual, bindings)
                }
            }
        }
        return bindings
    }

    private fun bindOwnerTypeVars(method: MethodNode, receiverType: ClassNode, into: MutableMap<String, String>) {
        val enriched = support.enrichForGenerics(receiverType)
        val ownerFqn = method.declaringClass?.redirect()?.name
        if (ownerFqn != null) {
            for ((name, gt) in resolveAncestorGenericsMap(enriched, ownerFqn)) {
                extractConcreteGenericsText(gt)?.let { into.putIfAbsent(name, it) }
            }
        }
        val declParams = support.resolveClassNode(enriched).genericsTypes.orEmpty()
        val declArgs = enriched.genericsTypes.orEmpty()
        for (i in declParams.indices) {
            val arg = declArgs.getOrNull(i) ?: continue
            extractConcreteGenericsText(arg)?.let { into.putIfAbsent(declParams[i].name, it) }
        }
    }

    private fun bindFromFormalActual(formal: ClassNode, actual: ClassNode, into: MutableMap<String, String>) {
        if (formal.isGenericsPlaceHolder) {
            into.putIfAbsent(formal.unresolvedName, actual.displayNameWithArguments())
            return
        }
        if (formal.isArray && actual.isArray) {
            bindFromFormalActual(formal.componentType, actual.componentType, into)
            return
        }
        val formalArgs = formal.genericsTypes ?: return
        val enrichedActual = support.enrichForGenerics(actual)
        val formalDecl = support.resolveClassNode(formal)
        val ancestorBindings = resolveAncestorGenericsMap(enrichedActual, formalDecl.name)
        val formalDeclParams = formalDecl.genericsTypes.orEmpty()
        val directArgs = enrichedActual.genericsTypes.orEmpty()
        for (i in formalArgs.indices) {
            val formalVarName = extractPlaceholderName(formalArgs[i])
            val resolvedGt = formalDeclParams.getOrNull(i)?.let { ancestorBindings[it.name] }
                ?: directArgs.getOrNull(i)
            if (formalVarName != null && resolvedGt != null) {
                extractConcreteGenericsText(resolvedGt)?.let { into.putIfAbsent(formalVarName, it) }
            }
        }
    }

    private fun resolveGenericsTypeToName(gt: GenericsType, scope: Map<String, String>): String? = when {
        gt.isWildcard -> {
            val bound = gt.lowerBound
                ?: gt.upperBounds?.singleOrNull { it.isGenericsPlaceHolder || it.name != "java.lang.Object" }
            bound?.let { substituteClassNode(it, scope) }
        }
        gt.isPlaceholder -> scope[gt.name]
        else -> gt.type?.let { substituteClassNode(it, scope) }
    }

    private fun substituteClassNode(type: ClassNode, scope: Map<String, String>): String {
        if (type.isArray) return substituteClassNode(type.componentType, scope) + "[]"
        if (type.isGenericsPlaceHolder) return scope[type.unresolvedName] ?: type.unresolvedName
        val args = type.genericsTypes?.takeIf { it.isNotEmpty() } ?: return type.displayName()
        val formattedArgs = args.joinToString(", ") { arg ->
            resolveGenericsTypeToName(arg, scope) ?: arg.displayText()
        }
        return "${type.displayName()}<$formattedArgs>"
    }

    private fun substituteTypeExpression(raw: String, bindings: Map<String, String>): String {
        if (raw in bindings) return checkNotNull(bindings[raw])
        if ('<' !in raw) return simplifyTypeName(raw)
        val outer = raw.substringBefore('<').trim()
        val inner = raw.substringAfter('<').substringBeforeLast('>')
        val outerSimple = simplifyTypeName(outer)
        val mappedArgs = splitTopLevelComma(inner).joinToString(", ") { arg ->
            substituteTypeExpression(arg.trim(), bindings)
        }
        return "$outerSimple<$mappedArgs>"
    }

    private fun extractPlaceholderName(gt: GenericsType): String? = when {
        gt.isPlaceholder -> gt.name
        gt.isWildcard -> {
            val bound = gt.lowerBound
                ?: gt.upperBounds?.singleOrNull { it.isGenericsPlaceHolder }
            bound?.takeIf { it.isGenericsPlaceHolder }?.unresolvedName
        }
        else -> null
    }

    private fun extractConcreteGenericsText(gt: GenericsType): String? {
        if (gt.isPlaceholder) return null
        if (gt.isWildcard) {
            val bound = gt.lowerBound
                ?: gt.upperBounds?.singleOrNull { !it.isGenericsPlaceHolder && it.name != "java.lang.Object" }
            return bound?.takeUnless { it.isGenericsPlaceHolder }?.displayNameWithArguments()
        }
        return gt.displayText().takeUnless { it == "?" }
    }

    private fun containsUnresolvedVar(typeText: String, declaredVars: Set<String>): Boolean {
        val base = stripArraySuffixes(typeText)
        return when {
            base == "?" || "?" in base || base in declaredVars -> true
            '<' !in base -> false
            else -> splitTopLevelComma(base.substringAfter('<').substringBeforeLast('>'))
                .any { containsUnresolvedVar(it.trim(), declaredVars) }
        }
    }

    private fun stripArraySuffixes(typeText: String): String {
        var current = typeText.trim()
        while (current.endsWith("[]")) {
            current = current.removeSuffix("[]").trim()
        }
        return current
    }
}

private fun isDelegatesToAnnotation(ann: AnnotationNode): Boolean {
    val name = ann.classNode.redirect().name
    return name == DELEGATES_TO_FQN || (!ann.classNode.isResolved && ann.classNode.nameWithoutPackage == "DelegatesTo")
}

private fun isDelegatesToTargetAnnotation(ann: AnnotationNode): Boolean {
    val name = ann.classNode.redirect().name
    return name == DELEGATES_TO_TARGET_FQN ||
        name == "groovy.lang.DelegatesTo.Target" ||
        (!ann.classNode.isResolved && ann.classNode.nameWithoutPackage in setOf("Target", "DelegatesTo\$Target"))
}

private fun isClosureParamsAnnotation(ann: AnnotationNode): Boolean {
    val name = ann.classNode.redirect().name
    return name == CLOSURE_PARAMS_FQN ||
        (!ann.classNode.isResolved && ann.classNode.nameWithoutPackage == "ClosureParams")
}

private fun targetAnnotationName(ann: AnnotationNode): String =
    (ann.getMember("value") as? ConstantExpression)?.value as? String ?: ""

private fun extractExplicitDelegatesToClass(ann: AnnotationNode): ClassNode? {
    val valueExpr = ann.getMember("value") as? ClassExpression ?: return null
    val targetType = valueExpr.type.redirect()
    val fqn = targetType.name
    val isUnresolvedBareTarget = !targetType.isResolved &&
        !targetType.isPrimaryClassNode &&
        '.' !in fqn &&
        fqn == "Target"
    val isSentinel = fqn == DELEGATES_TO_TARGET_FQN ||
        fqn == "groovy.lang.DelegatesTo.Target" ||
        isUnresolvedBareTarget
    return valueExpr.type.takeUnless { isSentinel }
}

private fun parseStrategy(expr: Expression?): ClosureDelegationStrategy? = when (expr) {
    is ConstantExpression -> when (expr.value) {
        STRATEGY_OWNER_FIRST -> ClosureDelegationStrategy.OWNER_FIRST
        STRATEGY_DELEGATE_FIRST -> ClosureDelegationStrategy.DELEGATE_FIRST
        STRATEGY_OWNER_ONLY -> ClosureDelegationStrategy.OWNER_ONLY
        STRATEGY_DELEGATE_ONLY -> ClosureDelegationStrategy.DELEGATE_ONLY
        STRATEGY_TO_SELF -> ClosureDelegationStrategy.TO_SELF
        else -> null
    }
    is PropertyExpression -> strategyFromName(expr.propertyAsString)
    is VariableExpression -> strategyFromName(expr.name)
    else -> null
}

private fun strategyFromName(name: String?): ClosureDelegationStrategy? = when (name) {
    "OWNER_FIRST" -> ClosureDelegationStrategy.OWNER_FIRST
    "DELEGATE_FIRST" -> ClosureDelegationStrategy.DELEGATE_FIRST
    "OWNER_ONLY" -> ClosureDelegationStrategy.OWNER_ONLY
    "DELEGATE_ONLY" -> ClosureDelegationStrategy.DELEGATE_ONLY
    "TO_SELF" -> ClosureDelegationStrategy.TO_SELF
    else -> null
}

private fun extractStringOptions(expr: Expression?): List<String> = when (expr) {
    is ConstantExpression -> listOfNotNull(expr.value as? String)
    is ListExpression -> expr.expressions.mapNotNull { (it as? ConstantExpression)?.value as? String }
    else -> emptyList()
}

private fun simplifyTypeName(raw: String): String {
    if ('<' !in raw) return stripPackagePrefix(raw)
    val outer = stripPackagePrefix(raw.substringBefore('<').trim())
    val inner = raw.substringAfter('<').substringBeforeLast('>')
    val simplifiedArgs = splitTopLevelComma(inner).joinToString(", ") { simplifyTypeName(it.trim()) }
    return "$outer<$simplifiedArgs>"
}

private fun stripPackagePrefix(fqn: String): String {
    val parts = fqn.replace('$', '.').split('.')
    val firstTypeIdx = parts.indexOfFirst { it.firstOrNull()?.isUpperCase() == true }
    return if (firstTypeIdx >= 0) parts.subList(firstTypeIdx, parts.size).joinToString(".") else parts.last()
}

private fun splitTopLevelComma(input: String): List<String> {
    val parts = mutableListOf<String>()
    var depth = 0
    var start = 0
    for (i in input.indices) {
        when (input[i]) {
            '<' -> depth++
            '>' -> if (depth > 0) depth--
            ',' -> if (depth == 0) {
                parts += input.substring(start, i).trim()
                start = i + 1
            }
        }
    }
    val tail = input.substring(start).trim()
    if (tail.isNotEmpty()) parts += tail
    return parts
}
