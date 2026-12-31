// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.inlayhints

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.compilation.ClassNameQuery
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.InlayHintsConfiguration
import com.github.albertocavalcante.gvy.gls.services.ReflectedMethod
import com.github.albertocavalcante.gvy.gls.services.reflectSafely
import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import com.github.albertocavalcante.gvy.semantics.TypeStringUtils
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.gvy.semantics.receiverOf
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Range
import java.net.URI
import kotlin.coroutines.cancellation.CancellationException

private val primitiveTypeAliases = mapOf(
    "boolean" to "Boolean",
    "byte" to "Byte",
    "short" to "Short",
    "char" to "Character",
    "int" to "Integer",
    "long" to "Long",
    "float" to "Float",
    "double" to "Double",
)

internal val javaLangTypeAliases = mapOf(
    "Object" to "java.lang.Object",
    "CharSequence" to "java.lang.CharSequence",
    "String" to "java.lang.String",
    "Number" to "java.lang.Number",
    "Boolean" to "java.lang.Boolean",
    "Byte" to "java.lang.Byte",
    "Short" to "java.lang.Short",
    "Character" to "java.lang.Character",
    "Integer" to "java.lang.Integer",
    "Long" to "java.lang.Long",
    "Float" to "java.lang.Float",
    "Double" to "java.lang.Double",
    "Void" to "java.lang.Void",
)

/**
 * Represents the outcome of resolving parameter names for a callable.
 */
internal sealed class ResolutionResult {
    /**
     * A single best match was found.
     *
     * @property parameterNames Parameter names in declaration order.
     */
    data class Match(val parameterNames: List<String>) : ResolutionResult()

    /**
     * No candidates matched the call site.
     */
    data object NotFound : ResolutionResult()

    /**
     * Multiple candidates matched with no clear winner.
     */
    data object Ambiguous : ResolutionResult()
}

/**
 * Minimal signature needed for overload matching and hint labels.
 */
internal data class CallableSignature(val parameterNames: List<String>, val parameterTypes: List<String>)

/**
 * Provides LSP Inlay Hints for Groovy source files.
 *
 * This provider delegates to specialized strategies for different hint types:
 * - [TypeInlayHintStrategy] for type hints on `def` variables
 * - [ParameterInlayHintStrategy] for parameter names on method/constructor calls
 *
 * @param compilationService The service providing AST models for source files.
 * @param semantics The semantic analysis entry point.
 * @param config The configuration settings for inlay hints.
 * @param strategies The list of strategies to use (defaults to all available strategies).
 */
class InlayHintsProvider(
    private val compilationService: GroovyCompilationService,
    private val semantics: GroovySemantics,
    private val config: InlayHintsConfiguration = InlayHintsConfiguration(),
    private val strategies: List<InlayHintStrategy> = listOf(
        TypeInlayHintStrategy(),
        ParameterInlayHintStrategy(),
    ),
) {
    private val logger = KotlinLogging.logger {}

    /**
     * Provides a list of inlay hints for the given document and range.
     *
     * @param params The inlay hint parameters containing the document URI and range.
     * @return A list of [InlayHint] objects for the specified range.
     */
    fun provideInlayHints(params: InlayHintParams): List<InlayHint> {
        val uri = URI.create(params.textDocument.uri)
        val astModel = compilationService.getAstModel(uri)

        if (astModel == null) {
            logger.debug { "No AST model available for $uri" }
            return emptyList()
        }
        val symbolTable = compilationService.getSymbolTable(uri)
        val moduleNode = compilationService.getAst(uri) as? ModuleNode
        val sourceText = compilationService.getCompiledSnapshot(uri)?.sourceText?.takeIf { it.isNotEmpty() }
            ?: compilationService.documents.get(uri)?.takeIf { it.isNotEmpty() }
        val hints = mutableListOf<InlayHint>()
        val context = HintContext(
            astModel = astModel,
            moduleNode = moduleNode,
            symbolTable = symbolTable,
            workspaceSymbols = emptyList(),
            compilationService = compilationService,
            semantics = semantics,
            config = config,
            logger = logger,
            workspaceClassLookup = if (config.parameterHints) {
                { simpleName ->
                    compilationService.symbolIndexingService
                        .findClasses(ClassNameQuery.Exact(simpleName))
                        .filter { it.uri != uri }
                }
            } else {
                null
            },
            sourceText = sourceText,
        )

        // Traverse only nodes whose 1-based Groovy line span overlaps the requested viewport range.
        val startLine = (params.range.start.line + 1).coerceAtLeast(1)
        val endLine = if (params.range.end.line == Int.MAX_VALUE) Int.MAX_VALUE else params.range.end.line + 1
        astModel.getNodesInLineRange(uri, startLine, endLine).forEach { node ->
            processNode(node, params.range, context, hints)
        }

        logger.debug { "Returning ${hints.size} inlay hints for ${params.textDocument.uri}" }
        return hints
    }

    private fun processNode(node: ASTNode, range: Range, context: HintContext, hints: MutableList<InlayHint>) {
        // Filter nodes outside the requested range (1-indexed to 0-indexed conversion)
        val nodeLine = node.lineNumber - 1
        if (nodeLine < range.start.line || nodeLine > range.end.line) {
            return
        }

        // Delegate to strategies
        strategies.forEach { strategy ->
            if (strategy.canHandle(node, context)) {
                hints.addAll(strategy.generateHints(node, context))
            }
        }
    }
}

