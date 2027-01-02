// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderClassNode
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderFieldNode
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderMethodNode
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderParameter
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderPropertyNode
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderBinaryExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderClosureExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderConstantExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderDeclarationExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderGStringExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderPropertyExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderVariableExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderAnnotationNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderImportNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderPackageNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.renderConstructorCallExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.renderMethodCallExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.injected.DocLinkReference
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.DeclarationLookupDescriptor
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.gls.sources.SourceDocMemberKind
import com.github.albertocavalcante.gvy.semantics.native.ClosureHoverContext
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.gvy.semantics.native.OperatorHoverContext
import com.github.albertocavalcante.gvy.semantics.native.analyzeAnnotationDefinition
import com.github.albertocavalcante.gvy.semantics.native.analyzeAnnotationUsage
import com.github.albertocavalcante.gvy.semantics.native.analyzeBinaryOperator
import com.github.albertocavalcante.gvy.semantics.native.analyzeClosure
import com.github.albertocavalcante.gvy.semantics.native.analyzeClosureSpecialVariable
import com.github.albertocavalcante.gvy.semantics.native.analyzeStarImportUsage
import com.github.albertocavalcante.gvy.semantics.native.detectCompositeTraitExpression
import com.github.albertocavalcante.gvy.semantics.native.findOperatorHoverAt
import com.github.albertocavalcante.gvy.semantics.native.inferClosureParameterType
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.PackageNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.Range
import java.lang.reflect.Modifier

/**
 * Service to generate compiler-free [HoverModel] cards for AST nodes using [GroovySemantics].
 * Delegates rendering to specialized renderer objects for different node types.
 */
