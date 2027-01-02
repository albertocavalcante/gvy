// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.documentation.InlineTagRenderer

private val PUNCTUATION = Regex("""\p{P}""")
private val WHITESPACE_RUN = Regex("""\s+""")
private const val ELLIPSIS_SUFFIX = "..."

/**
 * Structured hover bands extracted from a Groovydoc/Javadoc [Documentation] block.
 */
data class AdaptedDocumentation(
    val deprecation: DeprecationNotice? = null,
    val documentation: StructuredDocumentation? = null,
    val footer: FooterMetadata? = null,
)

/**
 * Compiler-free adapter converting [Documentation] into structured [HoverModel] bands.
 */
object DocumentationModelAdapter {

    /**
     * Converts [doc] into Band 2 deprecation, Band 3 structured documentation, and Band 4 footer metadata.
     */
    fun adapt(doc: Documentation): AdaptedDocumentation {
        if (doc.isEmpty()) return AdaptedDocumentation()

        val deprecation = renderNonBlank(doc.deprecated)?.let { DeprecationNotice(message = it) }
        val structured = buildStructuredDocumentation(doc)
        val footer = buildFooterMetadata(doc)

        return AdaptedDocumentation(
            deprecation = deprecation,
            documentation = structured,
            footer = footer,
        )
    }

    /**
     * Returns a concise rendered summary/description string for metadata surfaces without Markdown headings.
     */
    fun renderSummaryText(doc: Documentation): String? {
        val structured = adapt(doc).documentation ?: return null
        return listOfNotNull(
            structured.summary.takeIf { it.isNotBlank() },
            structured.body?.takeIf { it.isNotBlank() },
        ).joinToString("\n\n").takeIf { it.isNotBlank() }
    }

    private fun buildStructuredDocumentation(doc: Documentation): StructuredDocumentation? {
        val (effectiveSummary, effectiveBody) = extractSummaryAndBody(doc)
        val params = doc.params.entries
            .filter { (name, _) -> name.isNotBlank() }
            .map { (name, desc) ->
                DocumentedParam(
                    name = name.trim(),
                    description = formatDocText(desc),
                )
            }
        val returns = renderNonBlank(doc.returnDoc)
        val throws = doc.throws.entries
            .filter { (exception, _) -> exception.isNotBlank() }
            .map { (exception, desc) ->
                DocumentedThrows(
                    exception = exception.trim(),
                    description = formatDocText(desc),
                )
            }
        val seeAlso = doc.see.mapNotNull(::renderNonBlank)

        val hasContent = effectiveSummary.isNotEmpty() ||
            effectiveBody != null ||
            params.isNotEmpty() ||
            returns != null ||
            throws.isNotEmpty() ||
            seeAlso.isNotEmpty()

        return if (hasContent) {
            StructuredDocumentation(
                summary = effectiveSummary,
                body = effectiveBody,
                params = params,
                returns = returns,
                throws = throws,
                seeAlso = seeAlso,
            )
        } else {
            null
        }
    }

    private fun extractSummaryAndBody(doc: Documentation): Pair<String, String?> {
        // Check coverage on raw inputs first so independently normalizing a truncated HTML summary
        // (e.g. `<b>foo...`) never diverges from normalized description and duplicates the first sentence.
        val rawSummaryCovered = isSummaryCoveredByDescription(doc.summary.trim(), doc.description.trim())
        val rawDescription = formatDocText(doc.description)
        if (rawSummaryCovered && rawDescription.isNotBlank()) {
            return rawDescription to null
        }

        val rawSummary = formatDocText(doc.summary)
        val summaryInDescription = isSummaryCoveredByDescription(rawSummary, rawDescription)

        val effectiveSummary = when {
            rawSummary.isNotBlank() && !summaryInDescription -> rawSummary
            rawDescription.isNotBlank() -> rawDescription
            else -> ""
        }
        val effectiveBody = if (rawSummary.isNotBlank() && !summaryInDescription && rawDescription.isNotBlank()) {
            rawDescription
        } else {
            null
        }
        return effectiveSummary to effectiveBody
    }

    private fun isSummaryCoveredByDescription(rawSummary: String, rawDescription: String): Boolean {
        if (rawSummary.isBlank() || rawDescription.isBlank()) return false
        if (matchesSummaryPrefix(rawSummary, rawDescription)) return true
        val collapsedSummary = WHITESPACE_RUN.replace(rawSummary, " ")
        val collapsedDescription = WHITESPACE_RUN.replace(rawDescription, " ")
        return matchesSummaryPrefix(collapsedSummary, collapsedDescription)
    }

