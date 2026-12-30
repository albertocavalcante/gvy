// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.inlayhints

import com.github.albertocavalcante.gvy.semantics.Receiver
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.messages.Either

/**
 * Strategy for generating parameter name inlay hints for method and constructor calls.
 *
 * This strategy shows parameter names at call sites for positional arguments.
 * For example:
 * ```groovy
 * processFile("input.txt", true)  // Shows: processFile(path: "input.txt", verbose: true)
 * new ArrayList(10)               // Shows: new ArrayList(initialCapacity: 10)
 * ```
 *
 * Parameter hints are shown when:
 * - The call has at least one argument
 * - Parameter names can be resolved from AST, workspace symbols, or classpath
 * - The argument is not a closure (closures provide their own context)
 *
 * Resolution order for parameter names:
 * 1. Same-file AST methods/constructors
 * 2. Workspace symbols (cross-file)
 * 3. GDK methods (Groovy extension methods)
 * 4. Classpath reflection (fallback)
 */
class ParameterInlayHintStrategy : InlayHintStrategy {
    override fun canHandle(node: ASTNode, context: HintContext): Boolean = context.config.parameterHints &&
        (node is MethodCallExpression || node is ConstructorCallExpression)

    override fun generateHints(node: ASTNode, context: HintContext): List<InlayHint> = when (node) {
        is MethodCallExpression -> generateMethodParameterHints(node, context)
        is ConstructorCallExpression -> generateConstructorParameterHints(node, context)
        else -> emptyList()
    }

    private fun generateMethodParameterHints(call: MethodCallExpression, context: HintContext): List<InlayHint> {
        val arguments = call.arguments as? ArgumentListExpression ?: return emptyList()

        if (arguments.expressions.isEmpty()) {
            return emptyList()
        }

        val parameterNames = resolveMethodParameterNames(call, context)
        return createHintsForArguments(arguments, parameterNames, context)
    }

    private fun generateConstructorParameterHints(
        call: ConstructorCallExpression,
        context: HintContext,
    ): List<InlayHint> {
        val arguments = call.arguments as? ArgumentListExpression ?: return emptyList()

        if (arguments.expressions.isEmpty()) {
            return emptyList()
        }

        val parameterNames = resolveConstructorParameterNames(call, context)
        return createHintsForArguments(arguments, parameterNames, context)
    }

    /**
     * Create inlay hints for the given arguments using the resolved parameter names.
     *
     * @param arguments The argument list expression
     * @param parameterNames The resolved parameter names
     * @param context The hint generation context
     * @return A list of inlay hints for the arguments
     */
    private fun createHintsForArguments(
        arguments: ArgumentListExpression,
        parameterNames: List<String>,
        context: HintContext,
    ): List<InlayHint> {
        if (parameterNames.isEmpty()) {
            return emptyList()
        }

        return arguments.expressions.mapIndexedNotNull { index, arg ->
            if (index >= parameterNames.size || arg is ClosureExpression) return@mapIndexedNotNull null
            if (arg.lineNumber <= 0 || arg.columnNumber <= 0) return@mapIndexedNotNull null

            val paramName = parameterNames[index]
            val position = context.toProtocolPosition(
                Position(
                    arg.lineNumber - 1,
                    arg.columnNumber - 1,
                ),
            )

            InlayHint(position, Either.forLeft("$paramName:")).apply {
                kind = InlayHintKind.Parameter
                paddingRight = true
            }
        }
    }

    /**
     * Resolve parameter names for a method call.
     *
     * Resolution stages:
     *  1) current buffer and workspace source hierarchy
     *  2) GDK methods (Groovy extensions)
     *  3) classpath reflection
     */
    private fun resolveMethodParameterNames(call: MethodCallExpression, context: HintContext): List<String> {
        val methodName = call.methodAsString ?: return emptyList()
        val arguments = call.arguments as? ArgumentListExpression ?: return emptyList()
        val receiver = InlayHintsCandidates.receiverFor(call, context)
        val receiverType = when (receiver) {
            is Receiver.Resolved -> receiver.memberOwner
            is Receiver.ImplicitThis -> receiver.owner
            Receiver.OwnerOrDelegate, is Receiver.Unknown -> return emptyList()
        }
        val argCount = arguments.expressions.size
        val argumentTypes =
            InlayHintsCandidates.resolveArgumentTypes(
                arguments.expressions,
                context.semanticResolver,
                context.moduleNode,
            )
        val isStaticCall = receiver.isStatic

        // Rank all visible source overloads together before trying GDK and binary methods.
        val result = InlayHintsCandidates.resolveFromCandidates(
            argumentTypes,
            context.compilationService,
            {
                context.findSourceMethodCandidates(
                    methodName,
                    argCount,
                    receiverType,
                    isStaticCall,
                )
            },
            {
                InlayHintsCandidates.findGdkMethodCandidates(
                    methodName,
                    argCount,
                    receiverType,
                    context.compilationService,
                )
            },
            {
                InlayHintsCandidates.findClasspathMethodCandidates(
                    methodName,
                    argCount,
                    receiverType,
                    isStaticCall,
                    context.compilationService,
                )
            },
        )
        return (result as? ResolutionResult.Match)?.parameterNames.orEmpty()
    }

    /**
     * Resolve parameter names for a constructor call.
     */
    private fun resolveConstructorParameterNames(call: ConstructorCallExpression, context: HintContext): List<String> {
        val arguments = call.arguments as? ArgumentListExpression ?: return emptyList()
        val argCount = arguments.expressions.size
        val argumentTypes =
            InlayHintsCandidates.resolveArgumentTypes(
                arguments.expressions,
                context.semanticResolver,
                context.moduleNode,
            )
        val typeName = call.type.name

        val result = InlayHintsCandidates.resolveFromCandidates(
            argumentTypes,
            context.compilationService,
            { InlayHintsCandidates.findConstructorCandidatesInAst(context.astModel, typeName, argCount) },
            {
                InlayHintsCandidates.findWorkspaceConstructorCandidates(typeName, argCount, context)
            },
            {
                InlayHintsCandidates.findClasspathConstructorCandidates(
                    typeName,
                    argCount,
                    context.compilationService,
                )
            },
        )
        return (result as? ResolutionResult.Match)?.parameterNames.orEmpty()
    }
}
