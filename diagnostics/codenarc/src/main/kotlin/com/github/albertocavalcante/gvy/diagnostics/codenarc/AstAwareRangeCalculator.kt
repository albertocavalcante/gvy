// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codenarc.rule.Violation

/**
 * Calculates precise LSP ranges from AST nodes.
 *
 * For Phase 1 POC, supports:
 * - ClassName: highlight class name identifier
 * - MethodName: highlight method name identifier
 * - FieldName: highlight field name identifier
 * - UnusedVariable: highlight variable name
 * - UnusedImport: highlight import statement
 *
 * @param nodeFinder The AstNodeFinder to locate nodes by line number
 * @see HybridRangeCalculator for fallback to heuristics when AST lookup fails
 */
class AstAwareRangeCalculator(private val nodeFinder: AstNodeFinder) {

    companion object {
        /** Rules supported by AST-aware positioning in Phase 1 */
        val SUPPORTED_RULES = setOf(
            "ClassName",
            "MethodName",
            "FieldName",
            "UnusedVariable",
            "UnusedImport",
        )

        /**
         * Check if a rule is supported by AST-aware positioning.
         */
        fun isSupported(ruleName: String): Boolean = ruleName in SUPPORTED_RULES
    }

    /**
     * Calculate precise range for a violation using AST lookup.
     *
     * @param violation The CodeNarc violation
     * @return Pair of (startColumn, endColumn) in 0-based LSP coordinates,
     *         or null if AST lookup fails or rule is unsupported
     */
    fun calculateRange(violation: Violation): Pair<Int, Int>? = calculateRange(violation, null, null)

    /** Calculate columns in the original document line rather than CodeNarc's trimmed snippet. */
    internal fun calculateRangeInSource(
        violation: Violation,
        sourceLine: String,
        tokens: LineTokenView = LineTokenView.forLine(sourceLine),
    ): Pair<Int, Int>? = calculateRange(violation, sourceLine, tokens)

    private fun calculateRange(violation: Violation, originalLine: String?, tokens: LineTokenView?): Pair<Int, Int>? {
        val ruleName = violation.rule.name
        if (!isSupported(ruleName)) {
            return null
        }

        return when (ruleName) {
            "ClassName" -> calculateClassNameRange(violation, originalLine, tokens)
            "MethodName" -> calculateMethodNameRange(violation, originalLine, tokens)
            "FieldName" -> calculateFieldNameRange(violation, originalLine, tokens)
            "UnusedVariable" -> calculateUnusedVariableRange(violation, originalLine, tokens)
            "UnusedImport" -> calculateUnusedImportRange(violation, originalLine, tokens)
            else -> null
        }
    }

    private fun calculateClassNameRange(
        violation: Violation,
        originalLine: String?,
        tokens: LineTokenView?,
    ): Pair<Int, Int>? {
        val lineNumber = violation.lineNumber ?: return null
        val classNode = nodeFinder.findClassAtLine(lineNumber) ?: return null
        val sourceLine = originalLine ?: violation.sourceLine ?: return null

        // Get the simple class name (without package and outer class prefix)
        val className = classNode.nameWithoutPackage.substringAfterLast('$')

        return findDeclarationIdentifier(sourceLine, className, tokens ?: LineTokenView.forLine(sourceLine))
    }

    private fun calculateMethodNameRange(
        violation: Violation,
        originalLine: String?,
        tokens: LineTokenView?,
    ): Pair<Int, Int>? {
        val lineNumber = violation.lineNumber ?: return null
        val methodNode = nodeFinder.findMethodAtLine(lineNumber) ?: return null
        val sourceLine = originalLine ?: violation.sourceLine ?: return null

        return findDeclarationIdentifier(sourceLine, methodNode.name, tokens ?: LineTokenView.forLine(sourceLine))
    }

    private fun calculateFieldNameRange(
        violation: Violation,
        originalLine: String?,
        tokens: LineTokenView?,
    ): Pair<Int, Int>? {
        val lineNumber = violation.lineNumber ?: return null
        val fieldNode = nodeFinder.findFieldAtLine(lineNumber) ?: return null
        val sourceLine = originalLine ?: violation.sourceLine ?: return null

        return findDeclarationIdentifier(sourceLine, fieldNode.name, tokens ?: LineTokenView.forLine(sourceLine))
    }

