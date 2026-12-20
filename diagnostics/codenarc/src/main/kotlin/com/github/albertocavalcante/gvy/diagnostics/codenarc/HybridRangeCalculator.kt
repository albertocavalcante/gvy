// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codehaus.groovy.ast.ModuleNode
import org.codenarc.rule.Violation

/**
 * Hybrid range calculator that delegates to AST or heuristic based on rule support.
 *
 * Strategy:
 * 1. For AST-supported rules (ClassName, MethodName, FieldName, UnusedVariable, UnusedImport):
 *    - If ModuleNode is available, try AST-based positioning first
 *    - If AST lookup fails, fall back to heuristic
 * 2. For all other rules: use heuristic positioning directly
 *
 * This provides improved accuracy for supported rules while maintaining full
 * coverage through the proven heuristic approach.
 *
 * @param moduleNode The native Groovy AST, or null if unavailable
 * @param source The captured original document, if available
 * @see AstAwareRangeCalculator for AST-based positioning
 * @see RuleRangeCalculator for heuristic positioning
 */
class HybridRangeCalculator @JvmOverloads constructor(
    private val moduleNode: ModuleNode?,
    private val source: String? = null,
) {
    private val dotClassCalculator by lazy { source?.let(::DotClassRangeCalculator) }

    // Lazy initialization - only create if needed
    private val astCalculator: AstAwareRangeCalculator? by lazy {
        moduleNode?.let { AstAwareRangeCalculator(AstNodeFinder(it)) }
    }

    /**
     * Calculate the range for a violation using the best available method.
     *
     * @param violation The CodeNarc violation
     * @param fallbackLine The original captured document line; the parameter name is retained for source compatibility.
     * @return Pair of (startColumn, endColumn) in 0-based LSP coordinates
     */
    fun calculateRange(violation: Violation, fallbackLine: String): Pair<Int, Int> {
        val ruleName = violation.rule.name

        // Dot-class matching needs the lexical state of the entire captured document.
        if (ruleName == "UnnecessaryDotClass" && source != null) {
            val line = (violation.lineNumber ?: 1) - 1
            return requireNotNull(dotClassCalculator).calculateRange(violation.message.orEmpty(), line)
        }

        // For AST-supported rules, try AST path first
        if (AstAwareRangeCalculator.isSupported(ruleName) && astCalculator != null) {
            val astRange = astCalculator?.calculateRangeInSource(violation, fallbackLine)
            if (astRange != null) {
                return astRange
            }
            // AST lookup failed - fall through to heuristic
        }

        // Use heuristic for unsupported rules or when AST fails
        return RuleRangeCalculator.calculateRangeInSource(violation, fallbackLine)
    }
}