// TODO(#651): Consolidate InlayHintsCandidates and InlayHintsTypes into single helper.
//   See: https://github.com/albertocavalcante/gvy/issues/651
@Suppress("TooManyFunctions") // Internal helper object
internal object InlayHintsCandidates {
    fun resolveFromCandidates(
        argumentTypes: List<String?>,
        compilationService: GroovyCompilationService,
        vararg providers: () -> List<CallableSignature>,
    ): ResolutionResult {
        providers.forEach { provider ->
            when (val result = InlayHintsTypes.selectBestCandidate(provider(), argumentTypes, compilationService)) {
                is ResolutionResult.Match -> return result
                ResolutionResult.Ambiguous -> return result
                ResolutionResult.NotFound -> Unit
            }
        }
        return ResolutionResult.NotFound
    }

    fun receiverFor(call: MethodCallExpression, context: HintContext): Receiver {
        val receiver = receiverOf(call, context.astModel::getParent) { target -> inferReceiver(target, call, context) }
        if (receiver !is Receiver.Unknown || call.isSpreadSafe) return receiver
        return qualifiedClass(call.objectExpression, context) ?: receiver
    }

    /** An unresolved package-qualified class can parse as a property chain in a closed-file workspace. */
    private fun qualifiedClass(target: Expression, context: HintContext): Receiver.Resolved? {
        if (target !is PropertyExpression || !target.hasUnboundRoot(context)) return null
        val name = QualifiedClassName(target.text)
        return Receiver.Resolved(name, isStatic = true).takeIf { context.sourceMethods.hasUniqueClass(name) }
    }

    private fun PropertyExpression.hasUnboundRoot(context: HintContext): Boolean {
        var current: Expression = this
        while (current is PropertyExpression) {
            if (current.isSafe || current.isSpreadSafe || current.propertyAsString == null) return false
            current = current.objectExpression
        }
        return current is VariableExpression && current.accessedVariable is DynamicVariable &&
            !context.localAssignments.hasDynamicWrite(current.name)
    }

    private fun inferReceiver(target: Expression, call: MethodCallExpression, context: HintContext): SemanticType {
        val declaration = (target as? VariableExpression)?.accessedVariable as? VariableExpression
        // Native inference can retain the initializer even after a later assignment (#1374).
        if (declaration != null) context.localAssignments.typeAfterWrite(declaration, call)?.let { return it }

        val type = inferWithInitializer(target, context)
        if (type !is SemanticType.Known) return type
        return when {
            TypeStringUtils.isDynamicType(type.fqn) || type.fqn == "java.lang.Class" ->
                SemanticType.Unknown("No concrete receiver")
            '.' in type.fqn -> type
            else -> qualify(type, target, declaration, context)
        }
    }

