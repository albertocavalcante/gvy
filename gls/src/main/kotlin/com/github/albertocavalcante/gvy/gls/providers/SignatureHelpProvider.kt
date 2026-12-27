// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.api.internal.ast.allInterfacesChecked
import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.containsPosition
import com.github.albertocavalcante.groovyparser.ast.safePosition
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.converters.toGroovyPosition
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.gvy.gls.services.GdkExtensionMethod
import com.github.albertocavalcante.gvy.gls.services.ReflectedMethod
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.gls.utils.runSuspendCatching
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayType
import com.github.albertocavalcante.gvy.semantics.receiverOf
import com.github.albertocavalcante.nativeapi.ParseResult
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.ParameterInformation
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureInformation
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import java.net.URI
import com.github.albertocavalcante.groovyparser.ast.types.Position as GroovyPosition

/** Regex pattern to match synthetic parameter names like arg0, arg1, etc. */
private val SYNTHETIC_PARAM_PATTERN = Regex("arg\\d+")
class SignatureHelpProvider(
    private val compilationService: GroovyCompilationService,
    private val documentProvider: DocumentProvider,
    private val semanticResolver: SemanticTypeResolver,
) {

    private val logger = KotlinLogging.logger {}

    suspend fun provideSignatureHelp(uri: String, position: Position): SignatureHelp {
        val documentUri = URI.create(uri)
        val snapshot = documentProvider.getSnapshot(documentUri)
        return snapshot?.let { provideForSnapshot(documentUri, position, it) }
            ?: provideFromCachedDocument(documentUri, position)
    }

    private suspend fun provideForSnapshot(
        documentUri: URI,
        position: Position,
        snapshot: DocumentSnapshot,
    ): SignatureHelp {
        val cached = compilationService.getCompiledSnapshot(documentUri)
            ?.takeIf { it.sourceText == snapshot.content }
        return if (cached != null) {
            provideWithParse(documentUri, position, snapshot, cached.parseResult)
        } else {
            withTransient(documentUri, snapshot.content) { parsed ->
                provideWithParse(documentUri, position, snapshot, parsed)
            } ?: emptySignatureHelp()
        }
    }

    private suspend fun provideWithParse(
        documentUri: URI,
        position: Position,
        snapshot: DocumentSnapshot,
        currentParse: ParseResult,
    ): SignatureHelp {
        requireCurrentSnapshot(documentUri, snapshot)
        val groovyPos = position.toGroovyPosition(snapshot.content)
        resolveSignatureContext(documentUri, groovyPos, currentParse)?.let { context ->
            requireCurrentSnapshot(documentUri, snapshot)
            return buildSignatureHelp(context, groovyPos)
        }

        return recoverIncompleteCall(documentUri, position, snapshot, currentParse) ?: emptySignatureHelp()
    }

    private suspend fun provideFromCachedDocument(documentUri: URI, position: Position): SignatureHelp {
        ensureAstPrepared(documentUri)
        // One snapshot supplies text and parse result, so a concurrent recompile cannot mix generations.
        val cached = compilationService.getCompiledSnapshot(documentUri) ?: return emptySignatureHelp()
        val groovyPos = position.toGroovyPosition(cached.sourceText)
        val context = resolveSignatureContext(documentUri, groovyPos, cached.parseResult) ?: return emptySignatureHelp()
        return buildSignatureHelp(context, groovyPos)
    }

    private suspend fun recoverIncompleteCall(
        documentUri: URI,
        position: Position,
        snapshot: DocumentSnapshot,
        currentParse: ParseResult,
    ): SignatureHelp? {
        val repairedSource = IncompleteCallRecovery.parsingCopy(snapshot.content, position, currentParse.tokenIndex)
            ?: return null
        return withTransient(documentUri, repairedSource) { repairedParse ->
            requireCurrentSnapshot(documentUri, snapshot)
            val groovyPos = position.toGroovyPosition(snapshot.content)
            val context = resolveSignatureContext(documentUri, groovyPos, repairedParse) ?: return@withTransient null
            // The placeholder stands for the argument at the caret, which the user has not written. Its index comes
            // from the parsed call, where generics and named arguments are already sorted out. A repair can parse
            // as something other than an argument (for example `1 in (null)`), so reject an enclosing call there.
            val argument = context.methodCall.argumentExpressions().indexOfFirst { it === context.nodeAtPosition }
            if (argument < 0) {
                null
            } else {
                buildSignatureHelp(
                    context.copy(activeParameterOverride = argument, writtenArgumentsOverride = argument),
                    groovyPos,
                )
            }
        }
    }

    private data class SignatureContext(
        val methodCall: MethodCallExpression,
        val nodeAtPosition: ASTNode,
        val signatures: List<SignatureInformation>,
        val astVisitor: GroovyAstModel,
        val activeParameterOverride: Int? = null,
        val writtenArgumentsOverride: Int? = null,
    )

    private data class ResolvedSignatureInputs(
        val methodCall: MethodCallExpression,
        val nodeAtPosition: ASTNode,
        val methodName: String,
        val astVisitor: GroovyAstModel,
        val moduleNode: ModuleNode,
    )

    private fun resolveSignatureContext(
        documentUri: URI,
        position: GroovyPosition,
        parseResult: ParseResult,
    ): SignatureContext? {
        val inputs = resolveSignatureInputs(documentUri, position, parseResult) ?: return null

        val signatures = collectSignatures(inputs).distinctBy { it.label }
        if (signatures.isEmpty()) {
            logger.debug { "No signatures found for ${inputs.methodName}" }
            return null
        }

        return SignatureContext(inputs.methodCall, inputs.nodeAtPosition, signatures, inputs.astVisitor)
    }

    private fun resolveSignatureInputs(
        documentUri: URI,
        groovyPos: GroovyPosition,
        parseResult: ParseResult,
    ): ResolvedSignatureInputs? {
        val moduleNode = parseResult.ast ?: return null
        val astVisitor = parseResult.astModel

        val nodeAtPosition = astVisitor.getNodeAt(documentUri, groovyPos)
        val methodCall = nodeAtPosition?.let { findMethodCall(astVisitor, documentUri, it, groovyPos) }
        val methodName = methodCall?.extractMethodName()
        if (nodeAtPosition == null || methodCall == null || methodName == null) {
            if (methodCall != null && methodName == null) {
                logger.debug { "Could not resolve method name for call at $groovyPos in $documentUri" }
            }
            return null
        }

        return ResolvedSignatureInputs(
            methodCall = methodCall,
            nodeAtPosition = nodeAtPosition,
            methodName = methodName,
            astVisitor = astVisitor,
            moduleNode = moduleNode,
        )
    }

    private fun collectSignatures(inputs: ResolvedSignatureInputs): List<SignatureInformation> {
        val receiver = receiverFor(inputs.methodCall, inputs.astVisitor, inputs.moduleNode)
        val target = when (receiver) {
            is Receiver.Resolved -> receiver.memberOwner
            is Receiver.ImplicitThis -> receiver.owner
            Receiver.OwnerOrDelegate, is Receiver.Unknown -> return emptyList()
        }
        val name = inputs.methodName
        val staticCall = receiver.isStatic
        val source = inputs.moduleNode.classes.firstOrNull { it.name == target.value }
        return buildList {
            // A method with the same name elsewhere in the document is not an overload.
            source?.overloads(name, staticCall)?.mapTo(this) { it.toSignatureInformation() }

            // Reflection order is unspecified. Keep the GDK overloads ordered by arity and display label so
            // the first fitting signature is stable, without moving them ahead of source declarations.
            val gdkSignatures = compilationService.gdkProvider.getMethodsForType(target.value)
                .filter { it.name == name }
                .map { it.toSignatureInformation() }
                .sortedWith(compareBy<SignatureInformation> { it.parameters.size }.thenBy { it.label })
            addAll(gdkSignatures)
            if (source == null) {
                compilationService.classpathService.getMethods(target.value)
                    .filter { it.name == name && it.isPublic && (!staticCall || it.isStatic) }
                    .mapTo(this) { it.toSignatureInformation() }
            }
        }
    }

    // Groovy's getMethods(name) skips superinterfaces. Prefer the closest class declaration over
    // inherited signatures, including when an override changes the parameter names or return type.
    private fun ClassNode.overloads(name: String, staticCall: Boolean): Sequence<MethodNode> {
        fun parameterTypes(method: MethodNode) = method.parameters.map { it.type.name }

        val classes = listOf(this) + superClassChain()
        val declared = classes.asSequence().flatMap { it.getDeclaredMethods(name) }
            .filter { it.lineNumber > 0 || it.isPublic }
            .filter { !staticCall || it.isStatic }
        if (staticCall) return declared.distinctBy(::parameterTypes)

        val inherited = classes.asSequence().flatMap { it.allInterfacesChecked().interfaces }.distinct()
            .flatMap { it.getDeclaredMethods(name) }
            .filter { it.isPublic && !it.isStatic }
        // Class methods take priority. A child interface can appear after its parent in implements.
        val overrides = inherited.groupBy(::parameterTypes)
            .values.asSequence().map { group ->
                group.reduce { best, next ->
                    if (next.declaringClass.implementsInterfaceSafe(best.declaringClass)) next else best
                }
            }
        return (declared + overrides).distinctBy(::parameterTypes)
    }

    internal fun receiverFor(call: MethodCallExpression, model: GroovyAstModel, module: ModuleNode): Receiver =
        receiverOf(call, model::getParent) { target ->
            inferCallReceiver(target, call, model) { semanticResolver.resolveType(it, module) }
        }

    private fun buildSignatureHelp(context: SignatureContext, position: GroovyPosition): SignatureHelp {
        val signatures = context.signatures
        val activeParameter = context.activeParameterOverride ?: determineActiveParameter(
            context.methodCall,
            context.nodeAtPosition,
            position,
            context.astVisitor,
        )
        // Clients differ on an out-of-range index, so it stays within the longest signature (deliberately not the
        // active one: the client may show any of them).
        val lastIndex = (signatures.maxOfOrNull { it.parameters.size } ?: 0).coerceAtLeast(1) - 1
        val writtenArguments = context.writtenArgumentsOverride ?: context.methodCall.argumentExpressions().size

        return SignatureHelp().apply {
            this.signatures = signatures
            this.activeSignature = activeSignatureIndex(signatures, argumentsNeeded(writtenArguments, activeParameter))
            this.activeParameter = activeParameter.coerceIn(0, lastIndex)
        }
    }

    private suspend fun ensureAstPrepared(uri: URI) {
        val hasAst = compilationService.getAst(uri) != null
        val hasVisitor = compilationService.getAstModel(uri) != null
        val hasSymbols = compilationService.getSymbolTable(uri) != null

        if (hasAst && hasVisitor && hasSymbols) {
            return
        }

        val content = documentProvider.get(uri) ?: return
        runSuspendCatching { compilationService.compile(uri, content) }
            .onFailure { error ->
                logger.debug(error) { "Unable to compile $uri before providing signature help" }
            }
    }

    private suspend fun parseTransient(uri: URI, source: String): ParseResult? =
        runSuspendCatching { compilationService.compileTransient(uri, source) }
            .onFailure { error -> logger.debug(error) { "Unable to parse current source for signature help: $uri" } }
            .getOrNull()

    /** A delivered transient result owns its loader until the last AST-backed consumer has finished. */
    private suspend fun <T> withTransient(uri: URI, source: String, consume: suspend (ParseResult) -> T): T? {
        val parsed = parseTransient(uri, source) ?: return null
        return parsed.compilationUnit.classLoader.use { consume(parsed) }
    }

    private fun requireCurrentSnapshot(uri: URI, snapshot: DocumentSnapshot) {
        if (documentProvider.getSnapshot(uri) !== snapshot) {
            throw ResponseErrorException(
                ResponseError(ResponseErrorCode.ContentModified, "Document changed during signature help", null),
            )
        }
    }
}

