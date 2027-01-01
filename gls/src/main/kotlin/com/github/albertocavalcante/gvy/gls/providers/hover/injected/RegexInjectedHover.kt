// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CodeFence
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SemanticNote
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import org.eclipse.lsp4j.Range
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

private const val MAX_PREVIEW_LENGTH = 256
private const val MAX_NAMED_GROUPS = 6
private const val MAX_ERROR_MESSAGE_LENGTH = 160
private const val MAX_REGEX_NESTING_DEPTH = 64
private const val MAX_RAW_EXPANSION_FACTOR = 6
private val WHITESPACE_RUN_REGEX = Regex("""\s+""")

private val EMBEDDED_FLAG_NAMES = mapOf(
    'i' to "case-insensitive",
    'm' to "multiline",
    's' to "dotall",
    'x' to "comments",
    'u' to "unicode-case",
)

/**
 * Injected hover provider for Groovy regex literals:
 * - Pattern operator `~/.../` (or `~'...'` / `~"..."`)
 * - Slashy (`/.../`) and dollar-slashy (`$/.../$`) literals
 * - RHS string literals of Groovy regex operators (`=~`, `==~`)
 *
 * Performs syntax compilation ONLY (bounded by length and nesting depth) and never
 * executes pattern matching against any input.
 */
object RegexInjectedHover : InjectedHoverProvider {
    const val MAX_REGEX_PATTERN_LENGTH = 1024

    override suspend fun provideHover(context: InjectedHoverContext): HoverModel? {
        if (context.isInComment) return null
        val target = resolveRegexTarget(context) ?: return null
        val range = Range(
            context.textIndex.positionOf(target.rangeStart),
            context.textIndex.positionOf(target.rangeEnd),
        )
        return buildRegexHoverModel(target, range)
    }
}

private data class RegexTarget(
    val rangeStart: Int,
    val rangeEnd: Int,
    val preview: String,
    val pattern: String?,
)

private data class RegexScanResult(
    val exceedsMaxDepth: Boolean,
    val namedGroups: List<String>,
    val flags: List<String>,
)

private fun resolveRegexTarget(context: InjectedHoverContext): RegexTarget? {
    val source = context.sourceText
    val literal = when {
        context.isInString -> extractEnclosingStringLiteral(context)
        source.getOrNull(context.utf16Offset) == '~' -> findLiteralAfterTilde(context, context.utf16Offset)
        else -> null
    } ?: return null

    val preceding = classifyPrecedingOperator(context, literal.start)
    val isIntrinsicRegex = literal.delimiter == StringDelimiterKind.SLASHY ||
        literal.delimiter == StringDelimiterKind.DOLLAR_SLASHY
    val isPartialOperand = hasOperandContinuation(context, literal.end) ||
        (preceding == PrecedingOp.None && isPrecededByPlus(context, literal.start))
    if ((!isIntrinsicRegex && preceding == PrecedingOp.None) || isPartialOperand) return null

    val rangeStart = if (preceding is PrecedingOp.UnaryTilde) preceding.offset else literal.start
    val rawLimit = RegexInjectedHover.MAX_REGEX_PATTERN_LENGTH * MAX_RAW_EXPANSION_FACTOR
    return if (literal.rawInnerLength > rawLimit) {
        val preview = sliceBoundedPreview(source, rangeStart, literal.end, MAX_PREVIEW_LENGTH)
        RegexTarget(rangeStart, literal.end, preview, pattern = null)
    } else {
        val pattern = literal.unescapedContent(source)
        val preview = if (isIntrinsicRegex) {
            sliceBoundedPreview(source, rangeStart, literal.end, MAX_PREVIEW_LENGTH)
        } else {
            truncateText(pattern, MAX_PREVIEW_LENGTH)
        }
        RegexTarget(rangeStart, literal.end, preview, pattern)
    }
}