    private fun inferWithInitializer(target: Expression, context: HintContext): SemanticType {
        val inferred = resolveSafely(target, context)
        if (target !is VariableExpression || inferred !is SemanticType.Known) return inferred
        if (inferred.fqn != "java.lang.Object" && inferred.fqn != "java.lang.Class") return inferred
        val variable = context.symbolTable?.resolveSymbol(target, context.astModel)
        return variable?.initialExpression?.let { resolveSafely(it, context) } ?: inferred
    }

    // An unresolved workspace class may only have a simple name. Prefer the source spelling or import.
    private fun qualify(
        type: SemanticType.Known,
        target: Expression,
        declaration: VariableExpression?,
        context: HintContext,
    ): SemanticType.Known {
        val constructed = target as? ConstructorCallExpression
            ?: declaration?.let { context.astModel.getParent(it) as? DeclarationExpression }
                ?.rightExpression as? ConstructorCallExpression
        val written = constructed?.type?.name?.takeIf { it.endsWith(".${type.fqn}") }
        val imported = context.moduleNode?.imports.orEmpty().firstOrNull { it.alias == type.fqn }?.className
        return type.copy(fqn = written ?: imported ?: type.fqn)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun resolveSafely(expression: Expression, context: HintContext): SemanticType = try {
        context.moduleNode?.let { context.semantics.resolveType(expression, it) }
            ?: SemanticType.Unknown("No module context available")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        context.logger.debug(e) { "Type resolution failed for receiver" }
        SemanticType.Unknown("Receiver inference failed")
    }

    fun resolveArgumentTypes(
        arguments: List<Expression>,
        semantics: GroovySemantics,
        moduleNode: ModuleNode?,
    ): List<String?> = arguments.map { arg ->
        runCatching {
            val semanticType = moduleNode?.let { semantics.resolveType(arg, it) }
                ?: SemanticType.Unknown("No module context available")
            SemanticTypeFormatter.format(semanticType)
        }.getOrNull()
    }

    fun findClasspathMethodCandidates(
        methodName: String,
        argCount: Int,
        receiverType: QualifiedClassName,
        isStaticCall: Boolean,
        compilationService: GroovyCompilationService,
    ): List<CallableSignature> {
        val normalizedReceiverType = receiverType.value

        // Guard: Skip classpath lookup for invalid type names (e.g., "unresolved variable: binding")
        if (!TypeStringUtils.isValidClasspathTypeName(normalizedReceiverType)) {
            return emptyList()
        }

        // Expand simple names (e.g., "String" -> "java.lang.String") for Class.forName()
        val lookupType = expandToFqn(normalizedReceiverType) ?: return emptyList()

        // TODO(#581): Resolve synthetic parameter names via JDK source indexing for deterministic hints.
        //   See: https://github.com/albertocavalcante/gvy/issues/581
        return compilationService.classpathService.getMethods(lookupType.value)
            .filter { it.name == methodName && it.parameters.size == argCount }
            .filter { !isStaticCall || it.isStatic }
            .map { InlayHintsTypes.toSignature(it) }
    }

    fun findGdkMethodCandidates(
        methodName: String,
        argCount: Int,
        receiverType: QualifiedClassName,
        compilationService: GroovyCompilationService,
    ): List<CallableSignature> {
        val normalizedType = receiverType.value

        return compilationService.gdkProvider.getMethodsForType(normalizedType)
            .filter { it.name == methodName && it.parameterTypes.size == argCount }
            .map {
                CallableSignature(
                    parameterNames = it.parameterNames,
                    parameterTypes = it.parameterTypes.map(TypeStringUtils::normalizeTypeName),
                )
            }
    }

    fun findConstructorCandidatesInAst(
        astModel: GroovyAstModel,
        typeName: String,
        argCount: Int,
    ): List<CallableSignature> {
        val normalizedType = TypeStringUtils.normalizeTypeName(typeName)
        val simpleName = normalizedType.substringAfterLast('.')
        val classNodes = astModel.getAllClassNodes()
        val matchingClasses = classNodes.filter {
            it.name == normalizedType || it.nameWithoutPackage == simpleName
        }

        return matchingClasses.flatMap { classNode ->
            classNode.declaredConstructors
                .filter { it.parameters.size == argCount }
                .map { InlayHintsTypes.toSignature(it.parameters.asList()) }
        }
    }

    /** Classes come from the class-name lookup (#1312), in the same file order as the full scan was. */
    fun findWorkspaceConstructorCandidates(
        typeName: String,
        argCount: Int,
        context: HintContext,
    ): List<CallableSignature> {
        val normalizedType = TypeStringUtils.normalizeTypeName(typeName)
        val simpleName = normalizedType.substringAfterLast('.')
        // The exact class wins over same-named classes in other packages (#1374).
        val sameName = context.compilationService.symbolIndexingService.findClasses(ClassNameQuery.Exact(simpleName))
        val exact = if (context.namesExactly(normalizedType)) {
            sameName.filter { it.fullyQualifiedName == normalizedType }
        } else {
            emptyList()
        }
        return exact.ifEmpty { sameName }
            .asSequence()
            .flatMap { classSymbol ->
                classSymbol.node.declaredConstructors
                    .filter { it.parameters.size == argCount }
                    .map { InlayHintsTypes.toSignature(it.parameters.asList()) }
            }
            .toList()
    }

    @Suppress("ReturnCount") // Multiple validation checks require early returns
    fun findClasspathConstructorCandidates(
        typeName: String,
        argCount: Int,
        compilationService: GroovyCompilationService,
    ): List<CallableSignature> {
        val normalizedType = TypeStringUtils.normalizeTypeName(typeName)

        // Guard: Skip classpath lookup for invalid type names
        if (!TypeStringUtils.isValidClasspathTypeName(normalizedType)) {
            return emptyList()
        }

        // Expand simple names (e.g., "String" -> "java.lang.String") for Class.forName()
        val lookupType = expandToFqn(normalizedType) ?: return emptyList()

        val clazz = compilationService.classpathService.loadClass(lookupType.value) ?: return emptyList()
        return classpathConstructorSignatures(clazz, argCount)
    }

    /** Constructor signatures of [clazz] taking [argCount] arguments; none when reflection cannot complete. */
    fun classpathConstructorSignatures(clazz: Class<*>, argCount: Int): List<CallableSignature> =
        reflectSafely({ "constructors of ${clazz.name}" }, emptyList()) {
            clazz.constructors
                .filter { it.parameterCount == argCount }
                .map { constructor ->
                    val types = constructor.parameterTypes.map { it.name }
                    val names = constructor.parameters.map { it.name }
                    InlayHintsTypes.toSignature(types, names)
                }
        }

    /**
     * Expand a simple class name to its fully qualified name for classpath lookup.
     * Returns the FQN if the type already contains a package, expands java.lang aliases,
     * or returns null if the simple name cannot be resolved.
     */
    fun expandToFqn(typeName: String): QualifiedClassName? = if ('.' in typeName) {
        QualifiedClassName(typeName)
    } else {
        javaLangTypeAliases[typeName]?.let(::QualifiedClassName)
    }
}

internal object InlayHintsTypes {
    fun selectBestCandidate(
        candidates: List<CallableSignature>,
        argumentTypes: List<String?>,
        compilationService: GroovyCompilationService,
    ): ResolutionResult {
        if (candidates.isEmpty()) return ResolutionResult.NotFound

        val hasTypeInfo = argumentTypes.any { !isUnknownType(it) }
        if (!hasTypeInfo) {
            return if (candidates.size == 1) {
                ResolutionResult.Match(candidates.first().parameterNames)
            } else {
                ResolutionResult.Ambiguous
            }
        }

        val scored = candidates.mapNotNull { candidate ->
            val score = scoreCandidate(candidate, argumentTypes, compilationService)
            if (score < 0) null else candidate to score
        }
        if (scored.isEmpty()) return ResolutionResult.Ambiguous

        val maxScore = scored.maxOf { it.second }
        val best = scored.filter { it.second == maxScore }.map { it.first }
        val winner = best.singleOrNull { candidate ->
            best.all { it === candidate || moreSpecific(candidate, it, argumentTypes, compilationService) }
        }
        return winner?.let { ResolutionResult.Match(it.parameterNames) } ?: ResolutionResult.Ambiguous
    }