class HoverContentGenerator(
    internal val semantics: GroovySemantics,
    internal val methodCallMetadataResolver: MethodCallMetadataResolver? = null,
) {

    /**
     * Generates a structured [HoverModel] for an AST node, or null when no hover card should be shown.
     */
    fun generateHoverModel(
        node: ASTNode,
        moduleNode: ModuleNode? = null,
        model: GroovyAstModel? = null,
        sourceText: String? = null,
    ): HoverModel? {
        val displayNode = if (node is StaticMethodCallExpression) node.asClassCall() else node
        return when {
            displayNode.isDeclarationNode() -> renderDeclarationNode(displayNode, moduleNode, model)
            displayNode.isExpressionNode() -> renderExpressionNode(displayNode, moduleNode, model, sourceText)
            displayNode.isMetadataNode() -> renderMetadataNode(displayNode, moduleNode, sourceText)
            else -> detectCompositeTraitExpression(
                node = displayNode,
                resolveReceiverClass = { expr ->
                    resolveBaseReceiverClassForTrait(
                        expr,
                        moduleNode,
                        semantics,
                        methodCallMetadataResolver?.let { it::loadClassFileNode },
                    )
                },
            ) { expr ->
                resolveBaseExprTypeForTrait(expr, moduleNode, semantics)
            }?.let { ExpressionNodeRenderer.renderCompositeTraitCard(it) } ?: defaultRender(displayNode)
        }
    }

    // Groovy rewrites some unqualified calls into static calls. Use the proven owner and existing
    // arguments for the same overload selection as Owner.method(), leaving the document AST intact.
    private fun StaticMethodCallExpression.asClassCall(): MethodCallExpression =
        MethodCallExpression(ClassExpression(ownerType), method, arguments).also {
            it.isImplicitThis = false
            it.copyNodeMetaData(this)
        }

    private fun renderDeclarationNode(node: ASTNode, moduleNode: ModuleNode?, model: GroovyAstModel?): HoverModel? =
        when (node) {
            is MethodNode -> renderMethodNode(node)
            is ClassNode -> {
                val meta = if (node.isAnnotationDefinition) {
                    analyzeAnnotationDefinition(node, decompiledClassLoader())
                } else {
                    null
                }
                renderClassNode(node, meta)
            }
            is FieldNode -> renderFieldNode(node, methodCallMetadataResolver?.let { it::loadBinaryClass })
            is PropertyNode -> renderPropertyNode(node, methodCallMetadataResolver?.let { it::loadBinaryClass })
            is Parameter -> {
                val inferred = if (node.isDynamicTyped && moduleNode != null) {
                    inferClosureParameterType(node, closureHoverContext(moduleNode, model))
                } else {
                    null
                }
                renderParameter(node, inferred)
            }
            else -> defaultRender(node)
        }

    private fun renderExpressionNode(
        node: ASTNode,
        moduleNode: ModuleNode?,
        model: GroovyAstModel?,
        sourceText: String?,
    ): HoverModel? {
        val binaryLoader = methodCallMetadataResolver?.let { it::loadClassFileNode }
        return when (node) {
            is ClassExpression -> renderClassExpression(node)
            is VariableExpression -> renderVariableHover(node, moduleNode, model, binaryLoader)
            is DeclarationExpression -> renderDeclarationExpression(node, moduleNode, semantics, binaryLoader)
            is MethodCallExpression ->
                renderMethodCallExpression(node, moduleNode, methodCallMetadataResolver, model, semantics)
            is ConstructorCallExpression -> renderConstructorCallExpression(node, model, binaryLoader)
            is PropertyExpression -> renderPropertyExpression(node, moduleNode, semantics, model)
            is BinaryExpression -> renderBinaryHover(node, moduleNode)
            is ClosureExpression -> renderClosureHover(node, moduleNode, model)
            is ListExpression, is MapExpression -> null
            is ConstantExpression -> renderConstantExpression(node, model, sourceText)
            is GStringExpression -> renderGStringExpression(node, model)
            else -> defaultRender(node)
        }
    }

    private fun renderClassExpression(node: ClassExpression): HoverModel =
        if (ClassHelper.isPrimitiveType(node.type) || node.type == ClassHelper.VOID_TYPE) {
            HoverModel(
                kind = HoverSymbolKind.PRIMITIVE_TYPE,
                provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("primitive", BadgeTone.TYPE_ACCENT))),
                signature = SignatureBlock(code = node.type.name),
            )
        } else {
            val target = node.type.redirect()
            val meta = if (target.isAnnotationDefinition) {
                analyzeAnnotationDefinition(target, decompiledClassLoader())
            } else {
                null
            }
            renderClassNode(target, meta)
        }

    private fun renderMetadataNode(node: ASTNode, moduleNode: ModuleNode?, sourceText: String?): HoverModel? =
        when (node) {
            is ImportNode -> {
                val starUsage = if (node.isStar) {
                    analyzeStarImportUsage(
                        importNode = node,
                        moduleNode = moduleNode,
                        sourceText = sourceText,
                        loadClassFileNode = methodCallMetadataResolver?.let { it::loadClassFileNode },
                    )
                } else {
                    null
                }
                renderImportNode(node, starUsage)
            }
            is PackageNode -> renderPackageNode(node)
            is AnnotationNode -> renderAnnotationNode(
                node,
                analyzeAnnotationUsage(node, decompiledClassLoader(), moduleNode),
            )
            else -> defaultRender(node)
        }

    private fun defaultRender(node: ASTNode): HoverModel? {
        val preview = node.text
        if (preview.isBlank() || preview.startsWith("<not implemented yet")) {
            return null
        }
        return HoverModel(
            kind = HoverSymbolKind.EXPRESSION_FALLBACK,
            signature = SignatureBlock(code = preview.take(MAX_EXPRESSION_PREVIEW_LENGTH)),
        )
    }

    /**
     * Resolves method metadata (including source [MethodNode] or binary member info) for a method call expression.
     */
    internal fun resolveMethodCallTarget(
        node: ASTNode,
        moduleNode: ModuleNode?,
        model: GroovyAstModel?,
    ): MethodCallMetadataResolver.MethodMetadata? {
        val call = when (node) {
            is MethodCallExpression -> node
            is StaticMethodCallExpression -> node.asClassCall()
            else -> return null
        }
        val directTarget = call.methodTarget ?: call.getNodeMetaData<Any>("targetMethod") as? MethodNode
        return directTarget?.toHoverMetadata() ?: methodCallMetadataResolver?.resolveMethodCall(call, moduleNode, model)
    }

    /**
     * Resolves a parameter declaration or parameter usage back to `(parameterName, enclosingMethod)`.
     */
    internal fun resolveParameterOwner(
        node: ASTNode,
        moduleNode: ModuleNode?,
        model: GroovyAstModel?,
    ): Pair<String, MethodNode>? {
        val parameter = when (node) {
            is Parameter -> node
            is VariableExpression -> node.accessedVariable as? Parameter
            else -> null
        } ?: return null
        val enclosing = findEnclosingMethodForParameter(parameter, moduleNode, model) ?: return null
        return parameter.name to enclosing
    }

    /**
     * Extracts a compiler-free source-JAR lookup target for binary types, methods, constructors, fields,
     * enum constants, or annotation members.
     */
    @Suppress("CyclomaticComplexMethod")
    internal fun resolveSourceDocTarget(
        node: ASTNode,
        described: ASTNode,
        moduleNode: ModuleNode?,
        model: GroovyAstModel?,
    ): SourceDocTarget? = when {
        described is ClassNode -> SourceDocTarget(described.redirect().name, SourceDocMemberKind.TYPE)
        described is ClassExpression -> SourceDocTarget(described.type.redirect().name, SourceDocMemberKind.TYPE)
        described is AnnotationNode -> SourceDocTarget(described.classNode.redirect().name, SourceDocMemberKind.TYPE)
        described is ImportNode -> importSourceDocTarget(described)
        described is MethodNode -> methodNodeSourceDocTarget(described)
        described is FieldNode -> {
            val owner = (described.declaringClass ?: described.owner)?.redirect()?.name
            owner?.let { SourceDocTarget(it, SourceDocMemberKind.FIELD, memberName = described.name) }
        }
        described is PropertyNode -> described.declaringClass?.redirect()?.name?.let {
            SourceDocTarget(it, SourceDocMemberKind.FIELD, memberName = described.name)
        }
        node is ConstructorCallExpression -> {
            MethodCallDisplayFormatter.constructorCallTarget(node, model)?.let { (constructed, arity) ->
                SourceDocTarget(constructed.name, SourceDocMemberKind.CONSTRUCTOR, arity = arity)
            }
        }
        node is MethodCallExpression || node is StaticMethodCallExpression -> {
            val metadata = resolveMethodCallTarget(node, moduleNode, model)
            val methodName = metadata?.methodName
            val owner = (metadata?.sourceClassName ?: metadata?.declaringClass)
                ?.takeUnless { it.isBlank() || it == "unknown" }
            if (owner != null && methodName != null) {
                SourceDocTarget(
                    className = owner,
                    kind = SourceDocMemberKind.METHOD,
                    memberName = methodName,
                    arity = metadata.parameterTypes?.size,
                    parameterTypes = metadata.parameterTypes,
                )
            } else {
                null
            }
        }
        else -> null
    }

    /**
     * Returns declaration identity metadata for locating a declaration whose line shifted in an open buffer.
     */
    internal fun declarationLookupDescriptor(declaration: ASTNode): DeclarationLookupDescriptor? = when (declaration) {
        is ClassNode -> DeclarationLookupDescriptor(
            simpleName = declaration.nameWithoutPackage.substringAfterLast('$'),
            isType = true,
            isMethod = false,
            enclosingClassName = declaration.outerClass?.redirect()?.name,
        )
        is MethodNode -> DeclarationLookupDescriptor(
            simpleName = declaration.name,
            isType = false,
            isMethod = true,
            parameterCount = declaration.parameters.size,
            parameterTypes = declaration.parameters.map { param -> param.type.redirect().name },
            enclosingClassName = declaration.declaringClass?.redirect()?.takeUnless { it.isScript }?.name,
        )
        is FieldNode -> DeclarationLookupDescriptor(
            simpleName = declaration.name,
            isType = false,
            isMethod = false,
            enclosingClassName = (declaration.declaringClass ?: declaration.owner)
                ?.redirect()?.takeUnless { it.isScript }?.name,
        )
        is PropertyNode -> DeclarationLookupDescriptor(
            simpleName = declaration.name,
            isType = false,
            isMethod = false,
            enclosingClassName = declaration.declaringClass?.redirect()?.takeUnless { it.isScript }?.name,
        )
        else -> null
    }

    private fun findEnclosingMethodForParameter(
        parameter: Parameter,
        moduleNode: ModuleNode?,
        model: GroovyAstModel?,
    ): MethodNode? {
        generateSequence(model?.getParent(parameter)) { model?.getParent(it) }
            .filterIsInstance<MethodNode>()
            .firstOrNull { method -> method.parameters.any { it === parameter } }
            ?.let { return it }

        moduleNode?.methods?.firstOrNull { method -> method.parameters.any { it === parameter } }?.let { return it }
        return moduleNode?.classes?.asSequence()
            ?.flatMap { cls -> cls.methods.asSequence() + cls.declaredConstructors.asSequence() }
            ?.firstOrNull { method -> method.parameters.any { it === parameter } }
    }

    private fun importSourceDocTarget(node: ImportNode): SourceDocTarget? {
        val className = node.type?.redirect()?.name ?: node.className ?: return null
        if (node.isStatic && !node.isStar && !node.fieldName.isNullOrBlank()) {
            val member = node.fieldName
            val hasField = node.type?.redirect()?.getDeclaredField(member) != null
            val kind = if (hasField) SourceDocMemberKind.FIELD else SourceDocMemberKind.METHOD
            return SourceDocTarget(className, kind, memberName = member)
        }
        return SourceDocTarget(className, SourceDocMemberKind.TYPE)
    }

    private fun methodNodeSourceDocTarget(node: MethodNode): SourceDocTarget? {
        val owner = node.declaringClass?.redirect() ?: return null
        val paramTypes = node.parameters.map { it.type.name }
        return when {
            isConstructorDeclaration(node) -> SourceDocTarget(
                className = owner.name,
                kind = SourceDocMemberKind.CONSTRUCTOR,
                arity = paramTypes.size,
                parameterTypes = paramTypes,
            )
            owner.isAnnotationDefinition -> SourceDocTarget(
                className = owner.name,
                kind = SourceDocMemberKind.ANNOTATION_MEMBER,
                memberName = node.name,
            )
            else -> SourceDocTarget(
                className = owner.name,
                kind = SourceDocMemberKind.METHOD,
                memberName = node.name,
                arity = paramTypes.size,
                parameterTypes = paramTypes,
            )
        }
    }

    // Node Classification Helpers
    private fun ASTNode.isDeclarationNode(): Boolean = this is MethodNode || this is ClassNode ||
        this is FieldNode || this is PropertyNode || this is Parameter

    private fun ASTNode.isExpressionNode(): Boolean = when (this) {
        is VariableExpression,
        is MethodCallExpression,
        is ConstructorCallExpression,
        is PropertyExpression,
        is BinaryExpression,
        is DeclarationExpression,
        is ClosureExpression,
        is ListExpression,
        is MapExpression,
        is ConstantExpression,
        is GStringExpression,
        is ClassExpression,
        -> true
        else -> false
    }

    private fun ASTNode.isMetadataNode(): Boolean = this is ImportNode || this is PackageNode || this is AnnotationNode

    private companion object {
        const val MAX_EXPRESSION_PREVIEW_LENGTH = 240
    }
}