// --- Converters ---

private fun MethodNode.toSignatureInformation(): SignatureInformation {
    // A parameter written `Type...` reads as written: the parser marks it with DeclaredVarargs
    // (Parameter.isVarargs). Explicit `Type[]` parameters, and parameters without that mark, display as
    // arrays (#1405).
    val paramsInfo = parameters.map { param ->
        val typeName = when {
            param.isDynamicTyped -> "def"
            else -> param.displayType()
        }
        val defaultValue = param.initialExpression?.let { expr ->
            val text = expr.text ?: return@let ""
            if (expr is ConstantExpression && expr.type.name == "java.lang.String") {
                " = \"$text\""
            } else {
                " = $text"
            }
        } ?: ""
        val paramLabel = "$typeName ${param.name}$defaultValue"
        ParameterInformation().apply { label = Either.forLeft(paramLabel) }
    }

    val label = buildString {
        append(returnType.displayName()).append(" ")
        append(name).append("(")
        append(paramsInfo.joinToString(", ") { it.label.left as String })
        append(")")
    }

    return SignatureInformation(label, null as String?, paramsInfo)
}

private fun GdkExtensionMethod.toSignatureInformation(): SignatureInformation {
    val paramsInfo = parameterTypes.mapIndexed { i, type ->
        val paramName = parameterNames.getOrNull(i) ?: "arg$i"
        val paramLabel = if (paramName.matches(SYNTHETIC_PARAM_PATTERN)) {
            type
        } else {
            "$type $paramName"
        }
        ParameterInformation().apply { label = Either.forLeft(paramLabel) }
    }

    val label = buildString {
        append(returnType).append(" ")
        append(name).append("(")
        // Use mapIndexed to avoid truncation when parameterNames.size < parameterTypes.size
        append(
            parameterTypes.mapIndexed { i, type ->
                val paramName = parameterNames.getOrNull(i) ?: "arg$i"
                if (paramName.matches(SYNTHETIC_PARAM_PATTERN)) {
                    type
                } else {
                    "$type $paramName"
                }
            }.joinToString(", "),
        )
        append(")")
    }

    return SignatureInformation(label, doc.takeIf { it.isNotBlank() }, paramsInfo)
}

