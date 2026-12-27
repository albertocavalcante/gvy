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
    for (node in astModel.getNodes(request.uri)) {
        if (node !is ConstructorCallExpression || node.isSpecialCall) continue
        val simple = node.type.unresolvedName
        val name = prefix + simple
        if ('.' in simple || simple in shadowed) continue
        if (node.type.name != simple && node.type.name != name) continue
        val range = ranges.range(node) ?: continue
        uses.getOrPut(name) { mutableSetOf() }.add(range)
    }
    if (uses.isEmpty()) return emptyMap()
    // Count only names used by the requested file, even in a large workspace.
    val counts = compilationUnit.ast.modules.asSequence().flatMap { it.classes.asSequence() }
        .filter { it.name in uses }.groupingBy { it.name }.eachCount()
    return uses.filterKeys { counts[it] == 1 }
}
