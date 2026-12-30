// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.gvy.diagnostics.codenarc.DotClassRangeCalculator
import org.eclipse.lsp4j.TextEdit

/** Zero-argument getter call, e.g. `getFoo()`. */
private val GETTER_CALL = Regex("""^get([A-Z].*)?\(\)$""")

/** Setter call with one argument, e.g. `setFoo(value)`. */
private val SETTER_CALL = Regex("""^set([A-Z].*?)\((.+)\)$""")

/**
 * Fix handler for UnnecessaryPublicModifier rule.
 * Removes the unnecessary `public` keyword from declarations.
 */
internal fun fixUnnecessaryPublicModifier(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    val lineNumber = range.start.line
    if (lineNumber < 0 || lineNumber >= context.lines.size) {
        return null
    }

    val line = context.lines[lineNumber]
    val startIndex = range.start.character
    val endIndex = range.end.character
    if (startIndex < 0 || endIndex > line.length || startIndex > endIndex) {
        return null
    }

    return TextEdit(range, "")
}

/**
 * Fix handler for UnnecessaryDefInVariableDeclaration rule.
 * Removes the unnecessary `def` keyword when an explicit type is already specified.
 */
internal fun fixUnnecessaryDef(context: FixContext): TextEdit = TextEdit(context.diagnostic.range, "")

/**
 * Fix handler for UnnecessaryGetter rule.
 * Converts zero-argument getter calls (`obj.getName()`, `obj.getURL()`) to property access (`obj.name`, `obj.URL`).
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
internal fun fixUnnecessaryGetter(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    if (range.start.line != range.end.line) return null
    val line = context.lines[range.start.line]
    val getterCall = line.substring(range.start.character, range.end.character)
    val match = GETTER_CALL.matchEntire(getterCall) ?: return null
    val propertyPart = match.groupValues[1]
    if (propertyPart.isEmpty()) return null
    return TextEdit(range, toPropertyName(propertyPart))
}

/**
 * Fix handler for UnnecessarySetter rule.
 * Converts single-argument setter calls (`obj.setName(v)`) to property assignments (`obj.name = v`).
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
internal fun fixUnnecessarySetter(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    if (range.start.line != range.end.line) return null
    val line = context.lines[range.start.line]
    val setterCall = line.substring(range.start.character, range.end.character)
    val match = SETTER_CALL.matchEntire(setterCall) ?: return null
    val propertyPart = match.groupValues[1]
    if (propertyPart.isEmpty()) return null
    return TextEdit(range, "${toPropertyName(propertyPart)} = ${match.groupValues[2]}")
}

/**
 * Converts a capitalized accessor suffix (`Name`, `URL`) to its Groovy property name (`name`, `URL`),
 * preserving leading acronyms of two or more uppercase characters.
 */
private fun toPropertyName(propertyPart: String): String =
    if (propertyPart.length >= 2 && propertyPart[0].isUpperCase() && propertyPart[1].isUpperCase()) {
        propertyPart
    } else {
        propertyPart.replaceFirstChar { it.lowercase() }
    }

/**
 * Fix handler for UnnecessaryDotClass rule.
 * Removes the unnecessary `.class` suffix from class literals after revalidating against the current document.
 */
internal fun fixUnnecessaryDotClass(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    if (range.start.line != range.end.line) return null
    val lineNumber = range.start.line
    val startIndex = range.start.character
    val endIndex = range.end.character

    val expected = DotClassRangeCalculator(context.content).calculateRange(context.diagnostic.message, lineNumber)
    if (expected != (startIndex to endIndex) || startIndex == endIndex) return null

    val className = context.lines[lineNumber].substring(startIndex, endIndex).removeSuffix(".class")
    return TextEdit(range, className)
}

/**
 * Fix handler for UnnecessaryGString rule.
 * Converts double-quoted strings without interpolation to single-quoted strings when syntax-safe.
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
internal fun fixUnnecessaryGString(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    if (range.start.line != range.end.line) return null
    val line = context.lines[range.start.line]
    val gstring = line.substring(range.start.character, range.end.character)
    if (!gstring.startsWith("\"") || !gstring.endsWith("\"") || gstring.length < 2) {
        return null
    }

    val content = gstring.substring(1, gstring.length - 1)
    // Single quotes break `'...'`, and `\"` changes meaning in single-quoted Groovy strings.
    if (content.contains("'") || content.contains("\\\"")) {
        return null
    }

    return TextEdit(range, "'$content'")
}