private fun hasOperandContinuation(context: InjectedHoverContext, literalEnd: Int): Boolean {
    val source = context.sourceText
    var i = literalEnd
    while (i < source.length && (source[i] == ' ' || source[i] == '\t')) i++
    if (i >= source.length || !isCodeOffset(context, i)) return false
    return when (source[i]) {
        '+', '.', '[' -> true
        '?', '*' -> source.getOrNull(i + 1) == '.' && isCodeOffset(context, i + 1)
        else -> false
    }
}

private fun isPrecededByPlus(context: InjectedHoverContext, literalStart: Int): Boolean {
    val source = context.sourceText
    var i = literalStart - 1
    while (i >= 0 && source[i].isWhitespace()) i--
    return i >= 0 && source[i] == '+' && isCodeOffset(context, i)
}

private fun findLiteralAfterTilde(context: InjectedHoverContext, tildeOffset: Int): ExtractedStringLiteral? {
    val source = context.sourceText
    if (!isCodeOffset(context, tildeOffset) || (tildeOffset > 0 && source[tildeOffset - 1] == '=')) return null
    var i = tildeOffset + 1
    while (i < source.length && (source[i] == ' ' || source[i] == '\t')) i++
    return extractStringLiteralAt(context, i)
}

private sealed interface PrecedingOp {
    data object None : PrecedingOp
    data object RegexBinary : PrecedingOp
    data class UnaryTilde(val offset: Int) : PrecedingOp
}

private fun classifyPrecedingOperator(context: InjectedHoverContext, literalStart: Int): PrecedingOp {
    val source = context.sourceText
    var i = literalStart - 1
    var crossedNewline = false
    while (i >= 0 && source[i].isWhitespace()) {
        if (source[i] == '\n' || source[i] == '\r') crossedNewline = true
        i--
    }
    if (i < 0 || source[i] != '~' || !isCodeOffset(context, i)) return PrecedingOp.None
    val isBinaryRegexOp = i > 0 && source[i - 1] == '=' && isCodeOffset(context, i - 1)
    return when {
        isBinaryRegexOp -> PrecedingOp.RegexBinary
        !crossedNewline -> PrecedingOp.UnaryTilde(i)
        else -> PrecedingOp.None
    }
}

private fun buildRegexHoverModel(target: RegexTarget, range: Range): HoverModel {
    val pattern = target.pattern
    if (pattern == null || pattern.length > RegexInjectedHover.MAX_REGEX_PATTERN_LENGTH) {
        return skippedValidationCard(
            target.preview,
            "Validation skipped (pattern exceeds ${RegexInjectedHover.MAX_REGEX_PATTERN_LENGTH} chars)",
            range,
        )
    }
    val scan = RegexPatternScanner.scan(pattern, MAX_REGEX_NESTING_DEPTH)
    if (scan.exceedsMaxDepth) {
        return skippedValidationCard(
            target.preview,
            "Validation skipped (pattern nesting exceeds $MAX_REGEX_NESTING_DEPTH levels)",
            range,
        )
    }
    return compileAndBuildCard(target.preview, pattern, scan, range)
}

private fun compileAndBuildCard(preview: String, pattern: String, scan: RegexScanResult, range: Range): HoverModel {
    val compiled = try {
        Pattern.compile(pattern)
    } catch (e: PatternSyntaxException) {
        return HoverModel(
            kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("invalid regex", BadgeTone.WARNING))),
            signature = SignatureBlock(preview, language = "regex"),
            semanticNotes = listOf(SemanticNote("Syntax error", sanitizePatternError(e))),
            range = range,
        )
    }

    val groupCount = compiled.matcher("").groupCount()
    val notes = buildList {
        add(SemanticNote("Status", formatValidStatus(groupCount, scan.namedGroups)))
        if (scan.flags.isNotEmpty()) {
            add(SemanticNote("Flags", scan.flags.joinToString(", ")))
        }
    }
    return HoverModel(
        kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("regex", BadgeTone.TYPE_ACCENT))),
        signature = SignatureBlock(preview, language = "regex"),
        semanticNotes = notes,
        range = range,
    )
}

