// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import org.eclipse.lsp4j.Range

/**
 * Compiler-free semantic classification for a hover card.
 */
enum class HoverSymbolKind {
    // Groovy declarations & expressions
    CLASS,
    INTERFACE,
    ENUM,
    TRAIT,
    ANNOTATION_TYPE,
    METHOD,
    EXTENSION_METHOD,
    CONSTRUCTOR,
    PROPERTY,
    FIELD,
    ENUM_CONSTANT,
    PARAMETER,
    LOCAL_VARIABLE,
    CLOSURE,
    OPERATOR,
    IMPORT,
    PACKAGE,
    LITERAL_CONTEXTUAL,
    PRIMITIVE_TYPE,
    EXPRESSION_FALLBACK,

    // Jenkins DSL & pipeline symbols
    JENKINS_STEP,
    JENKINS_SHARED_LIBRARY,
    JENKINS_DECLARATIVE_SECTION,
    JENKINS_DECLARATIVE_DIRECTIVE,
    JENKINS_DECLARATIVE_OPTION,
    JENKINS_DECLARATIVE_AGENT,
    JENKINS_DECLARATIVE_AGENT_OPTION,
    JENKINS_PARAMETER,
    JENKINS_GLOBAL_VARIABLE,
}

/**
 * Visual emphasis level for provenance tags in rich hover profiles.
 */
enum class BadgeTone {
    ORIGIN_PILL,
    TYPE_ACCENT,
    WARNING,
    MUTED,
}

/**
 * Short provenance tag displayed in Band 1 of a hover card.
 *
 * Rejects blank strings and redundant JVM/Groovy modifiers already communicated by the signature block.
 */
data class ProvenanceTag(val label: String, val tone: BadgeTone = BadgeTone.ORIGIN_PILL) {
    init {
        val normalized = label.trim()
        require(normalized.isNotEmpty()) { "ProvenanceTag label must not be blank" }
        require(normalized.lowercase() !in BANNED_MODIFIER_LABELS) {
            "ProvenanceTag must not repeat redundant modifier '$label'"
        }
    }

    companion object {
        private val BANNED_MODIFIER_LABELS = setOf("public", "static", "override", "abstract", "final")
    }
}

/**
 * Band 1 provenance header: optional enclosing container plus at most two provenance tags.
 */
data class ProvenanceHeader(val container: String? = null, val tags: List<ProvenanceTag> = emptyList()) {
    init {
        require(tags.size <= MAX_PROVENANCE_TAGS) {
            "ProvenanceHeader allows at most $MAX_PROVENANCE_TAGS tags, got ${tags.size}"
        }
    }

    companion object {
        const val MAX_PROVENANCE_TAGS = 2
    }
}

/**
 * Band 2 signature code block and optional one-line context header directly above it.
 */
data class SignatureBlock(
    val code: String,
    val contextHeaderLine: String? = null,
    val language: String = "groovy",
    val parametersElidedInSignature: Boolean = false,
)

/**
 * Band 2 deprecation callout rendered immediately beneath the signature block.
 */
data class DeprecationNotice(val message: String, val since: String? = null, val forRemoval: Boolean = false)

/**
 * Short labeled semantic note shown at the top of Band 3 (e.g., allowed contexts, valid values, properties).
 */
data class SemanticNote(val label: String, val value: String)

/**
 * Parameter documentation item rendered in Band 3 without Markdown tables.
 */
data class DocumentedParam(
    val name: String,
    val type: String? = null,
    val defaultValue: String? = null,
    val required: Boolean = false,
    val validValues: List<String> = emptyList(),
    val description: String = "",
)

/**
 * Exception entry rendered under `**Throws**` in Band 3.
 */
data class DocumentedThrows(val exception: String, val description: String)

/**
 * Band 3 structured documentation model.
 */
data class StructuredDocumentation(
    val summary: String = "",
    val body: String? = null,
    val params: List<DocumentedParam> = emptyList(),
    val returns: String? = null,
    val throws: List<DocumentedThrows> = emptyList(),
    val seeAlso: List<String> = emptyList(),
    val omittedParamCount: Int = 0,
) {
    init {
        require(omittedParamCount >= 0) { "omittedParamCount must be non-negative, got $omittedParamCount" }
    }
}

/**
 * Band 4 quiet italic footer metadata.
 */
data class FooterMetadata(
    val memberSummary: String? = null,
    val fullPackage: String? = null,
    val since: String? = null,
    val author: String? = null,
    val artifact: String? = null,
    val externalDocsUrl: String? = null,
    val externalDocsLabel: String = "Documentation",
)

/**
 * Compiler-free intermediate representation for a 4-band LSP hover card.
 */
data class HoverModel(
    val kind: HoverSymbolKind,
    val provenance: ProvenanceHeader? = null,
    val signature: SignatureBlock,
    val deprecation: DeprecationNotice? = null,
    val semanticNotes: List<SemanticNote> = emptyList(),
    val documentation: StructuredDocumentation? = null,
    val footer: FooterMetadata? = null,
    val statusNotice: String? = null,
    val range: Range? = null,
)
