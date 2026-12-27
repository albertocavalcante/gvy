// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.GroovyBugError
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.ResolveVisitor
import org.codehaus.groovy.control.messages.SyntaxErrorMessage
import org.codehaus.groovy.syntax.SyntaxException
import java.util.concurrent.CancellationException

/**
 * Ask Groovy itself about bodies on a unit already being retired. The visitor rewrites the AST, so neither
 * it nor its errors may be published. A source lookup that requires restarting resolution interrupts the
 * visitor. Leave that work, requested-file errors and ambiguous names to the ordinary retry.
 */
internal fun workspaceBodyMisses(unit: AnalysisCompilationUnit, request: ParseRequest, budget: Int): Set<String> {
    if (unit.hasQueuedSources || unit.iterator().asSequence().any { it.ast == null }) return emptySet()
    val visitor = ResolveVisitor(unit).apply { setClassNodeResolver(unit.classNodeResolver) }
    val extra = linkedSetOf<String>()
    for (module in unit.ast.modules) {
        request.checkCancelled()
        val before = unit.errorCollector.errorCount
        val complete = resolveModule(unit, visitor, module) && !unit.hasQueuedSources
        if (!complete || !collectMisses(unit, before, request.sourceUnitName, extra) || extra.size > budget) {
            return emptySet()
        }
    }
    return extra
}

private fun collectMisses(
    unit: AnalysisCompilationUnit,
    first: Int,
    requested: String,
    extra: MutableSet<String>,
): Boolean {
    if (LocatingClassNodeResolver.unlocatedBy(unit).isNotEmpty()) return false
    val messages = unit.errorCollector.errors.listIterator(first)
    while (messages.hasNext()) {
        val cause = (messages.next() as? SyntaxErrorMessage)?.cause
        extra.add(cause?.workspaceMiss(requested) ?: return false)
    }
    return true
}

private fun SyntaxException.workspaceMiss(requested: String): String? {
    if (sourceLocator == null || sourceLocator == requested) return null
    val match = MissingClassStubs.UNRESOLVED.matchEntire(originalMessage.orEmpty().trim()) ?: return null
    val name = match.groupValues[1]
    return name.takeIf { '.' in it && MissingClassStubs.isStubbable(it) && match.groupValues[2].isEmpty() }
}

private fun resolveModule(unit: AnalysisCompilationUnit, visitor: ResolveVisitor, module: ModuleNode): Boolean = try {
    unit.withCompilerPolicy {
        for (node in module.classes) visitor.startResolving(node, module.context)
    }
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: RuntimeException) {
    false
} catch (_: GroovyBugError) {
    false
} catch (_: LinkageError) {
    false
} catch (_: StackOverflowError) {
    false
}