internal data class SourceDocTarget(
    val className: String,
    val kind: SourceDocMemberKind,
    val memberName: String? = null,
    val arity: Int? = null,
    val parameterTypes: List<String>? = null,
)

/**
 * Outcome of resolving a fully-qualified class name outside the current [ModuleNode].
 *
 * Distinguishing [Ambiguous] from [NotFound] lets unqualified `{@link}` lookups stop immediately
 * instead of silently falling through to later star/default imports when multiple declarations conflict.
 */
internal sealed interface DocLinkClassLookupResult {
    data class Found(val classNode: ClassNode) : DocLinkClassLookupResult
    data object Ambiguous : DocLinkClassLookupResult
    data object NotFound : DocLinkClassLookupResult
}

/**
 * Resolves parsed `{@link}` / `{@linkplain}` references to workspace AST declarations or classpath [ClassNode]s.
 */
internal object DocLinkTargetResolver {
    private val DEFAULT_PACKAGES = listOf("java.lang", "java.util", "java.io", "java.net", "groovy.lang", "groovy.util")
    private val DEFAULT_CLASS_IMPORTS = mapOf(
        "BigDecimal" to "java.math.BigDecimal",
        "BigInteger" to "java.math.BigInteger",
    )
    private val PRIMITIVE_TYPES = setOf("boolean", "byte", "short", "char", "int", "long", "float", "double")

