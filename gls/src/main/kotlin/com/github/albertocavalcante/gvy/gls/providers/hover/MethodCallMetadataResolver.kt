// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.methodsSafe
import com.github.albertocavalcante.gvy.gls.documentation.DocExtractor
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.gls.providers.hover.model.DocumentationModelAdapter
import com.github.albertocavalcante.gvy.gls.providers.inferCallReceiver
import com.github.albertocavalcante.gvy.gls.services.ClasspathService
import com.github.albertocavalcante.gvy.gls.services.GdkExtensionMethod
import com.github.albertocavalcante.gvy.gls.services.GroovyGdkProvider
import com.github.albertocavalcante.gvy.gls.services.ReflectedMethod
import com.github.albertocavalcante.gvy.gls.services.reflectSafely
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.gvy.semantics.native.HoverCallSite
import com.github.albertocavalcante.gvy.semantics.native.attachInferredTypeArguments
import com.github.albertocavalcante.gvy.semantics.native.countDistinctMethodOverloads
import com.github.albertocavalcante.gvy.semantics.native.defaultHoverDisplayModifiers
import com.github.albertocavalcante.gvy.semantics.native.extractCallSite
import com.github.albertocavalcante.gvy.semantics.native.formatSubstitutedExtensionSignature
import com.github.albertocavalcante.gvy.semantics.native.formatSubstitutedMethodSignature
import com.github.albertocavalcante.gvy.semantics.native.hasDynamicOrSpreadArgument
import com.github.albertocavalcante.gvy.semantics.native.hasSpreadArgument
import com.github.albertocavalcante.gvy.semantics.native.matchDecompiledMethod
import com.github.albertocavalcante.gvy.semantics.native.methodArityRange
import com.github.albertocavalcante.gvy.semantics.native.methodOverloadKey
import com.github.albertocavalcante.gvy.semantics.receiverOf
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.transform.stc.ExtensionMethodNode
import org.slf4j.LoggerFactory
import java.lang.reflect.Modifier

