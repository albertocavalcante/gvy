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
        val followingDeclLine = findFollowingDeclarationLine(context.sourceText, context.textIndex, docSpan)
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
    val closeEnd: Int,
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
        DocCommentSpan(contentStart, contentEnd, endExclusive, endLine, isTripleSlash = false)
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
        DocCommentSpan(startBounds.first, endBounds.second, endBounds.second, endLine, isTripleSlash = true)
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
        val closeEnd = closeIdx + BLOCK_COMMENT_CLOSE.length
        val endLine = context.textIndex.positionOf(closeEnd).line
        DocCommentSpan(contentStart, closeIdx, closeEnd, endLine, isTripleSlash = false)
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

private fun findFollowingDeclarationLine(source: String, index: TextIndex, docSpan: DocCommentSpan): Int? {
    if (!docSpan.isTripleSlash) {
        val endLineBounds = lineOffsets(source, index, docSpan.endLine)
        if (endLineBounds != null && docSpan.closeEnd < endLineBounds.second) {
            val trailing = stripLeadingAnnotations(source.substring(docSpan.closeEnd, endLineBounds.second).trim())
            if (trailing.isNotEmpty() && !trailing.startsWith("//") && !trailing.startsWith(BLOCK_COMMENT_OPEN)) {
                return docSpan.endLine
            }
        }
    }
    var line = docSpan.endLine + 1
    while (true) {
        val bounds = lineOffsets(source, index, line) ?: return null
        val remainder = stripLeadingAnnotations(source.substring(bounds.first, bounds.second).trim())
        if (remainder.isNotEmpty() && !remainder.startsWith("//")) return line
        line++
    }
}

private fun stripLeadingAnnotations(trimmedLine: String): String {
    var i = 0
    while (i < trimmedLine.length && trimmedLine[i] == '@') {
        val nextCp = if (i + 1 < trimmedLine.length) trimmedLine.codePointAt(i + 1) else -1
        if (nextCp < 0 || !Character.isJavaIdentifierStart(nextCp)) break
        i = skipAnnotation(trimmedLine, i + 1)
        while (i < trimmedLine.length && trimmedLine[i].isWhitespace()) i++
    }
    return trimmedLine.substring(i)
}

private fun skipAnnotation(line: String, nameStart: Int): Int {
    var i = nameStart
    while (i < line.length && (Character.isJavaIdentifierPart(line[i]) || line[i] == '.')) i++
    while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
    return if (i < line.length && line[i] == '(') skipBalancedParens(line, i) else i
}

private fun skipBalancedParens(line: String, openParen: Int): Int {
    var i = openParen
    var depth = 0
    while (i < line.length) {
        val ch = line[i]
        when {
            ch == '\'' || ch == '"' -> i = skipQuotedInAnnotation(line, i, ch)
            ch == '(' -> {
                depth++
                i++
            }
            ch == ')' -> {
                depth--
                i++
                if (depth == 0) return i
            }
            else -> i++
        }
    }
    return line.length
}

private fun skipQuotedInAnnotation(line: String, start: Int, quote: Char): Int {
    var i = start + 1
    while (i < line.length) {
        when (line[i]) {
            '\\' -> i += 2
            quote -> return i + 1
            else -> i++
        }
    }
    return line.length
}

private fun lineOffsets(source: String, index: TextIndex, line: Int): Pair<Int, Int>? {
    val lineRange = index.lineRange(line) ?: return null
    val start = index.offsetOf(lineRange.start)
    val end = index.offsetOf(lineRange.end).coerceAtMost(source.length)
    return start to end
}

/**
 * Single-pass O(N) balanced-brace scan over [docSpan] to locate the `{@link ...}` / `{@linkplain ...}`
 * tag containing [offset], tolerating nested inline tags (e.g. `{@link Helper {@code h}}`) and
 * unclosed earlier `{@link` fragments without quadratic rescanning.
 */
private fun findLinkTargetAtOffset(source: String, docSpan: DocCommentSpan, offset: Int): LinkTargetMatch? {
    val openBraces = ArrayDeque<Int>()
    for (i in docSpan.contentStart until docSpan.contentEnd) {
        val ch = source[i]
        if (ch == '{') {
            openBraces.addLast(i)
        } else if (ch == '}' && openBraces.isNotEmpty()) {
            val openIdx = openBraces.removeLast()
            val afterKeyword = if (offset in openIdx until i) matchLinkTagKeywordEnd(source, openIdx, i) else null
            if (afterKeyword != null && offset in afterKeyword until i) {
                return extractTargetToken(source, afterKeyword, i, offset, docSpan.isTripleSlash)
            }
        }
    }
    return null
}

private fun matchLinkTagKeywordEnd(source: String, tagStart: Int, limit: Int): Int? {
    val keywordEnd = when {
        source.startsWith(LINKPLAIN_TAG, tagStart) -> tagStart + LINKPLAIN_TAG.length
        source.startsWith(LINK_TAG, tagStart) -> tagStart + LINK_TAG.length
        else -> return null
    }
    return keywordEnd.takeIf { it < limit && source[it].isWhitespace() }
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
                .takeIf(::isValidGroovyQualifier)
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
        val qualifierValid = qualifier == null || isValidGroovyQualifier(qualifier)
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

    private fun isValidGroovyQualifier(qualifier: String): Boolean =
        qualifier.isNotEmpty() && qualifier.split('.').all(::isValidGroovyIdentifier)

    private fun isValidGroovyIdentifier(name: String): Boolean {
        if (name.isEmpty()) return false
        val firstCp = name.codePointAt(0)
        if (!Character.isJavaIdentifierStart(firstCp)) return false
        var i = Character.charCount(firstCp)
        while (i < name.length) {
            val cp = name.codePointAt(i)
            if (!Character.isJavaIdentifierPart(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun parseMemberPart(memberPart: String): Pair<String, List<String>?>? {
        val parenIndex = memberPart.indexOf('(')
        if (parenIndex < 0) {
            return memberPart.takeIf(::isValidGroovyIdentifier)?.let { it to null }
        }
        val name = memberPart.substring(0, parenIndex)
        if (!memberPart.endsWith(')') || !isValidGroovyIdentifier(name)) return null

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