    private class ResolutionScope(
        val module: ModuleNode?,
        val enclosingClass: ClassNode?,
        val lookupExternalClass: suspend (String) -> DocLinkClassLookupResult,
    )

    suspend fun resolve(
        reference: DocLinkReference,
        module: ModuleNode?,
        lookupExternalClass: suspend (String) -> DocLinkClassLookupResult,
    ): ASTNode? {
        val enclosingClass = findEnclosingClass(module, reference.docCommentEndLine, reference.followingDeclarationLine)
        val scope = ResolutionScope(module, enclosingClass, lookupExternalClass)
        val targetClass = if (reference.qualifier == null) {
            enclosingClass
        } else {
            resolveClass(reference.qualifier, scope)
        } ?: return null

        val memberName = reference.member ?: return targetClass
        return resolveMember(targetClass, memberName, reference.parameterTypes, scope)
    }

    private fun findEnclosingClass(module: ModuleNode?, docCommentEndLine: Int, followingDeclLine: Int?): ClassNode? {
        val groovyLine = docCommentEndLine + 1
        val classes = module?.classes.orEmpty()
        val explicit = classes.filterNot { it.isScript }

        // Groovy 4 may record ClassNode.lineNumber on a preceding annotation line or on the `class` line itself.
        val attachedClass = followingDeclLine?.let { declLine ->
            explicit
                .filter { it.lineNumber in (groovyLine + 1)..(declLine + 1) }
                .minByOrNull { it.lineNumber }
        }
        val containing = explicit
            .filter { it.lineNumber in 1..groovyLine && it.lastLineNumber >= groovyLine }
            .minByOrNull { it.lastLineNumber - it.lineNumber }
        val scriptClass = classes.firstOrNull { it.isScript }
        val followingClass = explicit.filter { it.lineNumber >= groovyLine }.minByOrNull { it.lineNumber }
        // In scripts, a doc comment above a top-level script method targets the script class, not a later helper class.
        return attachedClass
            ?: containing
            ?: if (scriptClass != null && followingDeclLine != null) scriptClass else (followingClass ?: scriptClass)
    }