/** Resolves proven method targets; ambiguous or dynamic calls keep their honest call summary. */
class MethodCallMetadataResolver(
    private val classpathService: ClasspathService,
    private val gdkProvider: GroovyGdkProvider,
    private val semantics: GroovySemantics,
) {
    private val logger = LoggerFactory.getLogger(MethodCallMetadataResolver::class.java)

    data class MethodMetadata(
        val signature: String,
        val declaringClass: String,
        val returnType: String,
        val documentation: String? = null,
        val isExtension: Boolean = false,
        val documentationModel: Documentation? = null,
        val methodName: String? = null,
        val parameterTypes: List<String>? = null,
        val targetMethodNode: MethodNode? = null,
        val sourceClassName: String? = null,
        val otherOverloadCount: Int = 0,
    )

    data class CandidateResolution(
        val container: String?,
        val signatures: List<String>,
        val totalCount: Int,
        val isExtension: Boolean = false,
    )

    internal fun loadBinaryClass(fqn: String): Class<*>? = classpathService.loadClass(fqn)

    internal fun loadClassFileNode(fqn: String): ClassNode? = reflectSafely({ "loading class file $fqn" }, null) {
        classpathService.loadClass(fqn)?.let(ClassFileClassNodes::of)
            ?: ClassFileClassNodes.resolve(fqn, ClassFileClassNodes::class.java.classLoader)
    }

    fun resolveMethodCall(
        call: MethodCallExpression,
        moduleNode: ModuleNode?,
        model: GroovyAstModel? = null,
    ): MethodMetadata? {
        val name = call.methodAsString?.takeIf { it.isNotBlank() } ?: return null
        val target = call.methodTarget ?: call.getNodeMetaData<Any>("targetMethod") as? MethodNode
        if (target != null) {
            return resolveAttachedTarget(call, target, moduleNode, model)
        }
        return resolveCall(call, moduleNode, receiverFor(call, moduleNode, model), name)
    }

    /**
     * Collects the top [maxCandidates] distinct candidate signatures for an ambiguous or dynamic
     * method call on a known receiver, preserving declared-method priority over GDK extensions.
     */
    fun resolveCandidateSignatures(
        call: MethodCallExpression,
        moduleNode: ModuleNode?,
        model: GroovyAstModel? = null,
        maxCandidates: Int = MAX_AMBIGUOUS_CANDIDATES,
    ): CandidateResolution? {
        val name = call.methodAsString?.takeIf { it.isNotBlank() } ?: return null
        val evidence = receiverFor(call, moduleNode, model)
        val receiver = resolveReceiverNode(call, moduleNode, evidence) ?: return null
        val arguments = (call.arguments as? TupleExpression)?.expressions ?: return null
        val callSite = HoverCallSite(arguments, extractCallSite(call).explicitTypeArguments)
        return CandidateResolver(this, classpathService, gdkProvider)
            .collect(evidence.isStatic, receiver, callSite, name, maxCandidates)
    }

    private fun resolveAttachedTarget(
        call: MethodCallExpression,
        target: MethodNode,
        moduleNode: ModuleNode?,
        model: GroovyAstModel?,
    ): MethodMetadata {
        val base = target.toHoverMetadata()
        val evidence = receiverFor(call, moduleNode, model)
        val receiver = resolveReceiverNode(call, moduleNode, evidence)
        val callSite = extractCallSite(call)
        val substituted = if (receiver != null) {
            formatSubstitutedMethodSignature(
                method = target,
                receiver = receiver,
                arguments = callSite.arguments,
                displayModifiers = defaultHoverDisplayModifiers(target),
                maxLineLength = HOVER_SIGNATURE_MAX_LINE_LENGTH,
                explicitTypeArguments = callSite.explicitTypeArguments,
            )
        } else {
            base.signature
        }
        val otherCount = receiver?.let { countOtherOverloadsForAttached(target, it, evidence.isStatic) } ?: 0
        return base.copy(signature = substituted, otherOverloadCount = otherCount)
    }

    private fun resolveCall(
        call: MethodCallExpression,
        moduleNode: ModuleNode?,
        evidence: Receiver,
        name: String,
    ): MethodMetadata? {
        val receiver = resolveReceiverNode(call, moduleNode, evidence) ?: return null
        val arguments = (call.arguments as? TupleExpression)?.expressions ?: return null
        val callSite = HoverCallSite(arguments, extractCallSite(call).explicitTypeArguments)
        return resolveOnReceiver(evidence.isStatic, receiver, callSite, name)
    }

    private fun resolveReceiverNode(
        call: MethodCallExpression,
        moduleNode: ModuleNode?,
        evidence: Receiver,
    ): ClassNode? = when (evidence) {
        is Receiver.ImplicitThis -> moduleNode?.classes?.find { it.name == evidence.owner.value }
        is Receiver.Resolved -> {
            val type = evidence.memberOwner.value
            val base = call.objectExpression.type.takeIf { it.name == type } ?: lookupType(type, moduleNode)
            val hasCallSiteGenerics = base !== base.redirect() && !base.genericsTypes.isNullOrEmpty()
            if (!hasCallSiteGenerics && moduleNode != null) {
                attachInferredTypeArguments(base, inferReceiver(call.objectExpression, moduleNode))
            } else {
                base
            }
        }
        Receiver.OwnerOrDelegate, is Receiver.Unknown -> null
    }

    private fun resolveOnReceiver(
        staticCall: Boolean,
        receiver: ClassNode,
        callSite: HoverCallSite,
        name: String,
    ): MethodMetadata? {
        // Source ASTs retain defaults and Groovydoc. Binary members use the reflected snapshot below,
        // which preserves source parameter names/documentation rather than compiler-generated arg0 names.
        val sourceReceiver = receiver.redirect().isPrimaryClassNode
        // Removing non-public overloads before ranking can fabricate a less-specific public target.
        val methods = receiver.takeIf { sourceReceiver }?.methodsSafe(name).orEmpty().filter {
            !staticCall || it.isStatic
        }
        val nativeMatches = HoverMethodSelection.select(receiver, methods, callSite.arguments)
        // Current source, including its inherited methods, shadows binary outputs with the same class name.
        return when {
            nativeMatches.isNotEmpty() -> nativeMatches.singleOrNull()?.takeIf { it.isPublic }?.let { selected ->
                val publicCount = countDistinctMethodOverloads(methods.filter { it.isPublic })
                selected.toHoverMetadata(
                    receiver = receiver,
                    callSite = callSite,
                    otherOverloadCount = (publicCount - 1).coerceAtLeast(0),
                )
            }
            sourceReceiver && staticCall -> null
            sourceReceiver -> resolveExtension(receiver, callSite, name)
            else -> resolveExternal(staticCall, receiver, callSite, name)
        }
    }

    private fun resolveExternal(
        staticCall: Boolean,
        receiver: ClassNode,
        callSite: HoverCallSite,
        name: String,
    ): MethodMetadata? {
        val reflected = classpathService.getMethods(receiver.name).filter {
            it.name == name && it.isPublic && (!staticCall || it.isStatic)
        }
        // Groovy's owner distance is zero for equal receiver/owner names. Inherited owners need their
        // real hierarchy as well as the parameter types' hierarchy to rank overloads correctly.
        val matchingReceiver = if (reflected.all { it.declaringClass == receiver.name }) {
            receiver
        } else {
            metadataType(receiver) ?: return null
        }
        val reflectedNodes = reflected.map { toMethodNode(it, matchingReceiver) ?: return null }
        val reflectedMatches = HoverMethodSelection.select(matchingReceiver, reflectedNodes, callSite.arguments)
        return when {
            reflectedMatches.isNotEmpty() -> reflectedMatches.singleOrNull()?.let { selected ->
                val chosen = reflected[reflectedNodes.indexOf(selected)]
                val distinctCount = reflected.distinctBy { it.qualifiedParameters }.size
                toMethodMetadata(
                    method = chosen,
                    receiver = receiver,
                    callSite = callSite,
                    otherOverloadCount = (distinctCount - 1).coerceAtLeast(0),
                )
            }

            staticCall -> null
            else -> resolveExtension(matchingReceiver, callSite, name)
        }
    }

    private fun resolveExtension(receiver: ClassNode, callSite: HoverCallSite, name: String): MethodMetadata? {
        val extensions = gdkProvider.getQualifiedMethodsForType(receiver.name).filter { it.display.name == name }
        val extensionNodes = extensions.map {
            methodNode(it.display.name, it.qualifiedParameters, receiver, Modifier.PUBLIC) ?: return null
        }
        val extension = HoverMethodSelection.select(receiver, extensionNodes, callSite.arguments)
            .singleOrNull() ?: return null
        val chosen = extensions[extensionNodes.indexOf(extension)]
        val distinctCount = extensions.distinctBy { it.qualifiedParameters }.size
        val sourceParameterTypes = listOf(chosen.selfType) + chosen.qualifiedParameters
        val substitutedSignature = resolveDecompiledExtensionSignature(
            classpathService = classpathService,
            method = chosen.display,
            sourceParameterTypes = sourceParameterTypes,
            receiver = receiver,
            callSite = callSite,
        )
        return chosen.display.toMethodMetadata(
            sourceParameterTypes = sourceParameterTypes,
            otherOverloadCount = (distinctCount - 1).coerceAtLeast(0),
            signatureOverride = substitutedSignature,
        )
    }

    internal fun receiverFor(call: MethodCallExpression, module: ModuleNode?, model: GroovyAstModel?): Receiver =
        receiverOf(call, { model?.getParent(it) }) { expression ->
            inferCallReceiver(expression, call, model) { inferReceiver(it, module) }
        }

    private fun inferReceiver(expression: Expression, module: ModuleNode?): SemanticType = runCatching {
        module?.let { semantics.resolveType(expression, it) } ?: SemanticType.Unknown("No module context available")
    }.getOrElse { error ->
        rethrowIfCancellationOrError(error)
        logger.debug("Failed to resolve receiver type for method call", error)
        SemanticType.Unknown("Receiver inference failed")
    }

    internal fun toMethodNode(method: ReflectedMethod, receiver: ClassNode): MethodNode? {
        val declaredOwner = ClassHelper.make(method.declaringClass)
        val owner = if (method.declaringClass == receiver.name) {
            declaredOwner
        } else {
            metadataType(declaredOwner) ?: return null
        }
        return methodNode(
            method.name,
            method.qualifiedParameters,
            owner,
            Modifier.PUBLIC or if (method.isStatic) Modifier.STATIC else 0,
        )
    }

    internal fun methodNode(name: String, types: List<String>, owner: ClassNode, modifiers: Int): MethodNode? {
        val parameters = types.mapIndexed { index, type ->
            Parameter(parameterType(type) ?: return null, "arg$index")
        }
        return MethodNode(
            name,
            modifiers,
            ClassHelper.OBJECT_TYPE,
            parameters.toTypedArray(),
            null,
            null,
        ).apply { declaringClass = owner }
    }

    private fun parameterType(type: String): ClassNode? = when {
        type.endsWith("[]") -> parameterType(type.removeSuffix("[]"))?.makeArray()
        type.endsWith("...") -> parameterType(type.removeSuffix("..."))?.makeArray()
        else -> metadataType(ClassHelper.make(type))
    }

    internal fun metadataType(type: ClassNode): ClassNode? =
        if (type.redirect().isResolved || type.redirect().isPrimaryClassNode) {
            type
        } else {
            // Retain a distinct reference per erased snapshot while borrowing the class's hierarchy and generics.
            // Overload ranking reads only those, so the node comes from the class file: a reflective node would
            // read every annotation of the class and its members, and so initialise project enums.
            classpathService.loadClass(type.name)?.let(ClassFileClassNodes::of)?.plainNodeReference?.also { copy ->
                if (type !== type.redirect() && !type.genericsTypes.isNullOrEmpty()) {
                    copy.setGenericsTypes(type.genericsTypes)
                }
            }
        }

    internal fun toMethodMetadata(
        method: ReflectedMethod,
        receiver: ClassNode,
        callSite: HoverCallSite,
        otherOverloadCount: Int = 0,
    ): MethodMetadata {
        val decompiledSignature = decompileReflectedMethodSignature(classpathService, method, receiver, callSite)
        val signature = decompiledSignature ?: run {
            val formattedParams = method.displayParameters.mapIndexed { index, type ->
                "$type ${method.parameterNames.getOrNull(index) ?: "arg$index"}"
            }
            formatSignatureLine("${method.returnType} ${method.name}", formattedParams)
        }
        return MethodMetadata(
            signature = signature,
            declaringClass = method.declaringClass,
            returnType = method.returnType,
            // The reflected `doc` is a label for completion, not documentation of the method.
            documentation = null,
            isExtension = false,
            documentationModel = null,
            methodName = method.name,
            parameterTypes = method.qualifiedParameters,
            otherOverloadCount = otherOverloadCount,
        )
    }

    private companion object {
        const val MAX_AMBIGUOUS_CANDIDATES = 3
    }
}

