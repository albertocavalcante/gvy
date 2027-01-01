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

    private val KEYWORD_RULES = mapOf(
        "BracesForClass" to "class",
        "EmptyClass" to "class",
        "BracesForMethod" to "def",
        "EmptyMethod" to "def",
        "BracesForIfElse" to "if",
        "EmptyIfStatement" to "if",
        "EmptyElseBlock" to "else",
        "EmptyTryBlock" to "try",
        "EmptyCatchBlock" to "catch",
        "EmptyFinallyBlock" to "finally",
        "EmptyForStatement" to "for",
        "EmptyWhileStatement" to "while",
        "EmptySwitchStatement" to "switch",
        "EmptySynchronizedStatement" to "synchronized",
        "ThrowException" to "throw",
        "ThrowRuntimeException" to "throw",
    )

    private val UNNECESSARY_DEF_RULES = setOf(
        "UnnecessaryDefInVariableDeclaration",
        "UnnecessaryDefInMethodDeclaration",
        "UnnecessaryDefInFieldDeclaration",
    )

    private val IDENTIFIER_RULES = mapOf(
        "CatchException" to "Exception",
        "CatchThrowable" to "Throwable",
        "CatchNullPointerException" to "NullPointerException",
    )

    private val NAMING_RULES = mapOf(
        "ClassName" to "class",
        "MethodName" to "method",
        "VariableName" to "variable",
        "FieldName" to "field",
        "ParameterName" to "parameter",
        "PropertyName" to "property",
    )

    private val UNUSED_IDENTIFIER_RULES = mapOf(
        "UnusedVariable" to "variable",
        "UnusedPrivateField" to "field",
        "UnusedPrivateMethod" to "method",
    )

    private val METHOD_CALL_RULES = mapOf(
        "ExplicitCallToEqualsMethod" to "equals",
        "ExplicitCallToCompareToMethod" to "compareTo",
    )

    private val CHAR_RULES = mapOf(
        "SpaceBeforeOpeningBrace" to '{',
        "SpaceAfterOpeningBrace" to '{',
        "SpaceBeforeClosingBrace" to '}',
        "SpaceAfterClosingBrace" to '}',
    )

    private val FULL_LINE_RULES = setOf(
        "UnusedImport",
        "DuplicateImport",
        "UnnecessaryGroovyImport",
        "LineLength",
    )

    private val EMPTY_LINE_RULES = setOf(
        "BlockEndsWithBlankLine",
        "BlockStartsWithBlankLine",
        "ClassEndsWithBlankLine",
        "ClassStartsWithBlankLine",
    )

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
    internal fun calculateRangeInSource(
        violation: Violation,
        sourceLine: String,
        tokens: LineTokenView = LineTokenView.forLine(sourceLine),
    ): Pair<Int, Int> {
        val ruleName = violation.rule.name
        val message = violation.message ?: ""

        return calculateMappedRuleRange(ruleName, sourceLine, message, tokens)
            ?: calculateFormattingRuleRange(ruleName, sourceLine, message, tokens)
            ?: when (ruleName) {
                "UnnecessaryPublicModifier" ->
                    ModifierRangeCalculator.calculatePublicModifierRange(sourceLine, message, tokens)
                in UNNECESSARY_DEF_RULES ->
                    ModifierRangeCalculator.calculateUnnecessaryDefRange(ruleName, sourceLine, message, tokens)
                "UnnecessarySemicolon" -> calculateUnnecessarySemicolonRange(sourceLine, tokens)
                "UnnecessaryGString",
                "GStringExpressionWithinString",
                -> calculateGStringRange(sourceLine, message, tokens)
                "UnnecessaryDotClass" -> DotClassRangeCalculator(sourceLine).calculateRange(message, 0)
                "PackageName" -> calculatePackageNameRange(sourceLine, message, tokens)
                "UnnecessaryGetter" -> calculateUnnecessaryGetterRange(sourceLine, message, tokens)
                "UnnecessarySetter" -> calculateUnnecessarySetterRange(sourceLine, message, tokens)
                "GetterMethodCouldBeProperty" -> calculateGetterNameRange(sourceLine, message, tokens)
                else -> calculateDefaultRange(sourceLine)
            }
    }

    private fun calculateMappedRuleRange(
        ruleName: String,
        sourceLine: String,
        message: String,
        tokens: LineTokenView,
    ): Pair<Int, Int>? = when {
        ruleName in KEYWORD_RULES -> findKeywordOrDefault(sourceLine, KEYWORD_RULES.getValue(ruleName), tokens)
        ruleName in IDENTIFIER_RULES -> findIdentifierInLine(sourceLine, IDENTIFIER_RULES.getValue(ruleName), tokens)
        ruleName in NAMING_RULES ->
            calculateNameViolationRange(sourceLine, message, NAMING_RULES.getValue(ruleName), tokens)
        ruleName in UNUSED_IDENTIFIER_RULES ->
            extractBracketedValue(message, UNUSED_IDENTIFIER_RULES.getValue(ruleName))
                ?.let { findIdentifierInLine(sourceLine, it, tokens) }
                ?: calculateDefaultRange(sourceLine)
        ruleName in METHOD_CALL_RULES ->
            calculateMethodCallRange(sourceLine, METHOD_CALL_RULES.getValue(ruleName), tokens)
        ruleName in CHAR_RULES -> findCharRangeOrDefault(sourceLine, CHAR_RULES.getValue(ruleName), tokens)
        ruleName in FULL_LINE_RULES -> calculateFullLineRange(sourceLine)
        ruleName in EMPTY_LINE_RULES -> calculateEmptyLineRange(sourceLine)
        else -> null
    }

    private fun calculateUnnecessarySemicolonRange(sourceLine: String, tokens: LineTokenView): Pair<Int, Int> {
        val semicolonIndex = (sourceLine.lastIndex downTo 0).firstOrNull {
            sourceLine[it] == ';' && tokens.isCodeAt(it)
        } ?: -1
        return if (semicolonIndex >= 0) {
            Pair(semicolonIndex, semicolonIndex + 1)
        } else {
            calculateDefaultRange(sourceLine)
        }
    }

    /** Find GString (double-quoted string) in the line, skipping quotes inside single-quoted strings or comments. */
    private fun calculateGStringRange(sourceLine: String, message: String, tokens: LineTokenView): Pair<Int, Int> =
        tokens.findDoubleQuotedRange(sourceLine, extractQuotedValue(message)) ?: calculateDefaultRange(sourceLine)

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
    private fun calculateUnnecessaryGetterRange(
        sourceLine: String,
        message: String,
        tokens: LineTokenView,
    ): Pair<Int, Int> {
        val codeMatches = GETTER_CALL.findAll(sourceLine).filter { tokens.isCodeAt(it.range.first) }
        val match = pickMatch(codeMatches, message) ?: return calculateDefaultRange(sourceLine)
        return Pair(match.range.first, match.range.last + 1)
    }

    /** Range of the first setter call, from `setXxx(` through its balanced closing parenthesis. */
    private fun calculateUnnecessarySetterRange(
        sourceLine: String,
        message: String,
        tokens: LineTokenView,
    ): Pair<Int, Int> {
        val codeMatches = SETTER_CALL_START.findAll(sourceLine).filter { tokens.isCodeAt(it.range.first) }
        val match = pickMatch(codeMatches, message) ?: return calculateDefaultRange(sourceLine)
        val closeParen = tokens.findMatchingCloseParen(sourceLine, match.range.last)
        return if (closeParen >= 0) Pair(match.range.first, closeParen + 1) else calculateDefaultRange(sourceLine)
    }

    private fun extractQuotedValue(message: String): String? = extractDelimitedString(message, '\'')
        ?: extractDelimitedString(message, '"')
        ?: SINGLE_QUOTED.find(message)?.groupValues?.getOrNull(1)
        ?: DOUBLE_QUOTED.find(message)?.groupValues?.getOrNull(1)

    private fun extractDelimitedString(message: String, quote: Char): String? {
        val prefix = "The String $quote"
        val start = message.indexOf(prefix)
        if (start < 0) return null
        val contentStart = start + prefix.length
        val end = message.lastIndexOf("$quote can be ")
        return if (end >= contentStart) message.substring(contentStart, end) else null
    }

    private fun calculateMethodCallRange(
        sourceLine: String,
        methodName: String,
        tokens: LineTokenView,
    ): Pair<Int, Int> {
        val dotMethod = ".$methodName"
        var index = sourceLine.indexOf(dotMethod)
        while (index >= 0) {
            if (tokens.isCodeAt(index)) return Pair(index, index + dotMethod.length)
            index = sourceLine.indexOf(dotMethod, startIndex = index + 1)
        }
        return findIdentifierInLine(sourceLine, methodName, tokens)
    }

    private fun calculateGetterNameRange(sourceLine: String, message: String, tokens: LineTokenView): Pair<Int, Int> {
        val methodName = extractBracketedValue(message, "method")
        return if (methodName != null) {
            findIdentifierInLine(sourceLine, methodName, tokens)
        } else {
            findIdentifierAfterKeyword(sourceLine, "def", tokens)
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

/** Find an identifier in code on the source line and return its range. */
internal fun findIdentifierInLine(
    sourceLine: String,
    identifier: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val boundaryMatch = findWordBoundaryMatch(sourceLine, identifier, tokens)
    if (boundaryMatch >= 0) return Pair(boundaryMatch, boundaryMatch + identifier.length)

    var index = sourceLine.indexOf(identifier)
    while (index >= 0) {
        if (tokens.isCodeAt(index)) return Pair(index, index + identifier.length)
        index = sourceLine.indexOf(identifier, startIndex = index + 1)
    }
    return calculateDefaultRange(sourceLine)
}

/** Find a keyword in code on the source line and return its range, or null if not found. */
internal fun findKeywordInLine(
    sourceLine: String,
    keyword: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int>? {
    val index = findWordBoundaryMatch(sourceLine, keyword, tokens)
    return if (index >= 0) Pair(index, index + keyword.length) else null
}

/** Find a keyword in code or fall back to [calculateDefaultRange]. */
internal fun findKeywordOrDefault(
    sourceLine: String,
    keyword: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> = findKeywordInLine(sourceLine, keyword, tokens) ?: calculateDefaultRange(sourceLine)

/** Find the first code occurrence of [target] character or fall back to [calculateDefaultRange]. */
internal fun findCharRangeOrDefault(
    sourceLine: String,
    target: Char,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val index = sourceLine.indices.firstOrNull { sourceLine[it] == target && tokens.isCodeAt(it) } ?: -1
    return if (index >= 0) Pair(index, index + 1) else calculateDefaultRange(sourceLine)
}

/** Zero-allocation equivalent of `Regex("\\b" + Regex.escape(target) + "\\b").find(sourceLine)` restricted to code. */
internal fun findWordBoundaryMatch(
    sourceLine: String,
    target: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
    accept: (Int) -> Boolean = { true },
): Int {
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
        val atWordBoundary = prevIsWord != startsWithWord && nextIsWord != endsWithWord
        if (atWordBoundary && tokens.isCodeAt(index) && accept(index)) {
            matchIndex = index
        } else {
            searchFrom = index + 1
        }
    }
    return matchIndex
}

private fun isAsciiWordChar(c: Char): Boolean = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'
