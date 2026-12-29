// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.fmt

import com.github.albertocavalcante.groovyparser.api.AnalysisCompilerPolicy
import com.github.albertocavalcante.groovyparser.api.GroovySourceNesting
import org.openrewrite.ExecutionContext
import org.openrewrite.InMemoryExecutionContext
import org.openrewrite.SourceFile
import org.openrewrite.groovy.GroovyParser
import org.openrewrite.groovy.format.AutoFormat
import org.openrewrite.internal.InMemoryLargeSourceSet
import org.openrewrite.internal.RecipeRunException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.function.Consumer

/** The formatter's three external-engine phases; instances retain no operation-specific state. */
internal open class RewriteOperations {
    open fun parse(text: String, context: ExecutionContext): List<SourceFile> {
        if (GroovySourceNesting.scan(text, MAX_NESTING).exceededAt != null) {
            return emptyList()
        }
        // Enforce this check in the formatter before recipes instead of generating the SDK's Git-based diff.
        context.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, false)
        // Strip code-executing local AST transforms (@ASTTest, @AnnotationCollector) and disable global
        // transforms: formatting untrusted workspace files must never execute workspace code.
        var strippedBlockedAnnotation = false
        val parseFailures = mutableListOf<Throwable>()
        val parseContext = InMemoryExecutionContext { failure ->
            if (failure is CancellationException || failure is Error) {
                throw failure
            }
            parseFailures.add(failure)
        }
        parseContext.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, false)
        val files = GroovyParser.builder()
            .compilerCustomizers(
                Consumer { config ->
                    AnalysisCompilerPolicy.apply(config) { strippedBlockedAnnotation = true }
                },
            )
            .build()
            .parse(parseContext, text)
            .use { it.toList() }
        if (strippedBlockedAnnotation) {
            // Stripping code-executing annotations drops them from the AST before OpenRewrite aligns source
            // positions; refuse cleanly rather than surfacing an unhandled parse error or deleting annotations.
            return emptyList()
        }
        parseFailures.forEach { context.onError.accept(it) }
        return files
    }

    open fun rewrite(sources: List<SourceFile>, context: ExecutionContext): SourceFile? =
        AutoFormat().run(InMemoryLargeSourceSet(sources), context).changeset.allResults
            .mapNotNull { it.after }.firstOrNull()

    open fun print(source: SourceFile): String = source.printAll()

    private companion object {
        const val MAX_NESTING = 100
    }
}

/** OpenRewrite wraps visitor faults; keep its original failure observable at every formatter boundary. */
internal fun Throwable.originalRecipeFailure(): Throwable {
    if (this !is RecipeRunException) return this

    var failure = this
    val wrappers = mutableListOf<RecipeRunException>()
    val excluded = throwableIdentitySet()
    while (failure is RecipeRunException && excluded.add(failure)) {
        wrappers.add(failure)
        failure = failure.cause ?: break
    }
    val original = failure
    excluded.add(original)
    val independent = wrappers.asReversed().flatMap { it.suppressed.asList() }
        .filterNot { it.causeReferences(excluded) }
    // Foreign cause accessors run above, outside this short duplicate-check/append transaction.
    synchronized(original) {
        val retained = throwableIdentitySet().apply { addAll(original.suppressed) }
        independent.forEach { evidence ->
            if (retained.add(evidence)) original.addSuppressed(evidence)
        }
    }
    return original
}

/** Do not attach a wrapper or dependent cause chain back to its original failure. */
private fun Throwable.causeReferences(excluded: Set<Throwable>): Boolean {
    val visited = throwableIdentitySet()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        if (current in excluded) return true
        current = current.cause
    }
    return false
}

private fun throwableIdentitySet(): MutableSet<Throwable> =
    Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