private fun decompileReflectedMethodSignature(
    classpathService: ClasspathService,
    method: ReflectedMethod,
    receiver: ClassNode,
    callSite: HoverCallSite,
): String? = reflectSafely({ "decompiling method ${method.declaringClass}.${method.name}" }, null) {
    val decompiledOwner = classpathService.loadClass(method.declaringClass)?.let(ClassFileClassNodes::of)
    val decompiledMethod = decompiledOwner?.let {
        matchDecompiledMethod(it, method.name, method.qualifiedParameters, method.isStatic)
    } ?: return@reflectSafely null
    formatSubstitutedMethodSignature(
        method = decompiledMethod,
        receiver = receiver,
        arguments = callSite.arguments,
        displayModifiers = defaultHoverDisplayModifiers(decompiledMethod),
        parameterNameOverrides = method.parameterNames,
        isVarArgsOverride = method.isVarArgs,
        showAnnotations = false,
        maxLineLength = HOVER_SIGNATURE_MAX_LINE_LENGTH,
        explicitTypeArguments = callSite.explicitTypeArguments,
    )
}

private fun resolveDecompiledExtensionSignature(
    classpathService: ClasspathService,
    method: GdkExtensionMethod,
    sourceParameterTypes: List<String>,
    receiver: ClassNode,
    callSite: HoverCallSite,
): String? {
    val qualifiedOrigin = method.qualifiedOriginClass.takeIf { it.isNotBlank() } ?: return null
    return reflectSafely({ "substituting GDK extension $qualifiedOrigin.${method.name}" }, null) {
        val decompiledOrigin = classpathService.loadClass(qualifiedOrigin)?.let(ClassFileClassNodes::readDecompiled)
            ?: ClassFileClassNodes.readDecompiled(qualifiedOrigin)
            ?: return@reflectSafely null
        val decompiledMethod = matchDecompiledMethod(
            decompiledOrigin,
            method.name,
            sourceParameterTypes,
            isStatic = true,
        ) ?: return@reflectSafely null
        if (decompiledMethod.genericsTypes.isNullOrEmpty()) return@reflectSafely null
        formatSubstitutedExtensionSignature(
            extensionMethod = decompiledMethod,
            receiver = receiver,
            arguments = callSite.arguments,
            parameterNameOverrides = method.parameterNames,
            isVarArgsOverride = method.displayParameterTypes.lastOrNull()?.endsWith("...") == true,
            maxLineLength = HOVER_SIGNATURE_MAX_LINE_LENGTH,
            explicitTypeArguments = callSite.explicitTypeArguments,
        )
    }
}