private fun ReflectedMethod.toSignatureInformation(): SignatureInformation {
    val paramsInfo = displayParameters.map { paramType ->
        // ReflectedMethod params are currently just type strings?
        // Checking ReflectedMethod definition: val parameters: List<String>
        // These are FQCNs or SimpleNames.
        // We ideally want "Type argName", but reflection only gives names if -parameters is on.
        // Usually just type.
        ParameterInformation().apply { label = Either.forLeft(paramType) }
    }

    // Simplistic label generation
    val retTypeSimple = returnType.substringAfterLast('.')
    val label = buildString {
        append(retTypeSimple).append(" ")
        append(name).append("(")
        append(paramsInfo.joinToString(", ") { withoutPackage(it.label.left as String) })
        append(")")
    }

    return SignatureInformation(label, doc.takeIf { it.isNotBlank() }, paramsInfo)
}

// --- Helpers ---

/** `java.lang.Object...` reads `Object...`: only the package goes, never the varargs dots. */
private fun withoutPackage(type: String): String {
    val base = type.removeSuffix(VARARGS)
    return base.substringAfterLast('.') + type.substring(base.length)
}

private const val VARARGS = "..."

/** How many parameters a signature needs for the call: none for `m()`, else room for the argument at the caret. */
internal fun argumentsNeeded(writtenArguments: Int, activeParameter: Int): Int =
    if (writtenArguments == 0) 0 else maxOf(writtenArguments, activeParameter + 1)