    /** A tie requires a strict subtype at a known argument and no weaker parameter elsewhere. */
    private fun moreSpecific(
        candidate: CallableSignature,
        other: CallableSignature,
        argumentTypes: List<String?>,
        compilationService: GroovyCompilationService,
    ): Boolean {
        var strict = false
        for (index in argumentTypes.indices) {
            val left = candidate.parameterTypes.getOrNull(index)
            val right = other.parameterTypes.getOrNull(index)
            if (left == right) continue
            if (left == null || right == null || isUnknownType(argumentTypes[index])) return false
            val subtype = resolveClass(left, compilationService)
            val supertype = resolveClass(right, compilationService)
            if (subtype == null || supertype == null || !supertype.isAssignableFrom(subtype)) return false
            if (subtype != supertype) strict = true
        }
        return strict
    }

    private fun scoreCandidate(
        candidate: CallableSignature,
        argumentTypes: List<String?>,
        compilationService: GroovyCompilationService,
    ): Int {
        var score = 0
        argumentTypes.forEachIndexed { index, argType ->
            // Skip null or unknown types
            val nonNullArgType = argType?.takeUnless { isUnknownType(it) } ?: return@forEachIndexed
            val paramType = candidate.parameterTypes.getOrNull(index) ?: return -1
            val matchScore = matchScore(paramType, nonNullArgType, compilationService)
            if (matchScore < 0) {
                return -1
            }
            score += matchScore
        }
        return score
    }