internal fun MethodNode.toHoverMetadata(
    receiver: ClassNode? = null,
    callSite: HoverCallSite = HoverCallSite(),
    otherOverloadCount: Int = 0,
): MethodCallMetadataResolver.MethodMetadata {
    val extension = this as? ExtensionMethodNode
    val declaration = extension?.extensionMethodNode ?: this
    val displayModifiers = defaultHoverDisplayModifiers(this)
    val doc = DocExtractor.extractAttachedDocumentation(declaration).takeUnless { it.isEmpty() }
    val signature = if (receiver != null) {
        formatSubstitutedMethodSignature(
            method = this,
            receiver = receiver,
            arguments = callSite.arguments,
            displayModifiers = displayModifiers,
            maxLineLength = HOVER_SIGNATURE_MAX_LINE_LENGTH,
            explicitTypeArguments = callSite.explicitTypeArguments,
        )
    } else {
        SignatureFormatter.formatMethod(
            this,
            HOVER_SIGNATURE_OPTIONS,
            displayModifiers = displayModifiers,
        )
    }
    return MethodCallMetadataResolver.MethodMetadata(
        signature = signature,
        declaringClass = declaration.declaringClass?.name ?: "unknown",
        returnType = returnType.name,
        documentation = doc?.let(DocumentationModelAdapter::renderSummaryText),
        isExtension = extension != null,
        documentationModel = doc,
        methodName = declaration.name,
        parameterTypes = declaration.parameters.map { it.type.name },
        targetMethodNode = declaration,
        otherOverloadCount = otherOverloadCount,
    )
}

