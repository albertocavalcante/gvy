// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.jsonrpc.messages.Either

private const val MAX_PROVENANCE_CONTAINER_LENGTH = 52

/**
 * Separated header (Bands 1-2) and body/footer (Bands 3-4) rendering output.
 *
 * `headerPart` may contain VS Code allowlisted `<span>` chrome under [HoverRenderProfile.VSCODE_RICH];
 * `docsPart` never emits `<span>` tags so documentation stays trust-isolated.
 */
data class RenderedHoverParts(
    val headerPart: String,
    val docsPart: String?,
    internal val hasBand3Content: Boolean = !docsPart.isNullOrBlank(),
)

/**
 * Renders a compiler-free [HoverModel] into the 4-band hover layout for any [HoverRenderProfile].
 */
object HoverRenderer {

    /**
     * Renders [model] into separate header (Bands 1-2) and docs/footer (Bands 3-4) segments.
     */
    fun renderParts(model: HoverModel, profile: HoverRenderProfile): RenderedHoverParts {
        val (band1, truncatedFullContainer) = renderBand1(model.provenance, profile)
        val band2 = renderBand2(model.signature, model.deprecation, profile)
        val headerPart = joinNonBlank(band1, band2)

        val band3 = renderBand3(model, profile)
        val band4 = renderBand4(model.footer, truncatedFullContainer, model.statusNotice, profile)
        val docsPart = joinNonBlank(band3, band4).ifBlank { null }

        return RenderedHoverParts(
            headerPart = headerPart,
            docsPart = docsPart,
            hasBand3Content = band3.isNotEmpty(),
        )
    }

    /**
     * Renders [model] directly into an LSP [Hover] with the appropriate [MarkupKind] and preserved range.
     */
    fun render(model: HoverModel, profile: HoverRenderProfile): Hover {
        val parts = renderParts(model, profile)
        val combined = assembleParts(parts, profile)
        val kind = if (profile == HoverRenderProfile.PLAIN_TEXT) MarkupKind.PLAINTEXT else MarkupKind.MARKDOWN

        return Hover().apply {
            contents = Either.forRight(MarkupContent(kind, combined))
            range = model.range
        }
    }

    private fun assembleParts(parts: RenderedHoverParts, profile: HoverRenderProfile): String {
        val docsPart = parts.docsPart ?: return parts.headerPart
        // Band 4 is never preceded by `---`; only separate header from a non-empty Band 3 in Markdown profiles.
        val separator = if (profile != HoverRenderProfile.PLAIN_TEXT && parts.hasBand3Content) {
            "\n\n---\n\n"
        } else {
            "\n\n"
        }
        return "${parts.headerPart}$separator$docsPart"
    }

    private fun renderBand1(provenance: ProvenanceHeader?, profile: HoverRenderProfile): Pair<String, String?> {
        if (provenance == null) return "" to null

        val rawContainer = provenance.container?.let { CodeFence.normalizeLineEndings(it).replace('\n', ' ').trim() }
            ?.takeIf { it.isNotEmpty() }
        val simpleAfterDot = rawContainer?.substringAfterLast('.')?.takeIf { it.isNotEmpty() }
        val shouldTruncate = rawContainer != null &&
            rawContainer.length > MAX_PROVENANCE_CONTAINER_LENGTH &&
            rawContainer.contains('.') &&
            simpleAfterDot != null
        val displayContainer = if (shouldTruncate) simpleAfterDot else rawContainer
        val truncatedFull = if (shouldTruncate) rawContainer else null

        val containerPiece = displayContainer?.let { formatBand1Container(it, profile) }
        val tagPieces = provenance.tags.map { formatBand1Tag(it, profile) }
        val delimiter = if (profile == HoverRenderProfile.VSCODE_RICH) " " else " · "
        val header = (listOfNotNull(containerPiece) + tagPieces).joinToString(delimiter)
        return header to truncatedFull
    }

    private fun renderBand2(
        signature: SignatureBlock,
        deprecation: DeprecationNotice?,
        profile: HoverRenderProfile,
    ): String {
        val contextLine = signature.contextHeaderLine
            ?.let { CodeFence.normalizeLineEndings(it).replace('\n', ' ').trim() }
            ?.takeIf { it.isNotEmpty() }
            ?.let { line ->
                when (profile) {
                    HoverRenderProfile.VSCODE_RICH -> VsCodeSpanStyle.span(
                        CodeFence.sanitizeLabel(line),
                        color = ThemeColorToken.MUTED,
                    )
                    HoverRenderProfile.STANDARD_MARKDOWN -> CodeFence.sanitizeBand1Markdown(line)
                    HoverRenderProfile.PLAIN_TEXT -> CodeFence.sanitizeLabel(line)
                }
            }
        val codeBlock = if (profile == HoverRenderProfile.PLAIN_TEXT) {
            CodeFence.normalizeLineEndings(signature.code).trimEnd('\n')
        } else {
            CodeFence.wrap(signature.code, signature.language)
        }
        val sigText = if (contextLine != null) "$contextLine\n$codeBlock" else codeBlock
        val depText = deprecation?.let { renderDeprecation(it, profile) }.orEmpty()
        return joinNonBlank(sigText, depText)
    }