    private suspend fun resolveClass(qualifier: String, scope: ResolutionScope): ClassNode? {
        if ('.' in qualifier) {
            return findModuleClass(scope.module, qualifier) ?: resolveQualifiedOrNestedClass(qualifier, scope)
        }
        val lexical = findLexicalOrInheritedNestedClass(
            scope.module,
            scope.enclosingClass,
            qualifier,
            scope.lookupExternalClass,
        )
        return when (lexical) {
            is DocLinkClassLookupResult.Found -> lexical.classNode
            DocLinkClassLookupResult.Ambiguous -> null
            DocLinkClassLookupResult.NotFound -> findModuleClass(scope.module, qualifier)
                ?: resolveSimpleClassName(qualifier, scope)
        }
    }

    private fun findModuleClass(module: ModuleNode?, qualifier: String): ClassNode? {
        val explicit = module?.classes.orEmpty().filterNot { it.isScript }
        return explicit.firstOrNull { cls ->
            cls.name == qualifier ||
                cls.nameWithoutPackage == qualifier ||
                cls.nameWithoutPackage.replace('$', '.') == qualifier
        }
    }

    private suspend fun resolveSimpleClassName(simpleName: String, scope: ResolutionScope): ClassNode? {
        val module = scope.module
        val explicitImport = module?.imports.orEmpty().firstOrNull { imp ->
            val visibleName = imp.alias?.takeIf { it.isNotBlank() } ?: imp.className?.substringAfterLast('.')
            visibleName == simpleName
        }
        explicitImport?.className?.let { fqn ->
            return findModuleClass(module, fqn)
                ?: (scope.lookupExternalClass(fqn) as? DocLinkClassLookupResult.Found)?.classNode
        }
        val currentPkg = module?.packageName?.trimEnd('.').orEmpty()
        val candidateFqns = buildList {
            if (currentPkg.isEmpty()) add(simpleName) else add("$currentPkg.$simpleName")
            module?.starImports.orEmpty()
                .mapNotNull { it.packageName?.trimEnd('.')?.takeIf(String::isNotEmpty) }
                .forEach { add("$it.$simpleName") }
            DEFAULT_CLASS_IMPORTS[simpleName]?.let(::add)
            DEFAULT_PACKAGES.forEach { add("$it.$simpleName") }
        }
        return firstUnambiguousClass(candidateFqns, module, scope.lookupExternalClass)
    }

