// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import org.eclipse.lsp4j.Range

private const val BLOCK_DOC_OPEN = "/**"
private const val BLOCK_COMMENT_OPEN = "/*"
private const val BLOCK_COMMENT_CLOSE = "*/"
private const val TRIPLE_SLASH = "///"
private const val QUADRUPLE_SLASH = "////"
private const val LINK_TAG = "{@link"
private const val LINKPLAIN_TAG = "{@linkplain"
private const val MIN_BLOCK_DOC_LENGTH = 5 // `/***/` or `/** */`

private val QUALIFIER_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_$.]*$""")
private val IDENTIFIER_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
private val CONTINUATION_STAR_REGEX = Regex("""\s*\n\s*(?:\*+|///)\s*""")
private val WHITESPACE_SPLIT_REGEX = Regex("""\s+""")
private val EMPTY_BRACKET_SPACES_REGEX = Regex("""\[\s*]""")

/**
 * Injected hover provider for `{@link Target}` and `{@linkplain Target label}` references
 * inside `/** ... */` block doc comments and `///` line doc comments.
 */
object DocLinkInjectedHover : InjectedHoverProvider {

    override suspend fun provideHover(context: InjectedHoverContext): HoverModel? {
        if (!context.isInComment) return null
        val docSpan = findEnclosingDocComment(context) ?: return null
        val match = findLinkTargetAtOffset(context.sourceText, docSpan, context.utf16Offset) ?: return null
        val followingDeclLine = findFollowingDeclarationLine(context.sourceText, context.textIndex, docSpan.endLine)
        val reference = DocLinkReferenceParser.parse(match.rawTarget, docSpan.endLine, followingDeclLine) ?: return null
        val range = Range(
            context.textIndex.positionOf(match.startOffset),
            context.textIndex.positionOf(match.endOffset),
        )
        return context.resolveDocLink(reference, range)
    }
}

private data class DocCommentSpan(
    val contentStart: Int,
    val contentEnd: Int,
    val endLine: Int,
    val isTripleSlash: Boolean,
)

private data class LinkTargetMatch(val startOffset: Int, val endOffset: Int, val rawTarget: String)

private fun findEnclosingDocComment(context: InjectedHoverContext): DocCommentSpan? {
    val lexerRange = context.enclosingCommentRange
    val lexerKind = context.commentKind
    if (lexerRange != null && lexerKind != null) {
        return docSpanFromLexerComment(context, lexerRange, lexerKind)
    }
    return findTripleSlashDocSpan(context) ?: findBlockDocSpanFallback(context)
}

private fun docSpanFromLexerComment(
    context: InjectedHoverContext,
    range: IntRange,
    kind: InjectedCommentKind,
): DocCommentSpan? {
    val source = context.sourceText
    val start = range.first
    val endExclusive = range.last + 1
    if (kind == InjectedCommentKind.LINE) {
        val isMarkdownDoc = source.startsWith(TRIPLE_SLASH, start) && !source.startsWith(QUADRUPLE_SLASH, start)
        return if (isMarkdownDoc) findTripleSlashDocSpan(context) else null
    }
    val isBlockDoc = endExclusive - start >= MIN_BLOCK_DOC_LENGTH && source.startsWith(BLOCK_DOC_OPEN, start)
    val contentStart = start + BLOCK_DOC_OPEN.length
    val contentEnd = if (source.startsWith(BLOCK_COMMENT_CLOSE, endExclusive - BLOCK_COMMENT_CLOSE.length)) {
        endExclusive - BLOCK_COMMENT_CLOSE.length
    } else {
        endExclusive
    }
    return if (isBlockDoc && context.utf16Offset in contentStart until contentEnd) {
        val endLine = context.textIndex.positionOf(endExclusive).line
        DocCommentSpan(contentStart, contentEnd, endLine, isTripleSlash = false)
    } else {
        null
    }
}

private fun findTripleSlashDocSpan(context: InjectedHoverContext): DocCommentSpan? {
    val source = context.sourceText
    val index = context.textIndex
    val line = context.position.line
    if (!isTripleSlashAtLine(source, index, line)) return null

    var startLine = line
    while (startLine > 0 && isTripleSlashAtLine(source, index, startLine - 1)) {
        startLine--
    }
    var endLine = line
    while (isTripleSlashAtLine(source, index, endLine + 1)) {
        endLine++
    }
    val startBounds = lineOffsets(source, index, startLine)
    val endBounds = lineOffsets(source, index, endLine)
    return if (startBounds != null && endBounds != null) {
        DocCommentSpan(startBounds.first, endBounds.second, endLine, isTripleSlash = true)
    } else {
        null
    }
}

private fun isTripleSlashAtLine(source: String, index: TextIndex, line: Int): Boolean {
    val bounds = lineOffsets(source, index, line) ?: return false
    val trimmed = source.substring(bounds.first, bounds.second).trimStart()
    return trimmed.startsWith(TRIPLE_SLASH) && !trimmed.startsWith(QUADRUPLE_SLASH)
}

private fun findBlockDocSpanFallback(context: InjectedHoverContext): DocCommentSpan? {
    val source = context.sourceText
    val offset = context.utf16Offset
    val lineStart = lineOffsets(source, context.textIndex, context.position.line)?.first ?: 0
    val linePrefix = source.substring(lineStart, offset.coerceIn(lineStart, source.length))
    if (linePrefix.trimStart().startsWith("//")) return null

    val openIdx = if (offset in source.indices) findEnclosingBlockOpen(source, offset) else null
    if (openIdx == null || !source.startsWith(BLOCK_DOC_OPEN, openIdx)) return null

    val closeIdx = source.indexOf(BLOCK_COMMENT_CLOSE, openIdx + BLOCK_COMMENT_OPEN.length)
    val contentStart = openIdx + BLOCK_DOC_OPEN.length
    val isValid = closeIdx > contentStart && offset in contentStart until closeIdx
    return if (isValid) {
        val endLine = context.textIndex.positionOf(closeIdx + BLOCK_COMMENT_CLOSE.length).line
        DocCommentSpan(contentStart, closeIdx, endLine, isTripleSlash = false)
    } else {
        null
    }
}

private fun findEnclosingBlockOpen(source: String, offset: Int): Int? {
    var i = offset.coerceAtMost(source.length - 2)
    while (i >= 0) {
        if (source.startsWith(BLOCK_COMMENT_CLOSE, i) && i < offset) return null
        if (source.startsWith(BLOCK_COMMENT_OPEN, i)) return i
        i--
    }
    return null
}

private fun findFollowingDeclarationLine(source: String, index: TextIndex, docEndLine: Int): Int? {
    var line = docEndLine + 1
    while (true) {
        val bounds = lineOffsets(source, index, line) ?: return null
        val trimmed = source.substring(bounds.first, bounds.second).trim()
        val isSkippable = trimmed.isEmpty() ||
            trimmed.startsWith("@") && trimmed.getOrNull(1)?.let(Character::isJavaIdentifierStart) == true ||
            trimmed.startsWith("//")
        if (!isSkippable) return line
        line++
    }
}

private fun lineOffsets(source: String, index: TextIndex, line: Int): Pair<Int, Int>? {
    val lineRange = index.lineRange(line) ?: return null
    val start = index.offsetOf(lineRange.start)
    val end = index.offsetOf(lineRange.end).coerceAtMost(source.length)
    return start to end
}

private fun findLinkTargetAtOffset(source: String, docSpan: DocCommentSpan, offset: Int): LinkTargetMatch? {
    var searchFrom = docSpan.contentStart
    while (searchFrom < docSpan.contentEnd) {
        val tagStart = source.indexOf(LINK_TAG, searchFrom)
        if (tagStart < 0 || tagStart >= docSpan.contentEnd) return null
        val afterKeyword = matchLinkTagKeywordEnd(source, tagStart, docSpan.contentEnd)
        val closeBrace = afterKeyword?.let { findTagCloseBrace(source, it, docSpan.contentEnd) }
        if (afterKeyword != null && closeBrace != null && offset in afterKeyword until closeBrace) {
            return extractTargetToken(source, afterKeyword, closeBrace, offset, docSpan.isTripleSlash)
        }
        searchFrom = closeBrace?.plus(1) ?: afterKeyword ?: (tagStart + LINK_TAG.length)
    }
    return null
}

private fun matchLinkTagKeywordEnd(source: String, tagStart: Int, limit: Int): Int? {
    val keywordEnd = if (source.startsWith(LINKPLAIN_TAG, tagStart)) {
        tagStart + LINKPLAIN_TAG.length
    } else {
        tagStart + LINK_TAG.length
    }
    return keywordEnd.takeIf { it < limit && source[it].isWhitespace() }
}

private fun findTagCloseBrace(source: String, start: Int, limit: Int): Int? {
    var depth = 1
    for (i in start until limit) {
        when (source[i]) {
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return i
            }
        }
    }
    return null
}

