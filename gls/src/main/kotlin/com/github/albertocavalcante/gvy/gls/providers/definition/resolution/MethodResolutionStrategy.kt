// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionResolver
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigator
import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.receiverOf
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.slf4j.LoggerFactory
import java.net.URI
import kotlin.coroutines.cancellation.CancellationException

/**
 * Resolves method calls to classpath methods with source navigation.
 *
 * This strategy handles method-level navigation for external dependencies:
 * - JDK methods → navigates to method in $JAVA_HOME/lib/src.zip
 * - Maven dependency methods → navigates to method in source JAR
 *
 * **Priority: After SemanticDB, before ClasspathResolutionStrategy** - provides method-level
 * navigation when class-level navigation would be insufficient.
 */
class MethodResolutionStrategy(
    private val compilationService: GroovyCompilationService,
    private val sourceNavigator: SourceNavigator?,
) : SymbolResolutionStrategy {

    private val logger = LoggerFactory.getLogger(MethodResolutionStrategy::class.java)
    private val semanticResolver = com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver(
        compilationService.classpathService.getTypeSolver(),
        compilationService.getWorkspaceSymbolIndex(),
    )

    @Suppress("ReturnCount")
    override suspend fun resolve(context: ResolutionContext): ResolutionResult {
        // Only handle MethodCallExpression nodes
        val methodCall = context.targetNode as? MethodCallExpression
            ?: return SymbolResolutionStrategy.notApplicable(STRATEGY_NAME)

        val methodName = methodCall.methodAsString
            ?: return SymbolResolutionStrategy.notApplicable(STRATEGY_NAME)

        val module = compilationService.getAst(context.documentUri) as? ModuleNode
        return when (val receiver = receiverFor(methodCall, context, module)) {
            is Receiver.Resolved -> resolveExternal(methodCall, methodName, receiver.type, module)
            // A compiled copy of the enclosing source class can be stale.
            is Receiver.ImplicitThis -> SymbolResolutionStrategy.notFound(
                "Implicit receiver belongs to source class ${receiver.owner.value}",
                STRATEGY_NAME,
            )
            Receiver.OwnerOrDelegate -> SymbolResolutionStrategy.notFound(
                "Closure owner or delegate may handle the call",
                STRATEGY_NAME,
            )
            is Receiver.Unknown -> SymbolResolutionStrategy.notFound(
                "Unknown receiver type: ${receiver.reason}",
                STRATEGY_NAME,
            )
        }
    }

    @Suppress("ReturnCount")
    private suspend fun resolveExternal(
        methodCall: MethodCallExpression,
        methodName: String,
        receiver: QualifiedClassName,
        module: ModuleNode?,
    ): ResolutionResult {
        val receiverType = receiver.value
        if (module?.classes?.any { it.name == receiverType } == true) {
            return SymbolResolutionStrategy.notFound("Receiver declared in current source", STRATEGY_NAME)
        }
        logger.debug("Resolving method {} on type {}", methodName, receiverType)

        // Get argument count from method call for better overload resolution
        val argCount = when (val args = methodCall.arguments) {
            is ArgumentListExpression -> args.expressions.size
            is TupleExpression -> args.expressions.size
            else -> null
        }

        // Find method in classpath
        val method = compilationService.classpathService.getMethods(receiverType)
            .find { it.name == methodName && it.isPublic && (argCount == null || it.parameters.size == argCount) }
            ?: return SymbolResolutionStrategy.notFound(
                "Method $methodName not found on type $receiverType",
                STRATEGY_NAME,
            )

        logger.debug("Found method {} in classpath", method.name)

        // Find the classpath URI for the declaring class
        val classpathUri = compilationService.findClasspathClass(method.declaringClass)
            ?: return SymbolResolutionStrategy.notFound(
                "Class ${method.declaringClass} not found on classpath",
                STRATEGY_NAME,
            )

        // Try to navigate to method source if possible
        sourceNavigator?.let { navigator ->
            navigateToMethodSource(navigator, classpathUri, method.declaringClass, methodName)
                ?.let { return it }
        }

        // Fallback: navigate to class-level (let ClasspathResolutionStrategy handle it)
        return SymbolResolutionStrategy.notFound(
            "Method found but source navigation not available",
            STRATEGY_NAME,
        )
    }

    internal fun receiverFor(call: MethodCallExpression, context: ResolutionContext, module: ModuleNode?): Receiver {
        val model by lazy(LazyThreadSafetyMode.NONE) { compilationService.getAstModel(context.documentUri) }
        return receiverOf(call, { model?.getParent(it) }) { target -> semanticResolver.resolveType(target, module) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun navigateToMethodSource(
        sourceNavigator: SourceNavigator,
        classpathUri: URI,
        className: String,
        methodName: String,
    ): ResolutionResult? = try {
        // Navigate to the method source using the new method-level navigation
        when (val result = sourceNavigator.navigateToMethodSource(classpathUri, className, methodName)) {
            is SourceNavigator.SourceResult.SourceLocation -> {
                logger.debug("Found source for {}.{} at {}", className, methodName, result.uri)
                val range = result.lineNumber?.let(::toZeroBasedLineRange)
                SymbolResolutionStrategy.found(
                    DefinitionResolver.DefinitionResult.Binary(result.uri, "$className#$methodName", range),
                )
            }

            is SourceNavigator.SourceResult.BinaryOnly -> {
                logger.debug("No source available for {}.{}: {}", className, methodName, result.reason)
                null
            }
        }
    } catch (e: CancellationException) {
        throw e // Preserve coroutine cancellation
    } catch (e: Exception) {
        // NOTE: Source navigation is best-effort; resolution should still succeed with binaries when possible.
        logger.warn("Failed to navigate to method source for {}.{}: {}", className, methodName, e.message, e)
        null
    }

    private fun toZeroBasedLineRange(oneBasedLine: Int): Range {
        val line0 = oneBasedLine - 1
        return Range(Position(line0, 0), Position(line0, 0))
    }

    companion object {
        private const val STRATEGY_NAME = "Method"
    }
}