    private suspend fun resolveQualifiedOrNestedClass(qualifier: String, scope: ResolutionScope): ClassNode? {
        val direct = loadQualifiedOrInnerClass(qualifier, scope.lookupExternalClass)
        if (direct !is DocLinkClassLookupResult.NotFound) {
            return (direct as? DocLinkClassLookupResult.Found)?.classNode
        }
        // Resolve nested type references whose outer prefix is imported or in lexical scope (e.g. `Map.Entry`).
        var dot = qualifier.indexOf('.')
        while (dot > 0) {
            val outerPrefix = qualifier.substring(0, dot)
            val innerSuffix = qualifier.substring(dot + 1).replace('.', '$')
            val outerClass = resolveClass(outerPrefix, scope)
            val nested = outerClass?.let { outer ->
                firstUnambiguousClass(listOf("${outer.name}$$innerSuffix"), scope.module, scope.lookupExternalClass)
            }
            if (nested != null) return nested
            dot = qualifier.indexOf('.', dot + 1)
        }
        return null
    }

    private suspend fun loadQualifiedOrInnerClass(
        qualifier: String,
        lookupExternalClass: suspend (String) -> DocLinkClassLookupResult,
    ): DocLinkClassLookupResult {
        var candidate = qualifier
        var result = lookupExternalClass(candidate)
        while (result is DocLinkClassLookupResult.NotFound && '.' in candidate) {
            val lastDot = candidate.lastIndexOf('.')
            candidate = candidate.substring(0, lastDot) + '$' + candidate.substring(lastDot + 1)
            result = lookupExternalClass(candidate)
        }
        return result
    }

    private suspend fun resolveMember(
        owner: ClassNode,
        memberName: String,
        parameterTypes: List<String>?,
        scope: ResolutionScope,
    ): ASTNode? {
        val simpleOwner = owner.nameWithoutPackage.substringAfterLast('$')
        if (parameterTypes != null) {
            val resolvedTargets = parameterTypes.map { raw -> resolveParameterTypeTarget(raw, scope) }
            val candidates: List<MethodNode> = if (memberName == simpleOwner) {
                owner.declaredConstructors.orEmpty()
            } else {
                owner.getMethods(memberName).orEmpty()
            }
            val matching = candidates.filter { matchesParameterTypes(it.parameters, resolvedTargets) }
            return matching.firstOrNull { !it.isSynthetic } ?: matching.firstOrNull()
        }
        val declaredMethod = owner.getDeclaredMethods(memberName).orEmpty().firstOrNull { !it.isSynthetic }
        val inheritedMethod = owner.getMethods(memberName).orEmpty().firstOrNull { !it.isSynthetic }
        val constructor = if (memberName == simpleOwner) owner.declaredConstructors.orEmpty().firstOrNull() else null
        return declaredMethod
            ?: inheritedMethod
            ?: constructor
            ?: owner.getProperty(memberName)
            ?: owner.getField(memberName)
            ?: owner.getDeclaredField(memberName)
    }

    private suspend fun resolveParameterTypeTarget(rawType: String, scope: ResolutionScope): Pair<String, String?> {
        var base = rawType
        var dims = 0
        while (base.endsWith("[]")) {
            base = base.removeSuffix("[]")
            dims++
        }
        val arraySuffix = "[]".repeat(dims)
        val resolvedFqn = when {
            base in PRIMITIVE_TYPES -> "$base$arraySuffix"
            else -> resolveClass(base, scope)?.let { "${it.name}$arraySuffix" }
        }
        return rawType to resolvedFqn
    }

    private fun matchesParameterTypes(parameters: Array<Parameter>, targets: List<Pair<String, String?>>): Boolean {
        if (parameters.size != targets.size) return false
        return parameters.indices.all { idx ->
            val actual = normalizeAstType(parameters[idx].type)
            val (raw, resolvedFqn) = targets[idx]
            when {
                resolvedFqn != null -> actual == resolvedFqn
                '.' in raw -> actual == raw || actual.replace('$', '.') == raw
                else -> simpleErasedName(actual) == raw
            }
        }
    }