private fun extractTargetToken(
    source: String,
    start: Int,
    closeBrace: Int,
    offset: Int,
    isTripleSlash: Boolean,
): LinkTargetMatch? {
    val refStart = skipDocWhitespace(source, start, closeBrace, isTripleSlash)
    val refEnd = if (refStart < closeBrace) scanReferenceEnd(source, refStart, closeBrace) else null
    return if (refEnd != null && offset in refStart until refEnd) {
        LinkTargetMatch(refStart, refEnd, source.substring(refStart, refEnd))
    } else {
        null
    }
}

private fun skipDocWhitespace(source: String, start: Int, limit: Int, isTripleSlash: Boolean): Int {
    var i = start
    while (i < limit) {
        val ch = source[i]
        i = when {
            ch == '\n' || ch == '\r' -> skipContinuationPrefix(source, i + 1, limit, isTripleSlash)
            ch.isWhitespace() -> i + 1
            else -> return i
        }
    }
    return i
}

private fun skipContinuationPrefix(source: String, start: Int, limit: Int, isTripleSlash: Boolean): Int {
    var i = start
    while (i < limit && (source[i] == ' ' || source[i] == '\t')) i++
    if (isTripleSlash && source.startsWith(TRIPLE_SLASH, i)) {
        return i + TRIPLE_SLASH.length
    }
    if (!isTripleSlash) {
        while (i < limit && source[i] == '*') i++
    }
    return i
}

