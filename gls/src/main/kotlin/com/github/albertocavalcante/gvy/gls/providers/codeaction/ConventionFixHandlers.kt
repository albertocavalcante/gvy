// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.diagnostics.codenarc.DotClassRangeCalculator
import com.github.albertocavalcante.gvy.diagnostics.codenarc.ModifierRangeCalculator
import com.github.albertocavalcante.gvy.source.Utf16LineIndex
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit

private const val SET_PREFIX = "set"
private const val PUBLIC_KEYWORD = "public"
private const val DEF_KEYWORD = "def"

/** Zero-argument getter call, e.g. `getFoo()`. */
private val GETTER_CALL = Regex("""^get([A-Z].*)?\(\)$""")

/** Setter call with one argument, e.g. `setFoo(value)`. */
private val SETTER_CALL = Regex("""^set([A-Z].*?)\((.+)\)$""")

/**
 * Fix handler for UnnecessaryPublicModifier rule.
 * Removes the unnecessary `public` keyword and its trailing horizontal whitespace from declarations.
 */
internal fun fixUnnecessaryPublicModifier(context: FixContext): TextEdit? = fixUnnecessaryKeyword(
    context = context,
    keyword = PUBLIC_KEYWORD,
) { lineNumber, startIndex ->
    ModifierRangeCalculator.isValidPublicModifierAt(context.content, lineNumber, startIndex)
}

/**
 * Fix handler for UnnecessaryDefInVariableDeclaration rule.
 * Removes the unnecessary `def` keyword and its trailing horizontal whitespace when an explicit type or modifier is
 * already specified.
 */
internal fun fixUnnecessaryDef(context: FixContext): TextEdit? = fixUnnecessaryKeyword(
    context = context,
    keyword = DEF_KEYWORD,
) { lineNumber, startIndex ->
    val ruleName = context.diagnostic.code?.left ?: "UnnecessaryDefInVariableDeclaration"
    ModifierRangeCalculator.isUnnecessaryDefAt(
        source = context.content,
        line = lineNumber,
        column = startIndex,
        ruleName = ruleName,
        message = context.diagnostic.message.orEmpty(),
    )
}

private fun fixUnnecessaryKeyword(
    context: FixContext,
    keyword: String,
    isValidAt: (lineNumber: Int, startIndex: Int) -> Boolean,
): TextEdit? {
    val selected = extractSingleLineText(context) ?: return null
    val range = context.diagnostic.range
    val lineNumber = range.start.line
    val startIndex = range.start.character
    if (selected.trimEnd(' ', '\t') != keyword || !isValidAt(lineNumber, startIndex)) {
        return null
    }

    val line = context.lines[lineNumber]
    var deleteEnd = range.end.character
    while (deleteEnd < line.length && (line[deleteEnd] == ' ' || line[deleteEnd] == '\t')) {
        deleteEnd++
    }
    return TextEdit(Range(Position(lineNumber, startIndex), Position(lineNumber, deleteEnd)), "")
}

/**
 * Fix handler for UnnecessaryGetter rule.
 * Converts zero-argument getter calls (`obj.getName()`, `obj.getURL()`) to property access (`obj.name`, `obj.URL`).
 */
internal fun fixUnnecessaryGetter(context: FixContext): TextEdit? {
    val getterCall = extractSingleLineText(context) ?: return null
    val propertyPart = GETTER_CALL.matchEntire(getterCall)?.groupValues?.get(1).orEmpty()
    return propertyPart.takeIf { it.isNotEmpty() }?.let { TextEdit(context.diagnostic.range, toPropertyName(it)) }
}

