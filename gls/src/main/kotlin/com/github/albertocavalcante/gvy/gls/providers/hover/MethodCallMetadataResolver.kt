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
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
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
    )

    fun resolveMethodCall(
        call: MethodCallExpression,
        moduleNode: ModuleNode?,
        model: GroovyAstModel? = null,
    ): MethodMetadata? {
        val name = call.methodAsString?.takeIf { it.isNotBlank() } ?: return null
        val target = call.methodTarget ?: call.getNodeMetaData<Any>("targetMethod") as? MethodNode
        return target?.toHoverMetadata() ?: resolveCall(call, moduleNode, receiverFor(call, moduleNode, model), name)
    }

    private fun resolveCall(
        call: MethodCallExpression,
        moduleNode: ModuleNode?,
        evidence: Receiver,
        name: String,
    ): MethodMetadata? {
        val receiver = when (evidence) {
            is Receiver.ImplicitThis -> moduleNode?.classes?.find { it.name == evidence.owner.value }
            is Receiver.Resolved -> {
                val type = evidence.memberOwner.value
                call.objectExpression.type.takeIf { it.name == type } ?: lookupType(type, moduleNode)
            }
            Receiver.OwnerOrDelegate, is Receiver.Unknown -> null
        } ?: return null
        val arguments = (call.arguments as? TupleExpression)?.expressions ?: return null
        return resolveOnReceiver(evidence.isStatic, receiver, arguments, name)
    }

    private fun resolveOnReceiver(
        staticCall: Boolean,
        receiver: ClassNode,
        arguments: List<Expression>,
        name: String,
    ): MethodMetadata? {
        // Source ASTs retain defaults and Groovydoc. Binary members use the reflected snapshot below,
        // which preserves source parameter names/documentation rather than compiler-generated arg0 names.
        val sourceReceiver = receiver.redirect().isPrimaryClassNode
        // Removing non-public overloads before ranking can fabricate a less-specific public target.
        val methods = receiver.takeIf { sourceReceiver }?.methodsSafe(name).orEmpty().filter {
            !staticCall || it.isStatic
        }
        val nativeMatches = HoverMethodSelection.select(receiver, methods, arguments)
        // Current source, including its inherited methods, shadows binary outputs with the same class name.
        return when {
            nativeMatches.isNotEmpty() -> nativeMatches.singleOrNull()?.takeIf { it.isPublic }?.toHoverMetadata()
            sourceReceiver && staticCall -> null
            sourceReceiver -> resolveExtension(receiver, arguments, name)
            else -> resolveExternal(staticCall, receiver, arguments, name)
        }
    }

    private fun resolveExternal(
        staticCall: Boolean,
        receiver: ClassNode,
        arguments: List<Expression>,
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
        val reflectedNodes = reflected.map { it.toMethodNode(matchingReceiver) ?: return null }
        val reflectedMatches = HoverMethodSelection.select(matchingReceiver, reflectedNodes, arguments)
        return when {
            reflectedMatches.isNotEmpty() -> reflectedMatches.singleOrNull()?.let { selected ->
                reflected[reflectedNodes.indexOf(selected)].toMethodMetadata()
            }

            staticCall -> null
            else -> resolveExtension(matchingReceiver, arguments, name)
        }
    }

    private fun resolveExtension(receiver: ClassNode, arguments: List<Expression>, name: String): MethodMetadata? {
        val extensions = gdkProvider.getQualifiedMethodsForType(receiver.name).filter { it.display.name == name }
        val extensionNodes = extensions.map {
            methodNode(it.display.name, it.qualifiedParameters, receiver, Modifier.PUBLIC) ?: return null
        }
        val extension = HoverMethodSelection.select(receiver, extensionNodes, arguments).singleOrNull() ?: return null
        val chosen = extensions[extensionNodes.indexOf(extension)]
        return chosen.display.toMethodMetadata(listOf(chosen.selfType) + chosen.qualifiedParameters)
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

    // Groovy uses JVM array names for extension lookup. Preserve source nodes for component types.
    private fun lookupType(name: String, module: ModuleNode?): ClassNode = when {
        name.endsWith("[]") -> lookupType(name.removeSuffix("[]"), module).makeArray()
        else -> module?.classes?.find { it.name == name } ?: ClassHelper.make(name)
    }

    private fun ReflectedMethod.toMethodNode(receiver: ClassNode): MethodNode? {
        val declaredOwner = ClassHelper.make(declaringClass)
        val owner = if (declaringClass == receiver.name) declaredOwner else metadataType(declaredOwner) ?: return null
        return methodNode(name, qualifiedParameters, owner, Modifier.PUBLIC or if (isStatic) Modifier.STATIC else 0)
    }

    private fun methodNode(name: String, types: List<String>, owner: ClassNode, modifiers: Int): MethodNode? {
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

    private fun metadataType(type: ClassNode): ClassNode? =
        if (type.redirect().isResolved || type.redirect().isPrimaryClassNode) {
            type
        } else {
            // Retain a distinct reference per erased snapshot while borrowing the class's hierarchy and generics.
            // Overload ranking reads only those, so the node comes from the class file: a reflective node would
            // read every annotation of the class and its members, and so initialise project enums.
            classpathService.loadClass(type.name)?.let(ClassFileClassNodes::of)?.plainNodeReference
        }

    private fun GdkExtensionMethod.toMethodMetadata(sourceParameterTypes: List<String>): MethodMetadata {
        val formattedParams = displayParameterTypes.mapIndexed { index, type ->
            "$type ${parameterNames.getOrNull(index) ?: "arg$index"}"
        }
        return MethodMetadata(
            signature = formatSignatureLine("$returnType $name", formattedParams),
            declaringClass = originClass,
            returnType = returnType,
            // The index fills `doc` with a label for completion; it is not documentation of the method.
            documentation = null,
            isExtension = true,
            documentationModel = null,
            methodName = name,
            parameterTypes = sourceParameterTypes,
            sourceClassName = qualifiedOriginClass,
        )
    }

    private fun ReflectedMethod.toMethodMetadata(): MethodMetadata {
        val formattedParams = displayParameters.mapIndexed { index, type ->
            "$type ${parameterNames.getOrNull(index) ?: "arg$index"}"
        }
        return MethodMetadata(
            signature = formatSignatureLine("$returnType $name", formattedParams),
            declaringClass = declaringClass,
            returnType = returnType,
            // The reflected `doc` is a label for completion, not documentation of the method.
            documentation = null,
            isExtension = false,
            documentationModel = null,
            methodName = name,
            parameterTypes = qualifiedParameters,
        )
    }
}

internal fun MethodNode.toHoverMetadata(): MethodCallMetadataResolver.MethodMetadata {
    val extension = this as? ExtensionMethodNode
    val declaration = extension?.extensionMethodNode ?: this
    val isInstanceExtension = extension != null && !extension.isStaticExtension
    // Public is the default in Groovy and reads as noise; every other modifier is part of the declaration.
    val declared = if (isInstanceExtension) modifiers and Modifier.STATIC.inv() else modifiers
    // On a method the volatile and transient bits are ACC_BRIDGE and ACC_VARARGS, which are not modifiers.
    val displayModifiers = declared and (Modifier.PUBLIC or METHOD_SYNTHETIC_FLAG_BITS).inv()
    val doc = DocExtractor.extractAttachedDocumentation(declaration).takeUnless { it.isEmpty() }
    return MethodCallMetadataResolver.MethodMetadata(
        signature = SignatureFormatter.formatMethod(
            this,
            HOVER_SIGNATURE_OPTIONS,
            displayModifiers = displayModifiers,
        ),
        declaringClass = declaration.declaringClass?.name ?: "unknown",
        returnType = returnType.name,
        documentation = doc?.let(DocumentationModelAdapter::renderSummaryText),
        isExtension = extension != null,
        documentationModel = doc,
        methodName = declaration.name,
        parameterTypes = declaration.parameters.map { it.type.name },
        targetMethodNode = declaration,
    )
}

private fun formatSignatureLine(prefix: String, formattedParams: List<String>): String {
    val singleLine = "$prefix(${formattedParams.joinToString(", ")})"
    if (singleLine.length <= HOVER_SIGNATURE_MAX_LINE_LENGTH || formattedParams.size <= 1) {
        return singleLine
    }
    return "$prefix(\n${formattedParams.joinToString(",\n") { "    $it" }}\n)"
}