private fun scanReferenceEnd(source: String, refStart: Int, closeBrace: Int): Int? {
    var i = refStart
    var parenDepth = 0
    var stopIndex: Int? = null
    while (i < closeBrace && stopIndex == null) {
        val ch = source[i]
        when {
            ch == '(' -> {
                parenDepth++
                i++
            }
            ch == ')' && parenDepth == 0 -> return null
            ch == ')' -> {
                parenDepth--
                i++
                if (parenDepth == 0) stopIndex = i
            }
            parenDepth == 0 && ch.isWhitespace() -> stopIndex = i
            else -> i++
        }
    }
    return stopIndex ?: i.takeIf { parenDepth == 0 }
}

private object DocLinkReferenceParser {

    fun parse(rawTarget: String, docCommentEndLine: Int, followingDeclLine: Int?): DocLinkReference? {
        val normalized = CONTINUATION_STAR_REGEX.replace(rawTarget, " ").trim()
        if (normalized.isEmpty()) return null

        val hashIndex = normalized.indexOf('#')
        if (hashIndex < 0) {
            return normalized
                .takeIf { QUALIFIER_REGEX.matches(it) }
                ?.let {
                    DocLinkReference(
                        qualifier = it,
                        member = null,
                        docCommentEndLine = docCommentEndLine,
                        followingDeclarationLine = followingDeclLine,
                    )
                }
        }

        val qualifier = normalized.substring(0, hashIndex).takeIf { it.isNotEmpty() }
        val memberPart = normalized.substring(hashIndex + 1)
        val qualifierValid = qualifier == null || QUALIFIER_REGEX.matches(qualifier)
        val parsedMember = if (qualifierValid && memberPart.isNotEmpty()) parseMemberPart(memberPart) else null
        return parsedMember?.let { (memberName, params) ->
            DocLinkReference(
                qualifier = qualifier,
                member = memberName,
                parameterTypes = params,
                docCommentEndLine = docCommentEndLine,
                followingDeclarationLine = followingDeclLine,
            )
        }
    }

    private fun parseMemberPart(memberPart: String): Pair<String, List<String>?>? {
        val parenIndex = memberPart.indexOf('(')
        if (parenIndex < 0) {
            return memberPart.takeIf { IDENTIFIER_REGEX.matches(it) }?.let { it to null }
        }
        val name = memberPart.substring(0, parenIndex)
        if (!memberPart.endsWith(')') || !IDENTIFIER_REGEX.matches(name)) return null

        val rawParams = memberPart.substring(parenIndex + 1, memberPart.length - 1).trim()
        val parsedParams = if (rawParams.isEmpty()) {
            emptyList()
        } else {
            splitParametersOutsideGenerics(rawParams).map(::normalizeLinkParameterType)
        }
        return if (parsedParams.any { it.isEmpty() }) null else name to parsedParams
    }

    private fun splitParametersOutsideGenerics(raw: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var angleDepth = 0
        for (ch in raw) {
            when (ch) {
                '<' -> {
                    angleDepth++
                    current.append(ch)
                }
                '>' -> {
                    angleDepth = (angleDepth - 1).coerceAtLeast(0)
                    current.append(ch)
                }
                ',' -> if (angleDepth == 0) {
                    parts += current.toString().trim()
                    current.clear()
                } else {
                    current.append(ch)
                }
                else -> current.append(ch)
            }
        }
        parts += current.toString().trim()
        return parts
    }

    private fun normalizeLinkParameterType(rawParam: String): String {
        // Strip balanced `<...>` generic segments while preserving trailing `[]`, `...`, and separating param names.
        val stripped = EMPTY_BRACKET_SPACES_REGEX.replace(stripBalancedGenerics(rawParam.trim()), "[]")
        if (stripped.isEmpty()) return ""
        val tokens = stripped.split(WHITESPACE_SPLIT_REGEX)
        val typeBuilder = StringBuilder(tokens[0])
        for (i in 1 until tokens.size) {
            val tok = tokens[i]
            if (tok == "[]" || tok == "...") typeBuilder.append(tok) else break
        }
        var base = typeBuilder.toString()
        var dims = 0
        if (base.endsWith("...")) {
            base = base.removeSuffix("...")
            dims++
        }
        while (base.endsWith("[]")) {
            base = base.removeSuffix("[]")
            dims++
        }
        return if (base.isEmpty()) "" else base + "[]".repeat(dims)
    }

    private fun stripBalancedGenerics(text: String): String = buildString(text.length) {
        var depth = 0
        for (ch in text) {
            when {
                ch == '<' -> depth++
                ch == '>' && depth > 0 -> depth--
                depth == 0 -> append(ch)
            }
        }
    }
}