    private fun renderDeprecation(deprecation: DeprecationNotice, profile: HoverRenderProfile): String {
        val sanitizedSince = deprecation.since
            ?.let { CodeFence.normalizeLineEndings(it).replace('\n', ' ').trim() }
            ?.takeIf { it.isNotEmpty() }
            ?.let { since ->
                if (profile == HoverRenderProfile.PLAIN_TEXT) {
                    CodeFence.stripMarkdownForPlainText(CodeFence.sanitizeLabel(since))
                } else {
                    CodeFence.sanitizeBand1Markdown(since)
                }
            }
        val qualifiers = buildList {
            sanitizedSince?.let { add("since $it") }
            if (deprecation.forRemoval) add("for removal")
        }
        val qualifierSuffix = if (qualifiers.isEmpty()) "" else " (${qualifiers.joinToString(", ")})"
        val rawMessage = CodeFence.normalizeLineEndings(deprecation.message).trim()

        if (profile == HoverRenderProfile.PLAIN_TEXT) {
            val cleaned = CodeFence.stripMarkdownForPlainText(rawMessage)
            val suffix = if (cleaned.isEmpty()) "" else ": $cleaned"
            return "Deprecated$qualifierSuffix$suffix"
        }

        val heading = if (profile == HoverRenderProfile.VSCODE_RICH) {
            "**${VsCodeSpanStyle.span("Deprecated", color = ThemeColorToken.WARNING)}**"
        } else {
            "**Deprecated**"
        }
        val safeMessage = CodeFence.sanitizeMarkdownProse(rawMessage)
        val body = if (safeMessage.isEmpty()) "" else ": $safeMessage"
        return "$heading$qualifierSuffix$body"
            .lines()
            .joinToString("\n") { line -> "> $line" }
    }

    private fun renderBand3(model: HoverModel, profile: HoverRenderProfile): String {
        val sections = mutableListOf<String>()
        if (model.semanticNotes.isNotEmpty()) {
            sections += model.semanticNotes.joinToString("\n\n") { note ->
                val label = CodeFence.sanitizeLabel(note.label)
                if (profile == HoverRenderProfile.PLAIN_TEXT) {
                    "$label: ${CodeFence.stripMarkdownForPlainText(note.value)}"
                } else {
                    "**${CodeFence.sanitizeBand1Markdown(label)}:** ${CodeFence.sanitizeMarkdownProse(note.value)}"
                }
            }
        }
        val doc = model.documentation
        if (doc != null) {
            appendDocumentationSections(sections, doc, model.signature.parametersElidedInSignature, profile)
        }
        return sections.filter { it.isNotBlank() }.joinToString("\n\n")
    }

    private fun appendDocumentationSections(
        sections: MutableList<String>,
        doc: StructuredDocumentation,
        includeTypesInBullets: Boolean,
        profile: HoverRenderProfile,
    ) {
        val combinedProse = joinNonBlank(
            CodeFence.normalizeLineEndings(doc.summary).trim(),
            doc.body?.let { CodeFence.normalizeLineEndings(it).trim() }.orEmpty(),
        )
        if (combinedProse.isNotEmpty()) {
            val capped = CodeFence.capProse(combinedProse)
            sections += if (profile == HoverRenderProfile.PLAIN_TEXT) {
                CodeFence.stripMarkdownForPlainText(capped)
            } else {
                CodeFence.sanitizeMarkdownProse(capped)
            }
        }
        if (doc.params.isNotEmpty() || doc.omittedParamCount > 0) {
            sections += renderParametersSection(doc, includeTypesInBullets, profile)
        }
        doc.returns?.trim()?.takeIf { it.isNotEmpty() }?.let { returns ->
            val clean = CodeFence.normalizeLineEndings(returns)
            sections += if (profile == HoverRenderProfile.PLAIN_TEXT) {
                "Returns:\n${CodeFence.stripMarkdownForPlainText(clean)}"
            } else {
                "**Returns**\n${CodeFence.sanitizeMarkdownProse(clean)}"
            }
        }
        if (doc.throws.isNotEmpty()) {
            sections += renderThrowsSection(doc.throws, profile)
        }
        if (doc.seeAlso.isNotEmpty()) {
            val header = if (profile == HoverRenderProfile.PLAIN_TEXT) "See Also:" else "**See Also**"
            val bullets = doc.seeAlso.map { item ->
                val text = if (profile == HoverRenderProfile.PLAIN_TEXT) {
                    CodeFence.stripMarkdownForPlainText(item)
                } else {
                    CodeFence.sanitizeMarkdownProse(item)
                }
                "- $text"
            }
            sections += (listOf(header) + bullets).joinToString("\n")
        }
    }