/**
 * Fix handler for UnnecessarySetter rule.
 * Converts single-argument setter calls (`obj.setName(v)`) to property assignments (`obj.name = v`).
 * Rejects multi-argument calls or unbalanced argument spans using [GroovyTokenIndex].
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
internal fun fixUnnecessarySetter(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    if (range.start.line != range.end.line) return null
    val lineNumber = range.start.line
    if (lineNumber < 0 || lineNumber >= context.lines.size) return null
    val line = context.lines[lineNumber]
    val startChar = range.start.character
    val endChar = range.end.character
    if (startChar < 0 || endChar > line.length || startChar >= endChar) return null

    val setterCall = line.substring(startChar, endChar)
    val match = SETTER_CALL.matchEntire(setterCall) ?: return null
    val propertyPart = match.groupValues[1]
    val argument = match.groupValues[2]
    if (propertyPart.isEmpty() || argument.isBlank()) return null

    val lineStart = Utf16LineIndex(context.content).lineStart(lineNumber)
    val openOffset = lineStart + startChar + SET_PREFIX.length + propertyPart.length
    val closeOffset = lineStart + endChar - 1
    val tokens = GroovyTokenIndex.build(context.content)
    if (!hasSingleArgument(context.content, openOffset, closeOffset, tokens)) return null

    return TextEdit(range, "${toPropertyName(propertyPart)} = $argument")
}

private class DelimiterBalance {
    private var parens = 0
    private var brackets = 0
    private var braces = 0

    fun accept(ch: Char, isFinal: Boolean): Boolean = when (ch) {
        '(' -> {
            parens++
            true
        }
        ')' -> {
            parens--
            parens > 0 || (parens == 0 && isFinal)
        }
        '[' -> {
            brackets++
            true
        }
        ']' -> {
            brackets--
            brackets >= 0
        }
        '{' -> {
            braces++
            true
        }
        '}' -> {
            braces--
            braces >= 0
        }
        ',' -> !(parens == 1 && brackets == 0 && braces == 0)
        else -> true
    }

    fun isBalanced(): Boolean = parens == 0 && brackets == 0 && braces == 0
}

private fun hasSingleArgument(content: String, openOffset: Int, closeOffset: Int, tokens: GroovyTokenIndex): Boolean {
    if (!tokens.isCodeAt(openOffset) || !tokens.isCodeAt(closeOffset)) return false
    val balance = DelimiterBalance()
    val valid = (openOffset..closeOffset).all { offset ->
        !tokens.isCodeAt(offset) || balance.accept(content[offset], offset == closeOffset)
    }
    return valid && balance.isBalanced()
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
 * Converts single-line double-quoted strings without interpolation to single-quoted strings when syntax-safe.
 */
internal fun fixUnnecessaryGString(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    val gstring = extractSingleLineText(context)?.takeIf {
        isStandaloneDoubleQuoted(context.lines[range.start.line], range.start.character, range.end.character, it)
    } ?: return null

    val content = gstring.substring(1, gstring.length - 1)
    return TextEdit(range, "'$content'").takeIf { isSafeForSingleQuotedString(content) }
}

private fun extractSingleLineText(context: FixContext): String? {
    val range = context.diagnostic.range
    val lineNumber = range.start.line
    val line = if (lineNumber == range.end.line) context.lines.getOrNull(lineNumber) else null
    val startChar = range.start.character
    val endChar = range.end.character
    return if (line != null && startChar in 0 until endChar && endChar <= line.length) {
        line.substring(startChar, endChar)
    } else {
        null
    }
}

private fun isStandaloneDoubleQuoted(line: String, startChar: Int, endChar: Int, text: String): Boolean {
    val hasDoubleQuotes = text.length >= 2 && text.startsWith('"') && text.endsWith('"')
    val hasAdjacentQuote = line.getOrNull(startChar - 1) == '"' || line.getOrNull(endChar) == '"'
    return hasDoubleQuotes && !hasAdjacentQuote
}

private fun isSafeForSingleQuotedString(content: String): Boolean {
    var index = 0
    var safe = true
    while (safe && index < content.length) {
        val ch = content[index]
        when {
            ch == '\\' -> {
                val next = content.getOrNull(index + 1)
                safe = next != null && next != '"' && next != '$'
                index += 2
            }
            ch == '\'' || ch == '"' -> safe = false
            ch == '$' && startsGStringInterpolation(content.getOrNull(index + 1)) -> safe = false
            else -> index++
        }
    }
    return safe
}

private fun startsGStringInterpolation(next: Char?): Boolean =
    next != null && (next == '{' || Character.isJavaIdentifierStart(next))