/**
 * The signature to highlight for a call that needs room for [argumentsNeeded] arguments: the first that has that
 * many parameters or ends in a varargs parameter. When none fits, the earliest of those with the most parameters
 * comes closest.
 */
internal fun activeSignatureIndex(signatures: List<SignatureInformation>, argumentsNeeded: Int): Int {
    val fitting = signatures.indexOfFirst { it.parameters.size >= argumentsNeeded || it.endsInVarargs() }
    if (fitting >= 0) return fitting
    return signatures.indices.maxByOrNull { signatures[it].parameters.size } ?: 0
}

/** `String... parts`, not `String s = "..."`: a workspace label ends with the parameter's default value. */
private fun SignatureInformation.endsInVarargs(): Boolean =
    parameters.lastOrNull()?.label?.left?.substringBefore(" = ")?.contains(VARARGS) == true

private fun determineActiveParameter(
    methodCall: MethodCallExpression,
    nodeAtPosition: ASTNode,
    position: GroovyPosition,
    astVisitor: GroovyAstModel,
): Int {
    val arguments = methodCall.argumentExpressions()
    arguments.forEachIndexed { index, argument ->
        if (argument == nodeAtPosition || astVisitor.contains(argument, nodeAtPosition)) {
            return index
        }
        if (argument.containsPosition(position.line, position.character)) {
            return index
        }
    }
    return estimateParameterIndex(arguments, position)
}

private fun estimateParameterIndex(arguments: List<Expression>, position: GroovyPosition): Int {
    arguments.forEachIndexed { index, argument ->
        val start = argument.safePosition().getOrNull()?.toParserPosition()
        if (start != null && isBefore(position, start)) {
            return index
        }
    }
    return arguments.size
}

private fun isBefore(position: GroovyPosition, other: GroovyPosition): Boolean {
    if (position.line != other.line) return position.line < other.line
    return position.character < other.character
}

private fun findMethodCall(
    astVisitor: GroovyAstModel,
    documentUri: URI,
    nodeAtPosition: ASTNode,
    position: GroovyPosition,
): MethodCallExpression? {
    var current: ASTNode? = nodeAtPosition
    while (current != null && current !is MethodCallExpression) {
        current = astVisitor.getParent(current)
    }
    if (current is MethodCallExpression) return current

    return astVisitor.getNodes(documentUri)
        .asSequence()
        .filterIsInstance<MethodCallExpression>()
        .firstOrNull { it.containsPosition(position.line, position.character) }
}

private fun MethodCallExpression.argumentExpressions(): List<Expression> = when (val args = arguments) {
    is ArgumentListExpression -> args.expressions
    is TupleExpression -> args.expressions
    else -> emptyList()
}

private fun MethodCallExpression.extractMethodName(): String? {
    methodAsString?.let { return it }
    return when (val methodExpression = method) {
        is ConstantExpression -> methodExpression.value?.toString()
        is VariableExpression -> methodExpression.name
        is PropertyExpression -> methodExpression.propertyAsString
        else -> null
    }
}

private fun emptySignatureHelp(): SignatureHelp = SignatureHelp().apply {
    signatures = mutableListOf()
}