    private fun renderParametersSection(
        doc: StructuredDocumentation,
        includeTypesInBullets: Boolean,
        profile: HoverRenderProfile,
    ): String {
        val lines = mutableListOf<String>()
        lines += if (profile == HoverRenderProfile.PLAIN_TEXT) "Parameters:" else "**Parameters**"

        for (param in doc.params) {
            lines += formatParamBullet(param, includeTypesInBullets, profile)
        }
        if (doc.omittedParamCount > 0) {
            val noun = if (doc.omittedParamCount == 1) "parameter" else "parameters"
            lines += if (profile == HoverRenderProfile.PLAIN_TEXT) {
                "+${doc.omittedParamCount} more $noun"
            } else {
                "*+${doc.omittedParamCount} more $noun*"
            }
        }
        return lines.joinToString("\n")
    }

    private fun renderThrowsSection(throws: List<DocumentedThrows>, profile: HoverRenderProfile): String {
        val header = if (profile == HoverRenderProfile.PLAIN_TEXT) "Throws:" else "**Throws**"
        val bullets = throws.map { entry ->
            val cleanDesc = CodeFence.normalizeLineEndings(entry.description).trim()
            if (profile == HoverRenderProfile.PLAIN_TEXT) {
                val desc = if (cleanDesc.isEmpty()) "" else " - ${CodeFence.stripMarkdownForPlainText(cleanDesc)}"
                "- ${entry.exception}$desc"
            } else {
                val desc = if (cleanDesc.isEmpty()) "" else " — ${CodeFence.sanitizeMarkdownProse(cleanDesc)}"
                "- ${CodeFence.inlineCode(entry.exception)}$desc"
            }
        }
        return (listOf(header) + bullets).joinToString("\n")
    }

    private fun renderBand4(
        footer: FooterMetadata?,
        truncatedFullContainer: String?,
        statusNotice: String?,
        profile: HoverRenderProfile,
    ): String {
        val footerLine = renderFooterLine(footer, truncatedFullContainer, profile)
        val noticeLine = renderStatusNotice(statusNotice, profile)
        return joinNonBlank(footerLine, noticeLine)
    }
}

private fun formatBand1Container(container: String, profile: HoverRenderProfile): String = when (profile) {
    HoverRenderProfile.VSCODE_RICH -> VsCodeSpanStyle.span(
        CodeFence.sanitizeLabel(container),
        color = ThemeColorToken.MUTED,
    )
    HoverRenderProfile.STANDARD_MARKDOWN -> CodeFence.sanitizeBand1Markdown(container)
    HoverRenderProfile.PLAIN_TEXT -> CodeFence.sanitizeLabel(container)
}

private fun formatBand1Tag(tag: ProvenanceTag, profile: HoverRenderProfile): String = when (profile) {
    HoverRenderProfile.VSCODE_RICH -> {
        val text = CodeFence.sanitizeLabel(tag.label)
        when (tag.tone) {
            BadgeTone.ORIGIN_PILL -> VsCodeSpanStyle.span(
                rawText = text,
                color = ThemeColorToken.BADGE_FG,
                background = ThemeColorToken.BADGE_BG,
                pill = true,
            )
            BadgeTone.TYPE_ACCENT -> VsCodeSpanStyle.span(
                rawText = text,
                color = ThemeColorToken.TYPE_ACCENT,
                pill = true,
            )
            BadgeTone.WARNING -> VsCodeSpanStyle.span(
                rawText = text,
                color = ThemeColorToken.WARNING,
                pill = true,
            )
            BadgeTone.MUTED -> VsCodeSpanStyle.span(rawText = text, color = ThemeColorToken.MUTED)
        }
    }
    HoverRenderProfile.STANDARD_MARKDOWN -> CodeFence.sanitizeBand1Markdown(tag.label)
    HoverRenderProfile.PLAIN_TEXT -> CodeFence.sanitizeLabel(tag.label)
}

private fun formatParamTypeInfo(
    param: DocumentedParam,
    includeTypeAndDefault: Boolean,
    profile: HoverRenderProfile,
): String {
    if (!includeTypeAndDefault) return ""
    val type = param.type?.let { CodeFence.sanitizeLabel(it) }?.takeIf { it.isNotEmpty() }
    val defaultValue = param.defaultValue?.let { CodeFence.sanitizeLabel(it) }?.takeIf { it.isNotEmpty() }
    val raw = when {
        type != null && defaultValue != null -> "$type = $defaultValue"
        type != null -> type
        defaultValue != null -> "= $defaultValue"
        else -> return ""
    }
    return if (profile == HoverRenderProfile.PLAIN_TEXT) " ($raw)" else " (${CodeFence.inlineCode(raw)})"
}

