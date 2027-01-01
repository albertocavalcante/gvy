// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.documentation.InlineTagRenderer

internal const val MAX_DOC_INHERITANCE_DEPTH = 8
internal const val MAX_INHERIT_DOC_REPLACEMENTS = 4
internal const val MAX_INHERITED_DOC_CHARS = 32_768

private val INHERIT_DOC_REGEX = Regex("""\{@inheritDoc\s*}""")

/**
 * Compiler-free `@Override` and `{@inheritDoc}` documentation inheritance helpers.
 *
 * Restricts `{@inheritDoc}` detection and replacement strictly to prose outside Markdown fenced code
 * blocks and inline code spans, and bounds replacements and cumulative expansion size to prevent
 * exponential amplification across inheritance chains.
 */
internal object DocumentationInheritance {

    /**
     * Returns true when any section of [doc] contains an unresolved `{@inheritDoc}` tag outside code regions.
     */
    fun containsInheritDoc(doc: Documentation): Boolean {
        val proseHasInheritDoc = if (doc.description.isNotBlank()) {
            hasInheritDocOutsideCode(doc.description)
        } else {
            hasInheritDocOutsideCode(doc.summary)
        }
        return proseHasInheritDoc ||
            hasInheritDocOutsideCode(doc.returnDoc) ||
            doc.params.values.any(::hasInheritDocOutsideCode) ||
            doc.throws.values.any(::hasInheritDocOutsideCode)
    }

    /**
     * Merges [parent] documentation into [child], optionally remapping parent `@param` keys via
     * [paramNameMap] (mapping parent parameter names to child parameter names by position):
     * - When [child] is empty, returns [parent] (with remapped `@param` keys).
     * - When [child] contains `{@inheritDoc}` outside code regions, splices the corresponding section
     *   from [parent] (bounded by [MAX_INHERIT_DOC_REPLACEMENTS] and [MAX_INHERITED_DOC_CHARS]), clears
     *   stale duplicated summaries when description is spliced, and inherits missing `@param`/`@return`/`@throws`.
     */
    fun merge(
        child: Documentation,
        parent: Documentation,
        paramNameMap: Map<String, String> = emptyMap(),
    ): Documentation {
        if (parent.isEmpty()) return child
        val remappedParent = remapParams(parent, paramNameMap)
        if (child.isEmpty()) return remappedParent

        val parentDescription = remappedParent.description.ifBlank { remappedParent.summary }
        val parentSummary = remappedParent.summary.ifBlank { remappedParent.description }
        val descHadInheritDoc = hasInheritDocOutsideCode(child.description)
        val summaryHadInheritDoc = child.description.isBlank() && hasInheritDocOutsideCode(child.summary)
        val inheritsMissingSections = descHadInheritDoc || summaryHadInheritDoc

        val mergedDescription = spliceIfPresent(child.description, parentDescription)
        // Clear summary when description was spliced so DocumentationModelAdapter renders mergedDescription once.
        val mergedSummary = when {
            descHadInheritDoc && mergedDescription.isNotBlank() -> ""
            summaryHadInheritDoc -> spliceIfPresent(child.summary, parentSummary)
            else -> child.summary
        }

        val mergedParams = mergeMapSection(child.params, remappedParent.params, inheritsMissingSections)
        val mergedReturn = when {
            hasInheritDocOutsideCode(child.returnDoc) ->
                spliceIfPresent(child.returnDoc, remappedParent.returnDoc)
            inheritsMissingSections && child.returnDoc.isBlank() -> remappedParent.returnDoc
            else -> child.returnDoc
        }
        val mergedThrows = mergeMapSection(child.throws, remappedParent.throws, inheritsMissingSections)

        return child.copy(
            summary = mergedSummary,
            description = mergedDescription,
            params = mergedParams,
            returnDoc = mergedReturn,
            throws = mergedThrows,
        )
    }

    /**
     * Builds the Band 3 provenance note indicating that documentation was inherited from an ancestor method.
     */
    fun inheritedFromNote(ownerSimpleName: String, methodName: String): SemanticNote =
        SemanticNote("Inherited from", CodeFence.inlineCode("$ownerSimpleName.$methodName()"))

    private fun hasInheritDocOutsideCode(text: String): Boolean =
        "{@inheritDoc" in text && InlineTagRenderer.containsOutsideMarkdownCode(text, INHERIT_DOC_REGEX)

    private fun remapParams(parent: Documentation, paramNameMap: Map<String, String>): Documentation {
        if (paramNameMap.isEmpty() || parent.params.isEmpty()) return parent
        val remapped = LinkedHashMap<String, String>(parent.params.size)
        for ((name, desc) in parent.params) {
            remapped[paramNameMap[name] ?: name] = desc
        }
        return parent.copy(params = remapped)
    }

    private fun mergeMapSection(
        childMap: Map<String, String>,
        parentMap: Map<String, String>,
        inheritMissing: Boolean,
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((key, value) in childMap) {
            result[key] = spliceIfPresent(value, parentMap[key].orEmpty())
        }
        if (inheritMissing) {
            for ((key, value) in parentMap) {
                if (key !in result && value.isNotBlank()) {
                    result[key] = value
                }
            }
        }
        return result
    }

    private fun spliceIfPresent(target: String, inherited: String): String {
        if (!hasInheritDocOutsideCode(target) || inherited.isBlank()) return target
        val replacement = inherited.trim()
        var replacementsUsed = 0
        var totalChars = target.length
        val spliced = InlineTagRenderer.transformOutsideMarkdownCode(target) { prose ->
            INHERIT_DOC_REGEX.replace(prose) { match ->
                val growth = (replacement.length - match.value.length).coerceAtLeast(0)
                if (replacementsUsed >= MAX_INHERIT_DOC_REPLACEMENTS ||
                    totalChars + growth > MAX_INHERITED_DOC_CHARS
                ) {
                    ""
                } else {
                    replacementsUsed++
                    totalChars += growth
                    replacement
                }
            }
        }
        return spliced.trim()
    }
}