    private fun matchesSummaryPrefix(summary: String, description: String): Boolean {
        val truncatedMatch = summary.endsWith(ELLIPSIS_SUFFIX) &&
            summary.length > ELLIPSIS_SUFFIX.length &&
            description.startsWith(summary.removeSuffix(ELLIPSIS_SUFFIX))
        if (truncatedMatch) return true

        val summaryPrefix = summary.trimEnd('.', '?', '!')
        if (summaryPrefix.isEmpty()) return false
        val boundary = description.getOrNull(summaryPrefix.length)
        return description.startsWith(summaryPrefix) &&
            (boundary == null || boundary.isWhitespace() || PUNCTUATION.matches(boundary.toString()))
    }

    private fun buildFooterMetadata(doc: Documentation): FooterMetadata? {
        val since = renderNonBlank(doc.since)
        val author = renderNonBlank(doc.author)
        return if (since != null || author != null) {
            FooterMetadata(since = since, author = author)
        } else {
            null
        }
    }

    private fun renderNonBlank(raw: String): String? =
        raw.takeIf { it.isNotBlank() }?.let(::formatDocText)?.takeIf { it.isNotEmpty() }

    private fun formatDocText(raw: String): String =
        InlineTagRenderer.render(HtmlToMarkdownNormalizer.normalize(raw)).trim()
}

/**
 * Merges Groovydoc/Javadoc [doc] into this [HoverModel] across Bands 2, 3, and 4 without duplicating
 * existing fields or introducing raw Markdown string concatenation.
 */
fun HoverModel.withDocumentation(doc: Documentation): HoverModel {
    if (doc.isEmpty()) return this
    val adapted = DocumentationModelAdapter.adapt(doc)
    return copy(
        deprecation = deprecation ?: adapted.deprecation,
        documentation = mergeStructuredDocumentation(documentation, adapted.documentation),
        footer = mergeFooterMetadata(footer, adapted.footer),
    )
}

internal fun mergeStructuredDocumentation(
    existing: StructuredDocumentation?,
    incoming: StructuredDocumentation?,
): StructuredDocumentation? = when {
    existing == null -> incoming
    incoming == null -> existing
    else -> StructuredDocumentation(
        summary = existing.summary.ifBlank { incoming.summary },
        body = existing.body.nonBlankOr(incoming.body),
        params = existing.params.ifEmpty { incoming.params },
        returns = existing.returns.nonBlankOr(incoming.returns),
        throws = existing.throws.ifEmpty { incoming.throws },
        seeAlso = existing.seeAlso.ifEmpty { incoming.seeAlso },
        omittedParamCount = if (existing.params.isEmpty()) incoming.omittedParamCount else existing.omittedParamCount,
    )
}

internal fun mergeFooterMetadata(existing: FooterMetadata?, incoming: FooterMetadata?): FooterMetadata? = when {
    existing == null -> incoming
    incoming == null -> existing
    else -> {
        val existingUrl = existing.externalDocsUrl?.takeIf { it.isNotBlank() }
        val incomingUrl = incoming.externalDocsUrl?.takeIf { it.isNotBlank() }
        val takeIncomingDocs = existingUrl == null && incomingUrl != null
        existing.copy(
            memberSummary = existing.memberSummary.nonBlankOr(incoming.memberSummary),
            fullPackage = existing.fullPackage.nonBlankOr(incoming.fullPackage),
            since = existing.since.nonBlankOr(incoming.since),
            author = existing.author.nonBlankOr(incoming.author),
            artifact = existing.artifact.nonBlankOr(incoming.artifact),
            externalDocsUrl = existingUrl ?: incomingUrl,
            externalDocsLabel = if (takeIncomingDocs) incoming.externalDocsLabel else existing.externalDocsLabel,
        )
    }
}

internal fun HoverModel.applyHoverDocumentationEnrichment(
    doc: Documentation,
    inheritedFrom: SemanticNote? = null,
    statusNoticeOverride: String? = null,
    replaceExistingDoc: Boolean = false,
    clearExistingDoc: Boolean = false,
): HoverModel {
    var model = this
    if (!doc.isEmpty()) {
        model = if (replaceExistingDoc) {
            val adapted = DocumentationModelAdapter.adapt(doc)
            model.copy(
                deprecation = adapted.deprecation ?: model.deprecation,
                documentation = adapted.documentation ?: model.documentation,
                footer = mergeFooterMetadata(model.footer, adapted.footer),
            )
        } else {
            model.withDocumentation(doc)
        }
    } else if (clearExistingDoc) {
        model = model.copy(deprecation = null, documentation = null)
    }
    if (inheritedFrom != null) {
        model = model.copy(semanticNotes = listOf(inheritedFrom) + model.semanticNotes)
    }
    if (statusNoticeOverride != null && model.statusNotice == null) {
        model = model.copy(statusNotice = statusNoticeOverride)
    }
    return model
}

private fun String?.nonBlankOr(fallback: String?): String? =
    this?.takeIf { it.isNotBlank() } ?: fallback?.takeIf { it.isNotBlank() }
