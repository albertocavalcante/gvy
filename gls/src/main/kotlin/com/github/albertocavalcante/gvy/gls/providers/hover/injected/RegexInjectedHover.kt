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

private data class RegexStructure(val namedGroups: List<String>, val flags: List<String>)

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
    if (!isIntrinsicRegex && preceding == PrecedingOp.None) return null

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
    val skipReason = when {
        pattern == null || pattern.length > RegexInjectedHover.MAX_REGEX_PATTERN_LENGTH ->
            "Validation skipped (pattern exceeds ${RegexInjectedHover.MAX_REGEX_PATTERN_LENGTH} chars)"
        exceedsNestingDepth(pattern, MAX_REGEX_NESTING_DEPTH) ->
            "Validation skipped (pattern nesting exceeds $MAX_REGEX_NESTING_DEPTH levels)"
        else -> null
    }
    if (skipReason != null || pattern == null) {
        return skippedValidationCard(target.preview, skipReason.orEmpty(), range)
    }

    val compiled = try {
        Pattern.compile(pattern)
    } catch (e: PatternSyntaxException) {
        return HoverModel(
            kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("invalid regex", BadgeTone.WARNING))),
            signature = SignatureBlock(target.preview, language = "regex"),
            semanticNotes = listOf(SemanticNote("Syntax error", sanitizePatternError(e))),
            range = range,
        )
    }

    val groupCount = compiled.matcher("").groupCount()
    val structure = inspectRegexStructure(pattern)
    val notes = buildList {
        add(SemanticNote("Status", formatValidStatus(groupCount, structure.namedGroups)))
        if (structure.flags.isNotEmpty()) {
            add(SemanticNote("Flags", structure.flags.joinToString(", ")))
        }
    }
    return HoverModel(
        kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("regex", BadgeTone.TYPE_ACCENT))),
        signature = SignatureBlock(target.preview, language = "regex"),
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

private fun exceedsNestingDepth(pattern: String, maxDepth: Int): Boolean {
    var parenDepth = 0
    var charClassDepth = 0
    var i = 0
    while (i < pattern.length) {
        val ch = pattern[i]
        when {
            ch == '\\' -> i = advanceEscape(pattern, i)
            charClassDepth > 0 && ch == '[' -> {
                charClassDepth++
                i = advanceCharClassStart(pattern, i)
            }
            charClassDepth > 0 && ch == ']' -> {
                charClassDepth--
                i++
            }
            charClassDepth > 0 -> i++
            ch == '[' -> {
                charClassDepth = 1
                i = advanceCharClassStart(pattern, i)
            }
            ch == '(' -> {
                parenDepth++
                i++
            }
            ch == ')' -> {
                parenDepth = (parenDepth - 1).coerceAtLeast(0)
                i++
            }
            else -> i++
        }
        if (parenDepth > maxDepth || charClassDepth > maxDepth) return true
    }
    return false
}

private fun inspectRegexStructure(pattern: String): RegexStructure {
    val namedGroups = LinkedHashSet<String>()
    val flags = LinkedHashSet<String>()
    var charClassDepth = 0
    var i = 0
    while (i < pattern.length) {
        val ch = pattern[i]
        when {
            ch == '\\' -> i = advanceEscape(pattern, i)
            charClassDepth > 0 && ch == '[' -> {
                charClassDepth++
                i = advanceCharClassStart(pattern, i)
            }
            charClassDepth > 0 && ch == ']' -> {
                charClassDepth--
                i++
            }
            charClassDepth > 0 -> i++
            ch == '[' -> {
                charClassDepth = 1
                i = advanceCharClassStart(pattern, i)
            }
            ch == '(' && i + 1 < pattern.length && pattern[i + 1] == '?' -> {
                i = parseGroupPrefix(pattern, i + 2, namedGroups, flags)
            }
            else -> i++
        }
    }
    return RegexStructure(namedGroups.toList(), flags.toList())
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

private fun parseGroupPrefix(
    pattern: String,
    afterQuestion: Int,
    namedGroups: MutableSet<String>,
    flags: MutableSet<String>,
): Int {
    if (afterQuestion >= pattern.length) return afterQuestion
    if (pattern[afterQuestion] == '<') {
        return parseNamedGroup(pattern, afterQuestion + 1, namedGroups)
    }
    return parseEmbeddedFlags(pattern, afterQuestion, flags)
}

private fun parseNamedGroup(pattern: String, nameStart: Int, namedGroups: MutableSet<String>): Int {
    if (nameStart >= pattern.length) return nameStart
    val first = pattern[nameStart]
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

private fun parseEmbeddedFlags(pattern: String, start: Int, flags: MutableSet<String>): Int {
    var i = start
    var negating = false
    val discovered = mutableListOf<String>()
    while (i < pattern.length) {
        val ch = pattern[i]
        when {
            ch == ')' || ch == ':' -> {
                flags.addAll(discovered)
                return i + 1
            }
            ch == '-' -> {
                negating = true
                i++
            }
            ch in EMBEDDED_FLAG_NAMES || ch == 'd' || ch == 'U' -> {
                if (!negating) EMBEDDED_FLAG_NAMES[ch]?.let(discovered::add)
                i++
            }
            else -> return start
        }
    }
    return start
}

private fun truncateText(text: String, maxLength: Int): String =
    if (text.length > maxLength) "${text.take(maxLength)}…" else text