    private fun calculateUnusedVariableRange(
        violation: Violation,
        originalLine: String?,
        tokens: LineTokenView?,
    ): Pair<Int, Int>? {
        val lineNumber = violation.lineNumber ?: return null
        val sourceLine = originalLine ?: violation.sourceLine ?: return null

        // Extract variable name from message: "The variable [varName] in class X is not used"
        val varName = violation.message?.let { extractBracketedValue(it, "variable") } ?: return null
        // Verify the variable exists at this line before highlighting
        nodeFinder.findVariableAtLine(lineNumber, varName) ?: return null

        return findDeclarationIdentifier(sourceLine, varName, tokens ?: LineTokenView.forLine(sourceLine))
    }

    private fun calculateUnusedImportRange(
        violation: Violation,
        originalLine: String?,
        tokens: LineTokenView?,
    ): Pair<Int, Int>? {
        val lineNumber = violation.lineNumber ?: return null
        val importNode = nodeFinder.findImportAtLine(lineNumber) ?: return null
        val sourceLine = originalLine ?: violation.sourceLine ?: return null
        val lineTokens = tokens ?: LineTokenView.forLine(sourceLine)

        // For imports, highlight the class name (not "import" keyword)
        val className = importNode.className
        if (className != null) {
            // Try to find just the simple class name (e.g., "List" from "java.util.List")
            val simpleName = className.substringAfterLast('.')
            return findDeclarationIdentifier(sourceLine, simpleName, lineTokens)
        }

        // For star imports, highlight the package
        val packageName = importNode.packageName?.trimEnd('.')
        if (packageName != null) {
            return findDeclarationIdentifier(sourceLine, packageName, lineTokens)
        }

        return null
    }

    /**
     * Find a declaration identifier in code on [sourceLine], skipping occurrences inside comments,
     * strings, or annotations (`/* foo */ String foo`, `@Foo class Foo`).
     */
    private fun findDeclarationIdentifier(
        sourceLine: String,
        identifier: String,
        tokens: LineTokenView,
    ): Pair<Int, Int>? {
        val annotations = annotationRanges(sourceLine, tokens)
        val index = findWordBoundaryMatch(sourceLine, identifier, tokens) { candidate ->
            annotations.none { candidate in it }
        }
        return if (index >= 0) Pair(index, index + identifier.length) else null
    }

    private fun annotationRanges(sourceLine: String, tokens: LineTokenView): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var i = 0
        while (i < sourceLine.length) {
            if (sourceLine[i] == '@' && tokens.isCodeAt(i) && !isFieldAccessAt(sourceLine, i, tokens)) {
                val end = annotationEnd(sourceLine, i, tokens)
                ranges.add(i until end)
                i = end
            } else {
                i++
            }
        }
        return ranges
    }

    private fun isFieldAccessAt(sourceLine: String, atIndex: Int, tokens: LineTokenView): Boolean {
        val prev = (atIndex - 1 downTo 0).firstOrNull { !sourceLine[it].isWhitespace() && !tokens.isInComment(it) }
        return prev != null && sourceLine[prev] == '.'
    }

    private fun annotationEnd(sourceLine: String, atIndex: Int, tokens: LineTokenView): Int {
        var i = skipWhitespaceAndComments(sourceLine, atIndex + 1, tokens)
        while (i < sourceLine.length && tokens.isCodeAt(i) && isAnnotationNameChar(sourceLine[i])) {
            i++
        }
        val afterName = skipWhitespaceAndComments(sourceLine, i, tokens)
        if (afterName < sourceLine.length && sourceLine[afterName] == '(' && tokens.isCodeAt(afterName)) {
            val closeParen = tokens.findMatchingCloseParen(sourceLine, afterName)
            return if (closeParen >= 0) closeParen + 1 else sourceLine.length
        }
        return i
    }

    private fun isAnnotationNameChar(ch: Char): Boolean = Character.isJavaIdentifierPart(ch) || ch == '.'

    private fun skipWhitespaceAndComments(sourceLine: String, from: Int, tokens: LineTokenView): Int {
        var i = from
        while (i < sourceLine.length && (sourceLine[i].isWhitespace() || tokens.isInComment(i))) {
            i++
        }
        return i
    }
}