    private fun normalizeAstType(type: ClassNode): String {
        var current = type.redirect()
        var dims = 0
        while (current.isArray) {
            dims++
            current = current.componentType.redirect()
        }
        return current.name + "[]".repeat(dims)
    }

    private fun simpleErasedName(qualified: String): String {
        var base = qualified
        var dims = 0
        while (base.endsWith("[]")) {
            base = base.removeSuffix("[]")
            dims++
        }
        return base.substringAfterLast('.').substringAfterLast('$') + "[]".repeat(dims)
    }
}

private suspend fun firstUnambiguousClass(
    candidateFqns: List<String>,
    module: ModuleNode?,
    lookupExternalClass: suspend (String) -> DocLinkClassLookupResult,
): ClassNode? {
    val explicit = module?.classes.orEmpty().filterNot { it.isScript }
    for (fqn in candidateFqns) {
        val local = explicit.firstOrNull { cls ->
            cls.name == fqn || cls.nameWithoutPackage == fqn || cls.nameWithoutPackage.replace('$', '.') == fqn
        }
        if (local != null) return local
        val ext = lookupExternalClass(fqn)
        if (ext !is DocLinkClassLookupResult.NotFound) {
            return (ext as? DocLinkClassLookupResult.Found)?.classNode
        }
    }
    return null
}

/**
 * Resolves an unqualified type name within the enclosing lexical class scope chain
 * ([enclosingClass], its own and accessible inherited nested types, and its enclosing outer classes),
 * never matching unrelated nested classes declared under sibling classes in the same file.
 */
private suspend fun findLexicalOrInheritedNestedClass(
    module: ModuleNode?,
    enclosingClass: ClassNode?,
    simpleName: String,
    lookupExternalClass: suspend (String) -> DocLinkClassLookupResult,
): DocLinkClassLookupResult {
    val explicit = module?.classes.orEmpty().filterNot { it.isScript }
    var current = enclosingClass
    while (current != null) {
        if (current.nameWithoutPackage.substringAfterLast('$') == simpleName) {
            return DocLinkClassLookupResult.Found(current)
        }
        val nested = findNestedInHierarchy(current, explicit, simpleName, lookupExternalClass)
        if (nested !is DocLinkClassLookupResult.NotFound) return nested
        val outerName = current.name.takeIf { '$' in it }?.substringBeforeLast('$')
        current = current.outerClass ?: outerName?.let { name -> explicit.firstOrNull { it.name == name } }
    }
    return DocLinkClassLookupResult.NotFound
}

private suspend fun findNestedInHierarchy(
    start: ClassNode,
    explicitClasses: List<ClassNode>,
    simpleName: String,
    lookupExternalClass: suspend (String) -> DocLinkClassLookupResult,
): DocLinkClassLookupResult {
    val visited = HashSet<String>()
    val queue = ArrayDeque<Pair<ClassNode, Boolean>>()
    queue.addLast(start to false)
    while (queue.isNotEmpty()) {
        val (owner, isInherited) = queue.removeFirst()
        val resolvedOwner = resolveHierarchyOwner(owner, explicitClasses, lookupExternalClass)
        if (!visited.add(resolvedOwner.name)) continue
        val found = findDirectNestedMember(resolvedOwner, isInherited, explicitClasses, simpleName, lookupExternalClass)
        if (found !is DocLinkClassLookupResult.NotFound) return found
        enqueueSupertypes(resolvedOwner, queue)
    }
    return DocLinkClassLookupResult.NotFound
}

private suspend fun resolveHierarchyOwner(
    owner: ClassNode,
    explicitClasses: List<ClassNode>,
    lookupExternalClass: suspend (String) -> DocLinkClassLookupResult,
): ClassNode {
    explicitClasses.firstOrNull { it.name == owner.name }?.let { return it }
    val redirected = owner.redirect()
    if (redirected.isResolved) return redirected
    return (lookupExternalClass(redirected.name) as? DocLinkClassLookupResult.Found)?.classNode ?: redirected
}

