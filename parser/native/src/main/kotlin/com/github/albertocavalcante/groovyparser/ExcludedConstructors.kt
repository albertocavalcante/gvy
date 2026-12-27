// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.annotations.CompilerSourceRanges
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserRange
import org.codehaus.groovy.ast.expr.ConstructorCallExpression

/**
 * Match source occurrences before the retry introduces stand-ins. A missing import can stop resolution
 * before a constructor is visited, so its redirect alone cannot identify a declaration.
 */
internal fun ParseResult.excludedConstructorUses(request: ParseRequest): Map<String, Set<ParserRange>> {
    val module = ast ?: return emptyMap()
    val prefix = module.packageName?.takeIf { it.isNotEmpty() } ?: return emptyMap()
    if (module.starImports.isNotEmpty() || module.staticStarImports.isNotEmpty()) return emptyMap()

    val shadowed = module.imports.mapNotNullTo(mutableSetOf()) { it.alias }
    shadowed.addAll(module.staticImports.keys)
    module.classes.mapTo(shadowed) { it.nameWithoutPackage.substringAfterLast('$') }
    val ranges by lazy(LazyThreadSafetyMode.NONE) { CompilerSourceRanges(request.content) }
    val uses = mutableMapOf<String, MutableSet<ParserRange>>()
    astModel.getNodes(request.uri).asSequence().filterIsInstance<ConstructorCallExpression>().forEach { node ->
        val name = node.samePackageCandidate(prefix, shadowed) ?: return@forEach
        val range = ranges.range(node) ?: return@forEach
        uses.getOrPut(name) { mutableSetOf() }.add(range)
    }
    if (uses.isEmpty()) return emptyMap()
    // Count only names used by the requested file, even in a large workspace.
    val counts = compilationUnit.ast.modules.asSequence().flatMap { it.classes.asSequence() }
        .filter { it.name in uses }.groupingBy { it.name }.eachCount()
    return uses.filterKeys { counts[it] == 1 }
}

private fun ConstructorCallExpression.samePackageCandidate(prefix: String, shadowed: Set<String>): String? {
    if (isSpecialCall) return null
    val simple = type.unresolvedName
    if ('.' in simple || simple in shadowed) return null
    val name = prefix + simple
    return name.takeIf { type.name == simple || type.name == name }
}