private fun skippedValidationCard(preview: String, reason: String, range: Range): HoverModel = HoverModel(
    kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
    provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("regex", BadgeTone.TYPE_ACCENT))),
    signature = SignatureBlock(preview, language = "regex"),
    semanticNotes = listOf(SemanticNote("Status", reason)),
    range = range,
)

private fun formatValidStatus(groupCount: Int, namedGroups: List<String>): String = when {
    namedGroups.isNotEmpty() -> {
        val shown = namedGroups.take(MAX_NAMED_GROUPS).joinToString(", ") { CodeFence.inlineCode(it) }
        val extra = (namedGroups.size - MAX_NAMED_GROUPS).takeIf { it > 0 }?.let { ", +$it more" }.orEmpty()
        "Valid regex · groups: $shown$extra"
    }
    groupCount == 1 -> "Valid regex · 1 capturing group"
    groupCount > 1 -> "Valid regex · $groupCount capturing groups"
    else -> "Valid regex"
}

private fun sanitizePatternError(exception: PatternSyntaxException): String {
    val rawDesc = exception.description ?: exception.message ?: "Invalid regular expression"
    val collapsed = WHITESPACE_RUN_REGEX.replace(rawDesc.trim(), " ")
    val bounded = truncateText(collapsed, MAX_ERROR_MESSAGE_LENGTH)
    val safe = CodeFence.sanitizeBand1Markdown(bounded)
    return if (exception.index >= 0) "$safe near index ${exception.index}" else safe
}

private fun truncateText(text: String, maxLength: Int): String =
    if (text.length > maxLength) "${text.take(maxLength)}…" else text

/**
 * Single-pass Java regex scanner shared by the nesting-depth guard and metadata extraction.
 *
 * Tracks escapes (`\Q...\E`), nested character classes (`charClassDepth`), and scoped `(?x)` /
 * `(?-x)` / `(?x:...)` / `(?-x:...)` COMMENTS mode so unescaped `# ...` comments (outside
 * escapes and quoted sections) never spoof named groups, flags, or nesting depth.
 */
private object RegexPatternScanner {

    private data class ParsedFlags(
        val endIndex: Int,
        val isScopedGroup: Boolean,
        val enabledFlags: List<String>,
        val commentsModeOverride: Boolean?,
    )

    private class State(val maxDepth: Int) {
        var commentsMode: Boolean = false
        var charClassDepth: Int = 0
        val groupCommentsStack = ArrayDeque<Boolean>()
        val namedGroups = LinkedHashSet<String>()
        val flags = LinkedHashSet<String>()

        fun exceedsDepth(): Boolean = groupCommentsStack.size > maxDepth || charClassDepth > maxDepth

        fun pushGroup() {
            groupCommentsStack.addLast(commentsMode)
        }

        fun popGroup() {
            if (groupCommentsStack.isNotEmpty()) {
                commentsMode = groupCommentsStack.removeLast()
            }
        }
    }

    fun scan(pattern: String, maxDepth: Int): RegexScanResult {
        val state = State(maxDepth)
        var i = 0
        while (i < pattern.length) {
            i = step(pattern, i, state)
            if (state.exceedsDepth()) {
                return RegexScanResult(exceedsMaxDepth = true, namedGroups = emptyList(), flags = emptyList())
            }
        }
        return RegexScanResult(
            exceedsMaxDepth = false,
            namedGroups = state.namedGroups.toList(),
            flags = state.flags.toList(),
        )
    }

    private fun step(pattern: String, index: Int, state: State): Int {
        val ch = pattern[index]
        return when {
            ch == '\\' -> advanceEscape(pattern, index)
            // In Java Pattern.COMMENTS (`(?x)`), unescaped `#` starts a line comment even inside `[...]`.
            state.commentsMode && ch == '#' -> skipRegexCommentLine(pattern, index)
            state.charClassDepth > 0 -> stepInsideCharClass(pattern, index, ch, state)
            ch == '[' -> {
                state.charClassDepth = 1
                advanceCharClassStart(pattern, index)
            }
            ch == '(' -> stepOpenParen(pattern, index, state)
            ch == ')' -> {
                state.popGroup()
                index + 1
            }
            else -> index + 1
        }
    }