private class CandidateResolver(
    private val resolver: MethodCallMetadataResolver,
    private val classpathService: ClasspathService,
    private val gdkProvider: GroovyGdkProvider,
) {
    fun collect(
        staticCall: Boolean,
        receiver: ClassNode,
        callSite: HoverCallSite,
        name: String,
        maxCandidates: Int,
    ): MethodCallMetadataResolver.CandidateResolution? {
        val isDynamic = hasDynamicOrSpreadArgument(callSite.arguments)
        return if (receiver.redirect().isPrimaryClassNode) {
            collectSource(staticCall, receiver, callSite, name, isDynamic, maxCandidates)
        } else {
            collectBinary(staticCall, receiver, callSite, name, isDynamic, maxCandidates)
        }
    }

    @Suppress("LongParameterList")
    private fun collectSource(
        staticCall: Boolean,
        receiver: ClassNode,
        callSite: HoverCallSite,
        name: String,
        isDynamic: Boolean,
        maxCandidates: Int,
    ): MethodCallMetadataResolver.CandidateResolution? {
        val publicMethods = receiver.methodsSafe(name)
            .filter {
                it.isPublic &&
                    !it.isSynthetic &&
                    (it.modifiers and Modifier.VOLATILE) == 0 &&
                    (!staticCall || it.isStatic)
            }
            .distinctBy(::methodOverloadKey)
        val candidates = selectAmbiguousOrDynamic(receiver, publicMethods, callSite.arguments, isDynamic)
        return when {
            candidates.isNotEmpty() -> {
                val signatures = candidates.map {
                    formatSubstitutedMethodSignature(
                        method = it,
                        receiver = receiver,
                        arguments = callSite.arguments,
                        explicitTypeArguments = callSite.explicitTypeArguments,
                    )
                }.distinct()
                MethodCallMetadataResolver.CandidateResolution(
                    receiver.ownerContainerName(),
                    signatures.take(maxCandidates),
                    signatures.size,
                )
            }
            staticCall -> null
            else -> collectExtensions(receiver, callSite, name, isDynamic, maxCandidates)
        }
    }

    @Suppress("LongParameterList")
    private fun collectBinary(
        staticCall: Boolean,
        receiver: ClassNode,
        callSite: HoverCallSite,
        name: String,
        isDynamic: Boolean,
        maxCandidates: Int,
    ): MethodCallMetadataResolver.CandidateResolution? {
        val reflected = classpathService.getMethods(receiver.name).filter {
            it.name == name && it.isPublic && (!staticCall || it.isStatic)
        }
        val matchingReceiver = if (reflected.all { it.declaringClass == receiver.name }) {
            receiver
        } else {
            resolver.metadataType(receiver) ?: return null
        }
        val picked = pickBinary(reflected, matchingReceiver, callSite.arguments, isDynamic)
        return when {
            picked.isNotEmpty() -> {
                val signatures = picked.map {
                    resolver.toMethodMetadata(it, receiver, callSite, otherOverloadCount = 0).signature
                }.distinct()
                MethodCallMetadataResolver.CandidateResolution(
                    receiver.name,
                    signatures.take(maxCandidates),
                    signatures.size,
                )
            }
            staticCall -> null
            else -> collectExtensions(matchingReceiver, callSite, name, isDynamic, maxCandidates)
        }
    }

    private fun pickBinary(
        reflected: List<ReflectedMethod>,
        matchingReceiver: ClassNode,
        arguments: List<Expression>,
        isDynamic: Boolean,
    ): List<ReflectedMethod> {
        val reflectedNodes = reflected.mapNotNull { resolver.toMethodNode(it, matchingReceiver) }
        if (reflectedNodes.size != reflected.size || reflected.isEmpty()) return emptyList()
        return if (isDynamic) {
            val hasSpread = hasSpreadArgument(arguments)
            prioritizeByArity(reflected, arguments.size, hasSpread) { method ->
                val max = if (method.isVarArgs) Int.MAX_VALUE else method.qualifiedParameters.size
                val min = if (method.isVarArgs) {
                    (method.qualifiedParameters.size - 1).coerceAtLeast(0)
                } else {
                    method.qualifiedParameters.size
                }
                min..max
            }
        } else {
            val matches = HoverMethodSelection.select(matchingReceiver, reflectedNodes, arguments)
            if (matches.size > 1) matches.map { reflected[reflectedNodes.indexOf(it)] } else emptyList()
        }
    }

    private fun collectExtensions(
        receiver: ClassNode,
        callSite: HoverCallSite,
        name: String,
        isDynamic: Boolean,
        maxCandidates: Int,
    ): MethodCallMetadataResolver.CandidateResolution? {
        val extensions = gdkProvider.getQualifiedMethodsForType(receiver.name).filter { it.display.name == name }
        if (extensions.isEmpty()) return null
        val picked = if (isDynamic) {
            val hasSpread = hasSpreadArgument(callSite.arguments)
            prioritizeByArity(extensions, callSite.arguments.size, hasSpread) { ext ->
                val isVarArgs = ext.display.displayParameterTypes.lastOrNull()?.endsWith("...") == true
                val max = if (isVarArgs) Int.MAX_VALUE else ext.qualifiedParameters.size
                val min = if (isVarArgs) {
                    (ext.qualifiedParameters.size - 1).coerceAtLeast(0)
                } else {
                    ext.qualifiedParameters.size
                }
                min..max
            }
        } else {
            val nodes = extensions.mapNotNull {
                resolver.methodNode(it.display.name, it.qualifiedParameters, receiver, Modifier.PUBLIC)
            }
            val matches = if (nodes.size == extensions.size) {
                HoverMethodSelection.select(receiver, nodes, callSite.arguments)
            } else {
                emptyList()
            }
            if (matches.size > 1) matches.map { extensions[nodes.indexOf(it)] } else emptyList()
        }
        if (picked.isEmpty()) return null
        val signatures = picked.map {
            it.display.toMethodMetadata(listOf(it.selfType) + it.qualifiedParameters).signature
        }.distinct()
        return MethodCallMetadataResolver.CandidateResolution(
            container = picked.first().display.originClass,
            signatures = signatures.take(maxCandidates),
            totalCount = signatures.size,
            isExtension = true,
        )
    }
}