private fun formatParamBullet(
    param: DocumentedParam,
    includeTypeAndDefault: Boolean,
    profile: HoverRenderProfile,
): String {
    val typeInfo = formatParamTypeInfo(param, includeTypeAndDefault, profile)
    val requiredTag = when {
        !param.required -> ""
        profile == HoverRenderProfile.PLAIN_TEXT -> " (required)"
        else -> " *(required)*"
    }
    val validValues = when {
        param.validValues.isEmpty() -> ""
        profile == HoverRenderProfile.PLAIN_TEXT -> " (valid: ${param.validValues.joinToString(", ")})"
        else -> " (valid: ${param.validValues.joinToString(", ") { CodeFence.inlineCode(it) }})"
    }
    val cleanDesc = CodeFence.normalizeLineEndings(param.description).trim()

    return if (profile == HoverRenderProfile.PLAIN_TEXT) {
        val descPart = if (cleanDesc.isEmpty()) "" else " - ${CodeFence.stripMarkdownForPlainText(cleanDesc)}"
        "- ${param.name}$typeInfo$requiredTag$descPart$validValues"
    } else {
        val safeName = CodeFence.inlineCode(param.name)
        val descPart = if (cleanDesc.isEmpty()) "" else " — ${CodeFence.sanitizeMarkdownProse(cleanDesc)}"
        "- $safeName$typeInfo$requiredTag$descPart$validValues"
    }
}

private fun renderFooterLine(
    footer: FooterMetadata?,
    truncatedFullContainer: String?,
    profile: HoverRenderProfile,
): String {
    val sanitize: (String) -> String = { text ->
        val singleLine = CodeFence.normalizeLineEndings(text).replace('\n', ' ').trim()
        if (profile == HoverRenderProfile.PLAIN_TEXT) {
            CodeFence.stripMarkdownForPlainText(singleLine)
        } else {
            CodeFence.sanitizeMarkdownProse(singleLine).replace("*", "\\*")
        }
    }
    val effectivePackage = footer?.fullPackage?.trim()?.takeIf { it.isNotEmpty() } ?: truncatedFullContainer
    val segments = buildList {
        footer?.memberSummary?.trim()?.takeIf { it.isNotEmpty() }?.let { add(sanitize(it)) }
        effectivePackage?.let { add(sanitize(it)) }
        footer?.since?.trim()?.takeIf { it.isNotEmpty() }?.let { add("Since ${sanitize(it)}") }
        footer?.author?.trim()?.takeIf { it.isNotEmpty() }?.let { add("Author: ${sanitize(it)}") }
        footer?.artifact?.trim()?.takeIf { it.isNotEmpty() }?.let { add(sanitize(it)) }
        formatExternalDocsLink(footer?.externalDocsUrl, footer?.externalDocsLabel ?: "Documentation", profile)
            ?.let(::add)
    }
    if (segments.isEmpty()) return ""
    val joined = segments.joinToString(" · ")
    return if (profile == HoverRenderProfile.PLAIN_TEXT) joined else "*$joined*"
}

private fun formatExternalDocsLink(url: String?, label: String, profile: HoverRenderProfile): String? {
    val trimmedUrl = url?.trim() ?: return null
    if (!CodeFence.isSafeExternalUrl(trimmedUrl)) return null
    val cleanLabel = CodeFence.sanitizeLabel(label.ifBlank { "Documentation" })
    return if (profile == HoverRenderProfile.PLAIN_TEXT) {
        "$cleanLabel ($trimmedUrl)"
    } else {
        val safeLabel = CodeFence.sanitizeBand1Markdown(cleanLabel)
            .replace("[", "\\[")
            .replace("]", "\\]")
        val escapedUrl = trimmedUrl.replace("(", "%28").replace(")", "%29")
        "[$safeLabel]($escapedUrl)"
    }
}

private fun renderStatusNotice(statusNotice: String?, profile: HoverRenderProfile): String {
    val cleaned = statusNotice?.let { CodeFence.normalizeLineEndings(it).replace('\n', ' ').trim() }
        ?.takeIf { it.isNotEmpty() }
        ?: return ""
    return if (profile == HoverRenderProfile.PLAIN_TEXT) {
        CodeFence.stripMarkdownForPlainText(cleaned)
    } else {
        "*${CodeFence.sanitizeMarkdownProse(cleaned).replace("*", "\\*")}*"
    }
}

private fun joinNonBlank(first: String, second: String): String = when {
    first.isBlank() -> second
    second.isBlank() -> first
    else -> "$first\n\n$second"
}