    private fun stepInsideCharClass(pattern: String, index: Int, ch: Char, state: State): Int = when (ch) {
        '[' -> {
            state.charClassDepth++
            advanceCharClassStart(pattern, index)
        }
        ']' -> {
            state.charClassDepth--
            index + 1
        }
        else -> index + 1
    }

    private fun stepOpenParen(pattern: String, openIndex: Int, state: State): Int {
        if (pattern.getOrNull(openIndex + 1) != '?') {
            state.pushGroup()
            return openIndex + 1
        }
        val afterQuestion = openIndex + 2
        if (pattern.getOrNull(afterQuestion) == '<') {
            state.pushGroup()
            return parseNamedGroup(pattern, afterQuestion + 1, state.namedGroups)
        }
        val parsedFlags = parseEmbeddedFlags(pattern, afterQuestion)
        if (parsedFlags != null) {
            if (parsedFlags.isScopedGroup) state.pushGroup()
            state.flags.addAll(parsedFlags.enabledFlags)
            parsedFlags.commentsModeOverride?.let { state.commentsMode = it }
            return parsedFlags.endIndex
        }
        state.pushGroup()
        return afterQuestion
    }

    private fun advanceEscape(pattern: String, slashIndex: Int): Int {
        if (slashIndex + 1 >= pattern.length) return pattern.length
        if (pattern[slashIndex + 1] == 'Q') {
            val quoteEnd = pattern.indexOf("\\E", slashIndex + 2)
            return if (quoteEnd < 0) pattern.length else quoteEnd + 2
        }
        return slashIndex + 2
    }

    private fun advanceCharClassStart(pattern: String, openBracket: Int): Int {
        var i = openBracket + 1
        if (i < pattern.length && pattern[i] == '^') i++
        if (i < pattern.length && pattern[i] == ']') i++
        return i
    }

    private fun skipRegexCommentLine(pattern: String, hashIndex: Int): Int {
        var i = hashIndex + 1
        while (i < pattern.length && pattern[i] != '\n' && pattern[i] != '\r') i++
        return if (i < pattern.length) i + 1 else pattern.length
    }

    private fun parseNamedGroup(pattern: String, nameStart: Int, namedGroups: MutableSet<String>): Int {
        val first = pattern.getOrNull(nameStart) ?: return nameStart
        // Lookbehinds `(?<=...)` and `(?<!...)` are not named capturing groups.
        if (first == '=' || first == '!') return nameStart + 1
        val closeAngle = pattern.indexOf('>', nameStart)
        if (closeAngle <= nameStart) return nameStart
        val name = pattern.substring(nameStart, closeAngle)
        if (name.all { it.isLetterOrDigit() }) {
            namedGroups += name
        }
        return closeAngle + 1
    }

    private fun parseEmbeddedFlags(pattern: String, start: Int): ParsedFlags? {
        var i = start
        var negating = false
        var sawFlagOrDash = false
        val discovered = mutableListOf<String>()
        var commentsOverride: Boolean? = null

        while (i < pattern.length) {
            val ch = pattern[i]
            when {
                ch == ')' || ch == ':' -> {
                    val isValid = sawFlagOrDash || ch == ':'
                    return if (isValid) {
                        ParsedFlags(i + 1, isScopedGroup = ch == ':', discovered, commentsOverride)
                    } else {
                        null
                    }
                }
                ch == '-' -> {
                    negating = true
                    sawFlagOrDash = true
                    i++
                }
                ch in EMBEDDED_FLAG_NAMES || ch == 'd' || ch == 'U' -> {
                    sawFlagOrDash = true
                    if (!negating) EMBEDDED_FLAG_NAMES[ch]?.let(discovered::add)
                    if (ch == 'x') commentsOverride = !negating
                    i++
                }
                else -> return null
            }
        }
        return null
    }
}
