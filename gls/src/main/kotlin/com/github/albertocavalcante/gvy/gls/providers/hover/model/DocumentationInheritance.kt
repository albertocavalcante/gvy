// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.documentation.Documentation

internal const val MAX_DOC_INHERITANCE_DEPTH = 8

private val INHERIT_DOC_REGEX = Regex("""\{@inheritDoc\s*}""")
private val HORIZONTAL_WHITESPACE_REGEX = Regex("""[ \t]{2,}""")

/**
 * Compiler-free `@Override` and `{@inheritDoc}` documentation inheritance helpers.
 */
internal object DocumentationInheritance {

    /**
     * Returns true when any section of [doc] contains an unresolved `{@inheritDoc}` inline tag.
     */
    fun containsInheritDoc(doc: Documentation): Boolean = INHERIT_DOC_REGEX.containsMatchIn(doc.summary) ||
        INHERIT_DOC_REGEX.containsMatchIn(doc.description) ||
        INHERIT_DOC_REGEX.containsMatchIn(doc.returnDoc) ||
        doc.params.values.any(INHERIT_DOC_REGEX::containsMatchIn) ||
        doc.throws.values.any(INHERIT_DOC_REGEX::containsMatchIn)

    /**
     * Merges [parent] documentation into [child]:
     * - When [child] is empty, returns [parent] verbatim.
     * - When [child] contains `{@inheritDoc}`, splices the corresponding section from [parent] wherever
     *   [parent] supplies non-blank text, clears stale duplicated summaries when description is spliced,
     *   and inherits missing `@param`/`@return`/`@throws` entries when prose uses `{@inheritDoc}`.
     */
    fun merge(child: Documentation, parent: Documentation): Documentation {
        if (parent.isEmpty()) return child
        if (child.isEmpty()) return parent

        val parentDescription = parent.description.ifBlank { parent.summary }
        val parentSummary = parent.summary.ifBlank { parent.description }
        val descHadInheritDoc = INHERIT_DOC_REGEX.containsMatchIn(child.description)
        val summaryHadInheritDoc = INHERIT_DOC_REGEX.containsMatchIn(child.summary)
        val inheritsMissingSections = descHadInheritDoc || summaryHadInheritDoc

        val mergedDescription = spliceIfPresent(child.description, parentDescription)
        // Clear summary when description was spliced so DocumentationModelAdapter renders mergedDescription once.
        val mergedSummary = when {
            descHadInheritDoc && mergedDescription.isNotBlank() -> ""
            summaryHadInheritDoc -> spliceIfPresent(child.summary, parentSummary)
            else -> child.summary
        }

        val mergedParams = mergeMapSection(child.params, parent.params, inheritsMissingSections)
        val mergedReturn = when {
            INHERIT_DOC_REGEX.containsMatchIn(child.returnDoc) -> spliceIfPresent(child.returnDoc, parent.returnDoc)
            inheritsMissingSections && child.returnDoc.isBlank() -> parent.returnDoc
            else -> child.returnDoc
        }
        val mergedThrows = mergeMapSection(child.throws, parent.throws, inheritsMissingSections)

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

    /**
     * Cleans redundant horizontal spaces left behind when an unresolved `{@inheritDoc}` tag is stripped.
     */
    fun cleanupResidualSpacing(text: String): String = text
        .lines()
        .joinToString("\n") { line ->
            val trimmedRight = line.trimEnd()
            if (trimmedRight.startsWith("  ") || trimmedRight.startsWith("\t")) {
                trimmedRight
            } else {
                HORIZONTAL_WHITESPACE_REGEX.replace(trimmedRight, " ").trim()
            }
        }
        .trim()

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
        if (!INHERIT_DOC_REGEX.containsMatchIn(target) || inherited.isBlank()) return target
        return INHERIT_DOC_REGEX.replace(target) { inherited.trim() }.trim()
    }
}