    private fun matchScore(
        parameterType: String,
        argumentType: String,
        compilationService: GroovyCompilationService,
    ): Int {
        val normalizedParam = TypeStringUtils.normalizeTypeName(parameterType)
        val normalizedArg = TypeStringUtils.normalizeTypeName(argumentType)
        val paramKey = normalizePrimitiveAlias(normalizedParam)
        val argKey = normalizePrimitiveAlias(normalizedArg)

        return when {
            isDynamicType(normalizedParam) -> 1
            paramKey == argKey -> 2
            else -> {
                val paramClass = resolveClass(normalizedParam, compilationService)
                val argClass = resolveClass(normalizedArg, compilationService)
                if (paramClass != null && argClass != null && paramClass.isAssignableFrom(argClass)) 1 else -1
            }
        }
    }

    private fun normalizePrimitiveAlias(typeName: String): String {
        val simple = typeName.substringAfterLast('.')
        return primitiveTypeAliases[simple] ?: simple
    }

    private fun resolveClass(typeName: String, compilationService: GroovyCompilationService): Class<*>? {
        val normalized = TypeStringUtils.normalizeTypeName(typeName)
        val aliased = primitiveTypeAliases[normalized] ?: normalized
        val lookupName = InlayHintsCandidates.expandToFqn(aliased) ?: return null
        return compilationService.classpathService.loadClass(lookupName.value)
    }

    private fun isUnknownType(typeName: String?): Boolean = TypeStringUtils.isUnknownType(typeName)

    fun isDynamicType(typeName: String): Boolean = TypeStringUtils.isDynamicType(typeName)

    fun toSignature(parameters: Iterable<Parameter>): CallableSignature = CallableSignature(
        parameterNames = parameters.map { it.name },
        parameterTypes = parameters.map { it.type.name },
    )

    fun toSignature(method: ReflectedMethod): CallableSignature = toSignature(method.parameters, method.parameterNames)

    fun toSignature(parameterTypes: List<String>, parameterNames: List<String>): CallableSignature {
        val normalizedNames = normalizeParameterNames(parameterNames, parameterTypes.size)
        return CallableSignature(
            parameterNames = normalizedNames,
            parameterTypes = parameterTypes.map(TypeStringUtils::normalizeTypeName),
        )
    }

    private fun normalizeParameterNames(names: List<String>, size: Int): List<String> {
        if (names.size == size) {
            return names.mapIndexed { index, name -> name.ifBlank { "arg$index" } }
        }
        return List(size) { index -> "arg$index" }
    }
}