// Groovy uses JVM array names for extension lookup. Preserve source nodes for component types.
private fun lookupType(name: String, module: ModuleNode?): ClassNode = when {
    name.endsWith("[]") -> lookupType(name.removeSuffix("[]"), module).makeArray()
    else -> module?.classes?.find { it.name == name } ?: ClassHelper.make(name)
}

private fun GdkExtensionMethod.toMethodMetadata(
    sourceParameterTypes: List<String>,
    otherOverloadCount: Int = 0,
    signatureOverride: String? = null,
): MethodCallMetadataResolver.MethodMetadata {
    val formattedParams = displayParameterTypes.mapIndexed { index, type ->
        "$type ${parameterNames.getOrNull(index) ?: "arg$index"}"
    }
    return MethodCallMetadataResolver.MethodMetadata(
        signature = signatureOverride ?: formatSignatureLine("$returnType $name", formattedParams),
        declaringClass = originClass,
        returnType = returnType,
        // The index fills `doc` with a label for completion; it is not documentation of the method.
        documentation = null,
        isExtension = true,
        documentationModel = null,
        methodName = name,
        parameterTypes = sourceParameterTypes,
        sourceClassName = qualifiedOriginClass,
        otherOverloadCount = otherOverloadCount,
    )
}

private fun countOtherOverloadsForAttached(target: MethodNode, receiver: ClassNode, staticCall: Boolean): Int {
    if (target is ExtensionMethodNode) return 0
    val methods = receiver.redirect().methodsSafe(target.name).filter {
        it.isPublic && (!staticCall || it.isStatic)
    }
    return (countDistinctMethodOverloads(methods) - 1).coerceAtLeast(0)
}