private suspend fun findDirectNestedMember(
    owner: ClassNode,
    isInherited: Boolean,
    explicitClasses: List<ClassNode>,
    simpleName: String,
    lookupExternalClass: suspend (String) -> DocLinkClassLookupResult,
): DocLinkClassLookupResult {
    val nestedFqn = "${owner.name}$$simpleName"
    val localNested = explicitClasses.firstOrNull { it.name == nestedFqn }
        ?: owner.innerClasses.asSequence()
            .firstOrNull { it.nameWithoutPackage.substringAfterLast('$') == simpleName }
    if (localNested != null) {
        return if (!isInherited || !Modifier.isPrivate(localNested.modifiers)) {
            DocLinkClassLookupResult.Found(localNested)
        } else {
            DocLinkClassLookupResult.NotFound
        }
    }
    return when (val ext = lookupExternalClass(nestedFqn)) {
        is DocLinkClassLookupResult.Found -> if (!isInherited || !Modifier.isPrivate(ext.classNode.modifiers)) {
            ext
        } else {
            DocLinkClassLookupResult.NotFound
        }
        else -> ext
    }
}

private fun enqueueSupertypes(owner: ClassNode, queue: ArrayDeque<Pair<ClassNode, Boolean>>) {
    owner.superClass?.takeIf { it.name != "java.lang.Object" }?.let { queue.addLast(it to true) }
    owner.interfaces.orEmpty()
        .filter { it.name != "groovy.lang.GroovyObject" }
        .forEach { queue.addLast(it to true) }
}

private fun HoverContentGenerator.decompiledClassLoader(): (String) -> ClassNode? = { fqn ->
    methodCallMetadataResolver?.loadDecompiledClassNode(fqn) ?: ClassFileClassNodes.readDecompiled(fqn)
}

private fun HoverContentGenerator.closureHoverContext(
    moduleNode: ModuleNode,
    model: GroovyAstModel?,
): ClosureHoverContext {
    val resolver = methodCallMetadataResolver
    val targetLookup: ((MethodCallExpression) -> MethodNode?)? = if (resolver != null) {
        { call -> resolver.resolveDecompiledMethodTarget(call, moduleNode, model) }
    } else {
        null
    }
    return ClosureHoverContext(
        moduleNode = moduleNode,
        semantics = semantics,
        loadClassFileNode = decompiledClassLoader(),
        resolveCallTarget = targetLookup,
    )
}

private fun HoverContentGenerator.renderVariableHover(
    node: VariableExpression,
    moduleNode: ModuleNode?,
    model: GroovyAstModel?,
    binaryLoader: ((String) -> ClassNode?)?,
): HoverModel {
    val specialInfo = moduleNode?.let { analyzeClosureSpecialVariable(node, closureHoverContext(it, model)) }
    return renderVariableExpression(node, moduleNode, semantics, binaryLoader, specialInfo)
}

private fun HoverContentGenerator.renderBinaryHover(node: BinaryExpression, moduleNode: ModuleNode?): HoverModel =
    renderBinaryExpression(node, moduleNode?.let { analyzeBinaryOperator(node, operatorHoverContext(it)) })

private fun HoverContentGenerator.renderClosureHover(
    node: ClosureExpression,
    moduleNode: ModuleNode?,
    model: GroovyAstModel?,
): HoverModel = renderClosureExpression(node, moduleNode?.let { analyzeClosure(node, closureHoverContext(it, model)) })

private fun HoverContentGenerator.operatorHoverContext(moduleNode: ModuleNode): OperatorHoverContext =
    OperatorHoverContext(
        moduleNode = moduleNode,
        semantics = semantics,
        loadClassFileNode = decompiledClassLoader(),
    )

internal fun HoverContentGenerator.findOperatorHoverModel(
    moduleNode: ModuleNode,
    sourceText: String,
    cursorOffset: Int,
    cursorLine1Based: Int,
    toRange: (Int, Int) -> Range,
): HoverModel? {
    val hit = findOperatorHoverAt(
        context = operatorHoverContext(moduleNode),
        sourceText = sourceText,
        cursorOffset = cursorOffset,
        cursorLine1Based = cursorLine1Based,
    ) ?: return null
    val range = if (hit.startOffset >= 0 && hit.endOffset > hit.startOffset) {
        toRange(hit.startOffset, hit.endOffset)
    } else {
        null
    }
    return ExpressionNodeRenderer.renderOperatorHit(hit, range)
}
