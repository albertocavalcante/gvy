// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.groovyparser.ast.delegatedConstructor
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.definition.BoundClassDefinition
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionResolver
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ConstructorCallExpression

/**
 * Resolves class references across workspace files using symbol index.
 *
 * This strategy handles cross-file navigation within the project:
 * - Class references from other Groovy files
 * - Import statements pointing to project classes
 *
 * **Priority: MEDIUM** - runs after local symbol resolution.
 */
class GlobalClassResolutionStrategy(private val compilationService: GroovyCompilationService) :
    SymbolResolutionStrategy {

    private val logger = KotlinLogging.logger {}
    private val lookup = WorkspaceClassLookup(compilationService)
    private val source = BoundClassDefinition(compilationService)

    override suspend fun resolve(context: ResolutionContext): ResolutionResult {
        val className = context.classReference?.value
            ?: delegatedClassName(context)
            ?: return SymbolResolutionStrategy.notApplicable(STRATEGY_NAME)

        logger.debug { "Attempting global lookup for class: $className" }

        val binding = source.capture(context.documentUri, className, context.model)
        val found = if (binding == null) lookup.find(className, context.documentUri) else source.resolve(binding)
        if (found != null) {
            logger.debug { "Found global class definition for $className at ${found.uri}" }
            return SymbolResolutionStrategy.found(DefinitionResolver.DefinitionResult.Source(found.node, found.uri))
        }

        return SymbolResolutionStrategy.notFound(
            "Class $className not found in workspace symbol index",
            STRATEGY_NAME,
        )
    }

    /** The class a `super(...)` or `this(...)` call constructs, when that class is declared in another file. */
    private fun delegatedClassName(context: ResolutionContext): String? {
        val call = context.targetNode as? ConstructorCallExpression ?: return null
        val model = compilationService.getAstModel(context.documentUri) ?: return null
        return when (val delegated = call.delegatedConstructor(model)) {
            is ClassNode -> delegated.name
            is MethodNode -> delegated.declaringClass?.name
            else -> null
        }
    }

    companion object {
        private const val STRATEGY_NAME = "GlobalClass"
    }
}