private fun selectAmbiguousOrDynamic(
    receiver: ClassNode,
    methods: List<MethodNode>,
    arguments: List<Expression>,
    isDynamic: Boolean,
): List<MethodNode> {
    if (methods.isEmpty()) return emptyList()
    if (isDynamic) {
        return prioritizeByArity(methods, arguments.size, hasSpreadArgument(arguments), ::methodArityRange)
    }
    val matches = HoverMethodSelection.select(receiver, methods, arguments)
    return if (matches.size > 1) matches else emptyList()
}

private fun <T> prioritizeByArity(
    items: List<T>,
    arity: Int,
    hasSpread: Boolean,
    arityRange: (T) -> IntRange,
): List<T> {
    val exact = items.filter { range -> arityRange(range).let { it.first == arity && it.last == arity } }
    val compatible = items.filter { item ->
        val range = arityRange(item)
        arity in range && !(range.first == arity && range.last == arity)
    }
    return if (hasSpread) {
        val incompatible = items.filter { arity !in arityRange(it) }
        exact + compatible + incompatible
    } else {
        exact + compatible
    }
}

private fun formatSignatureLine(prefix: String, formattedParams: List<String>): String {
    val singleLine = "$prefix(${formattedParams.joinToString(", ")})"
    if (singleLine.length <= HOVER_SIGNATURE_MAX_LINE_LENGTH || formattedParams.size <= 1) {
        return singleLine
    }
    return "$prefix(\n${formattedParams.joinToString(",\n") { "    $it" }}\n)"
}

internal fun MethodCallMetadataResolver.loadDecompiledClassNode(fqn: String): ClassNode? =
    reflectSafely({ "reading class file $fqn" }, null) {
        loadBinaryClass(fqn)?.let(ClassFileClassNodes::readDecompiled)
            ?: ClassFileClassNodes.readDecompiled(fqn)
    }

internal fun MethodCallMetadataResolver.resolveDecompiledMethodTarget(
    call: MethodCallExpression,
    moduleNode: ModuleNode?,
    model: GroovyAstModel?,
): MethodNode? {
    val metadata = resolveMethodCall(call, moduleNode, model) ?: return null
    val ownerFqn = (metadata.sourceClassName ?: metadata.declaringClass)
        .takeUnless { it.isBlank() || it == "unknown" }
    val methodName = metadata.methodName
    val paramTypes = metadata.parameterTypes
    return metadata.targetMethodNode ?: if (ownerFqn != null && methodName != null && paramTypes != null) {
        val isStatic = metadata.isExtension || receiverFor(call, moduleNode, model).isStatic
        loadDecompiledClassNode(ownerFqn)?.let { decompiled ->
            matchDecompiledMethod(decompiled, methodName, paramTypes, isStatic)
        }
    } else {
        null
    }
}
