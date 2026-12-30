// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codenarc.rule.Violation

/**
 * Calculates precise LSP ranges for CodeNarc violations by using the violation's
 * sourceLine and message to find exact column positions.
 *
 * This is inspired by npm-groovy-lint's approach of defining rule-specific
 * variable extractors and range calculators.
 *
 * TODO(#674): Replace heuristic-based positioning with AST-aware positioning.
 *   Current implementation uses string matching/regex which is brittle and approximate.
 *   We should leverage our parsed AST (GroovyParser) for deterministic positioning.
 *   See: https://github.com/albertocavalcante/gvy/issues/674
 */
object RuleRangeCalculator {

    private val GETTER_CALL = Regex("""\bget[A-Z]\w*\(\)""")
    private val SETTER_CALL_START = Regex("""\bset[A-Z]\w*\(""")
    private val SINGLE_QUOTED = Regex("""'([^']*)'""")
    private val DOUBLE_QUOTED = Regex(""""([^"]*)"""")

    /**
     * Calculate the range (start and end columns) for a violation.
     *
     * @param violation The CodeNarc violation
     * @param fallbackLine The source line from the file (used if violation.sourceLine is null)
     * @return Pair of (startColumn, endColumn) in 0-based LSP coordinates
     */
    fun calculateRange(violation: Violation, fallbackLine: String): Pair<Int, Int> =
        calculateRangeInSource(violation, violation.sourceLine ?: fallbackLine)

    /**
     * Calculates UTF-16 columns in the original document line. CodeNarc's sourceLine can be trimmed
     * or otherwise normalized, so its offsets cannot be applied directly to the editor buffer.
     */
    internal fun calculateRangeInSource(violation: Violation, sourceLine: String): Pair<Int, Int> {
        val ruleName = violation.rule.name
        val message = violation.message ?: ""

        return when (ruleName) {
            // Unnecessary code rules
            "UnnecessarySemicolon" -> calculateUnnecessarySemicolonRange(sourceLine)
            "UnnecessaryPublicModifier" -> findKeywordOrDefault(sourceLine, "public")
            "UnnecessaryDefInVariableDeclaration",
            "UnnecessaryDefInMethodDeclaration",
            "UnnecessaryDefInFieldDeclaration",
            -> findKeywordOrDefault(sourceLine, "def")
            "UnnecessaryGString" -> calculateGStringRange(sourceLine, message)
            "UnnecessaryDotClass" -> DotClassRangeCalculator(sourceLine).calculateRange(message, 0)

            // Unused code rules
            "UnusedVariable" -> calculateBracketedIdentifierRange(sourceLine, message, "variable")
            "UnusedPrivateField" -> calculateBracketedIdentifierRange(sourceLine, message, "field")
            "UnusedPrivateMethod" -> calculateBracketedIdentifierRange(sourceLine, message, "method")
            "UnusedImport",
            "DuplicateImport",
            "UnnecessaryGroovyImport",
            "LineLength",
            -> calculateFullLineRange(sourceLine)

            // Formatting rules
            "TrailingWhitespace" -> calculateTrailingWhitespaceRange(sourceLine)
            "Indentation" -> calculateIndentationRange(sourceLine)
            "SpaceAfterComma" -> calculateCommaRange(sourceLine)
            "SpaceBeforeOpeningBrace",
            "SpaceAfterOpeningBrace",
            -> findCharRangeOrDefault(sourceLine, '{')
            "SpaceBeforeClosingBrace",
            "SpaceAfterClosingBrace",
            -> findCharRangeOrDefault(sourceLine, '}')
            "SpaceInsideParentheses" -> calculateOpeningParenthesisRange(sourceLine)
            "SpaceAroundClosureArrow",
            "ClosureStatementOnOpeningLineOfMultipleLineClosure",
            -> calculateClosureArrowRange(sourceLine)
            "BlockEndsWithBlankLine",
            "BlockStartsWithBlankLine",
            "ClassEndsWithBlankLine",
            "ClassStartsWithBlankLine",
            -> calculateEmptyLineRange(sourceLine)
            "BracesForClass", "EmptyClass" -> findKeywordOrDefault(sourceLine, "class")
            "BracesForMethod", "EmptyMethod" -> findKeywordOrDefault(sourceLine, "def")
            "BracesForIfElse", "EmptyIfStatement" -> findKeywordOrDefault(sourceLine, "if")
            "BracesForLoop" -> calculateLoopKeywordRange(sourceLine)
            "BracesForTryCatchFinally" -> calculateTryCatchFinallyKeywordRange(sourceLine, message)
            "MissingBlankLineAfterImports",
            "MissingBlankLineAfterPackage",
            -> calculateDefaultRange(sourceLine)

            // Naming convention rules
            "ClassName" -> calculateNameViolationRange(sourceLine, message, "class")
            "MethodName" -> calculateNameViolationRange(sourceLine, message, "method")
            "VariableName" -> calculateNameViolationRange(sourceLine, message, "variable")
            "FieldName" -> calculateNameViolationRange(sourceLine, message, "field")
            "ParameterName" -> calculateNameViolationRange(sourceLine, message, "parameter")
            "PropertyName" -> calculateNameViolationRange(sourceLine, message, "property")
            "PackageName" -> calculatePackageNameRange(sourceLine, message)

            // Basic rules
            "EmptyElseBlock" -> findKeywordOrDefault(sourceLine, "else")
            "EmptyTryBlock" -> findKeywordOrDefault(sourceLine, "try")
            "EmptyCatchBlock" -> findKeywordOrDefault(sourceLine, "catch")
            "EmptyFinallyBlock" -> findKeywordOrDefault(sourceLine, "finally")
            "EmptyForStatement" -> findKeywordOrDefault(sourceLine, "for")
            "EmptyWhileStatement" -> findKeywordOrDefault(sourceLine, "while")
            "EmptySwitchStatement" -> findKeywordOrDefault(sourceLine, "switch")
            "EmptySynchronizedStatement" -> findKeywordOrDefault(sourceLine, "synchronized")

            // Groovyism rules
            "GStringExpressionWithinString" -> calculateGStringRange(sourceLine, message)
            "ExplicitCallToEqualsMethod" -> calculateMethodCallRange(sourceLine, "equals")
            "ExplicitCallToCompareToMethod" -> calculateMethodCallRange(sourceLine, "compareTo")
            "UnnecessaryGetter" -> calculateUnnecessaryGetterRange(sourceLine, message)
            "UnnecessarySetter" -> calculateUnnecessarySetterRange(sourceLine, message)
            "GetterMethodCouldBeProperty" -> calculateGetterNameRange(sourceLine, message)

            // Exception rules
            "CatchException" -> findIdentifierInLine(sourceLine, "Exception")
            "CatchThrowable" -> findIdentifierInLine(sourceLine, "Throwable")
            "ThrowException", "ThrowRuntimeException" -> findKeywordOrDefault(sourceLine, "throw")
            "CatchNullPointerException" -> findIdentifierInLine(sourceLine, "NullPointerException")

            else -> calculateDefaultRange(sourceLine)
        }
    }

    private fun calculateUnnecessarySemicolonRange(sourceLine: String): Pair<Int, Int> {
        val semicolonIndex = sourceLine.lastIndexOf(';')
        return if (semicolonIndex >= 0) {
            Pair(semicolonIndex, semicolonIndex + 1)
        } else {
            calculateDefaultRange(sourceLine)
        }
    }

    private fun calculateBracketedIdentifierRange(
        sourceLine: String,
        message: String,
        keyword: String,
    ): Pair<Int, Int> {
        val name = extractBracketedValue(message, keyword)
        return if (name != null) findIdentifierInLine(sourceLine, name) else calculateDefaultRange(sourceLine)
    }

    /** Find GString (double-quoted string) in the line, properly skipping backslash-escaped pairs (including `\\`). */
    private fun calculateGStringRange(sourceLine: String, message: String): Pair<Int, Int> {
        val stringContent = extractQuotedValue(message)
        if (stringContent != null) {
            val index = sourceLine.indexOf("\"$stringContent\"")
            if (index >= 0) {
                return Pair(index, index + stringContent.length + 2)
            }
        }

        val startQuote = sourceLine.indexOf('"')
        if (startQuote >= 0) {
            var i = startQuote + 1
            while (i < sourceLine.length) {
                when (sourceLine[i]) {
                    '\\' -> i += 2
                    '"' -> return Pair(startQuote, i + 1)
                    else -> i++
                }
            }
        }

        return calculateDefaultRange(sourceLine)
    }

    /** Prefers the first match whose text the violation message names; otherwise the first match. */
    private fun pickMatch(matches: Sequence<MatchResult>, message: String): MatchResult? {
        var first: MatchResult? = null
        for (match in matches) {
            if (first == null) first = match
            if (message.contains(match.value)) return match
        }
        return first
    }

    /** Range of the first zero-argument getter call, e.g. `getName()`, so the quick fix sees the whole call. */
    private fun calculateUnnecessaryGetterRange(sourceLine: String, message: String): Pair<Int, Int> {
        val match = pickMatch(GETTER_CALL.findAll(sourceLine), message) ?: return calculateDefaultRange(sourceLine)
        return Pair(match.range.first, match.range.last + 1)
    }

    /** Range of the first setter call, from `setXxx(` through its balanced closing parenthesis. */
    private fun calculateUnnecessarySetterRange(sourceLine: String, message: String): Pair<Int, Int> {
        val match = pickMatch(SETTER_CALL_START.findAll(sourceLine), message)
            ?: return calculateDefaultRange(sourceLine)
        var depth = 0
        var quote: Char? = null
        var index = match.range.last // the opening parenthesis
        while (index < sourceLine.length) {
            val c = sourceLine[index]
            when {
                quote != null -> {
                    if (c == '\\') {
                        index++
                    } else if (c == quote) {
                        quote = null
                    }
                }
                c == '\'' || c == '"' -> quote = c
                c == '(' -> depth++
                c == ')' -> {
                    depth--
                    if (depth == 0) return Pair(match.range.first, index + 1)
                }
            }
            index++
        }
        return calculateDefaultRange(sourceLine)
    }

    private fun extractQuotedValue(message: String): String? = SINGLE_QUOTED.find(message)?.groupValues?.getOrNull(1)
        ?: DOUBLE_QUOTED.find(message)?.groupValues?.getOrNull(1)

    private fun calculateMethodCallRange(sourceLine: String, methodName: String): Pair<Int, Int> {
        val dotMethod = ".$methodName"
        val index = sourceLine.indexOf(dotMethod)
        return if (index >= 0) {
            Pair(index, index + dotMethod.length)
        } else {
            findIdentifierInLine(sourceLine, methodName)
        }
    }

    private fun calculateGetterNameRange(sourceLine: String, message: String): Pair<Int, Int> {
        val methodName = extractBracketedValue(message, "method")
        return if (methodName != null) {
            findIdentifierInLine(sourceLine, methodName)
        } else {
            findIdentifierAfterKeyword(sourceLine, "def")
        }
    }
}

/** Default range: find first word or highlight from first non-whitespace without allocating substrings. */
internal fun calculateDefaultRange(sourceLine: String): Pair<Int, Int> {
    val startIndex = sourceLine.indexOfFirst { !it.isWhitespace() }
    if (startIndex < 0) return Pair(0, 0)

    var endIndex = startIndex
    while (endIndex < sourceLine.length) {
        val c = sourceLine[endIndex]
        if (c.isWhitespace() || c in "(){}[].,;:") break
        endIndex++
    }
    return if (endIndex > startIndex) {
        Pair(startIndex, endIndex)
    } else {
        Pair(startIndex, sourceLine.length)
    }
}

/** Extract value in brackets after a keyword, e.g. `"The variable [varName]"` -> `"varName"`. */
internal fun extractBracketedValue(message: String, keyword: String): String? {
    val prefix = "The $keyword ["
    val start = message.indexOf(prefix, ignoreCase = true)
    if (start < 0) return null
    val valueStart = start + prefix.length
    val valueEnd = message.indexOf(']', startIndex = valueStart)
    return if (valueEnd > valueStart) message.substring(valueStart, valueEnd) else null
}

/** Find an identifier in the source line and return its range. */
internal fun findIdentifierInLine(sourceLine: String, identifier: String): Pair<Int, Int> {
    val boundaryMatch = findWordBoundaryMatch(sourceLine, identifier)
    return if (boundaryMatch >= 0) {
        Pair(boundaryMatch, boundaryMatch + identifier.length)
    } else {
        val index = sourceLine.indexOf(identifier)
        if (index >= 0) Pair(index, index + identifier.length) else calculateDefaultRange(sourceLine)
    }
}

/** Find a keyword in the source line and return its range, or null if not found. */
internal fun findKeywordInLine(sourceLine: String, keyword: String): Pair<Int, Int>? {
    val index = findWordBoundaryMatch(sourceLine, keyword)
    return if (index >= 0) Pair(index, index + keyword.length) else null
}

/** Find a keyword or fall back to [calculateDefaultRange]. */
internal fun findKeywordOrDefault(sourceLine: String, keyword: String): Pair<Int, Int> =
    findKeywordInLine(sourceLine, keyword) ?: calculateDefaultRange(sourceLine)

/** Find the first occurrence of [target] character or fall back to [calculateDefaultRange]. */
internal fun findCharRangeOrDefault(sourceLine: String, target: Char): Pair<Int, Int> {
    val index = sourceLine.indexOf(target)
    return if (index >= 0) Pair(index, index + 1) else calculateDefaultRange(sourceLine)
}

/** Zero-allocation equivalent of `Regex("\\b" + Regex.escape(target) + "\\b").find(sourceLine)`. */
internal fun findWordBoundaryMatch(sourceLine: String, target: String): Int {
    if (target.isEmpty()) return -1
    val startsWithWord = isAsciiWordChar(target[0])
    val endsWithWord = isAsciiWordChar(target[target.lastIndex])
    var searchFrom = 0
    var matchIndex = -1
    while (matchIndex < 0 && searchFrom <= sourceLine.length - target.length) {
        val index = sourceLine.indexOf(target, startIndex = searchFrom)
        if (index < 0) break
        val prevIsWord = index > 0 && isAsciiWordChar(sourceLine[index - 1])
        val end = index + target.length
        val nextIsWord = end < sourceLine.length && isAsciiWordChar(sourceLine[end])
        if (prevIsWord != startsWithWord && nextIsWord != endsWithWord) {
            matchIndex = index
        } else {
            searchFrom = index + 1
        }
    }
    return matchIndex
}

private fun isAsciiWordChar(c: Char): Boolean = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'
