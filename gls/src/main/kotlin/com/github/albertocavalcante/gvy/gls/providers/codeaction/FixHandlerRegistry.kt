// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit

/**
 * A function that creates a TextEdit for a specific CodeNarc violation.
 *
 * Returns null if the fix cannot be applied.
 *
 * Handlers should return null in scenarios such as:
 * - The input context is malformed or missing required information
 *   (e.g., the violation location is out of bounds)
 * - The code pattern is too complex or ambiguous to fix automatically
 *   (e.g., nested string interpolations with special characters)
 * - The fix would require semantic understanding not available in the context
 *   (e.g., determining correct import for ambiguous class name)
 * - The violation is detected, but the code is already in a valid state
 *   (e.g., whitespace already removed by another process)
 * - The handler encounters an edge case it doesn't support
 *   (e.g., unusual Groovy syntax variations)
 *
 * Example: A handler for removing trailing whitespace should return null if:
 * - The line number in the diagnostic is beyond the file's line count
 * - The line contains only whitespace (removing might change semantics)
 * - The whitespace is inside a multi-line string literal
 */
typealias FixHandler = (FixContext) -> TextEdit?

/**
 * Registration data for a single fix handler.
 *
 * @property handler The function that applies the fix
 * @property title The human-readable title for the code action
 */
private data class FixRegistration(val handler: FixHandler, val title: String)

/**
 * Registry of fix handlers keyed by CodeNarc rule name.
 * Provides O(1) lookup for fix handlers and their associated titles.
 *
 * Uses a single map design to ensure handler-title pairs are always synchronized.
 */
object FixHandlerRegistry {
    private val registeredFixes: Map<String, FixRegistration> = mapOf(
        // Phase 1: Whitespace/Formatting
        "TrailingWhitespace" to FixRegistration(
            handler = ::fixTrailingWhitespace,
            title = "Remove trailing whitespace",
        ),
        "UnnecessarySemicolon" to FixRegistration(
            handler = ::fixUnnecessarySemicolon,
            title = "Remove unnecessary semicolon",
        ),
        "ConsecutiveBlankLines" to FixRegistration(
            handler = ::fixConsecutiveBlankLines,
            title = "Remove consecutive blank lines",
        ),
        "BlankLineBeforePackage" to FixRegistration(
            handler = ::fixBlankLineBeforePackage,
            title = "Remove blank lines before package",
        ),
        "SpaceBeforeOpeningBrace" to FixRegistration(
            handler = ::fixSpaceBeforeOpeningBrace,
            title = "Add space before opening brace",
        ),

        // Phase 2: Import Cleanup
        "UnusedImport" to FixRegistration(
            handler = ::fixRemoveImportLine,
            title = "Remove unused import",
        ),
        "DuplicateImport" to FixRegistration(
            handler = ::fixRemoveImportLine,
            title = "Remove duplicate import",
        ),
        "UnnecessaryGroovyImport" to FixRegistration(
            handler = ::fixRemoveImportLine,
            title = "Remove unnecessary import",
        ),
        "ImportFromSamePackage" to FixRegistration(
            handler = ::fixRemoveImportLine,
            title = "Remove same-package import",
        ),

        // Phase 3: Convention Fixes
        "UnnecessaryPublicModifier" to FixRegistration(
            handler = ::fixUnnecessaryPublicModifier,
            title = "Remove unnecessary 'public'",
        ),
        "UnnecessaryDefInVariableDeclaration" to FixRegistration(
            handler = ::fixUnnecessaryDef,
            title = "Remove unnecessary 'def'",
        ),
        "UnnecessaryGetter" to FixRegistration(
            handler = ::fixUnnecessaryGetter,
            title = "Use property access",
        ),
        "UnnecessarySetter" to FixRegistration(
            handler = ::fixUnnecessarySetter,
            title = "Use property assignment",
        ),
        "UnnecessaryDotClass" to FixRegistration(
            handler = ::fixUnnecessaryDotClass,
            title = "Remove '.class'",
        ),
        "UnnecessaryGString" to FixRegistration(
            handler = ::fixUnnecessaryGString,
            title = "Use single-quoted string",
        ),
    )

    /**
     * Gets the fix handler for a given CodeNarc rule name.
     * @param ruleName The CodeNarc rule name (e.g., "TrailingWhitespace")
     * @return The fix handler function, or null if no handler is registered
     */
    fun getHandler(ruleName: String): FixHandler? = registeredFixes[ruleName]?.handler

    /**
     * Gets the title for a fix action for a given rule.
     * @param ruleName The CodeNarc rule name
     * @return The human-readable title for the fix action
     */
    fun getTitle(ruleName: String): String = registeredFixes[ruleName]?.title ?: "Fix $ruleName"

    /**
     * Returns all registered rule names.
     * Useful for testing and introspection.
     *
     * @return Set of all registered CodeNarc rule names
     */
    fun getRegisteredRules(): Set<String> = registeredFixes.keys

    /**
     * Returns all registered rules with their titles.
     * Useful for testing and generating documentation.
     *
     * @return Map of rule names to their human-readable titles
     */
    fun getRegisteredRulesWithTitles(): Map<String, String> = registeredFixes.mapValues { it.value.title }
}

// ============================================================================
// Fix Handler Implementations
// ============================================================================

/** Zero-argument getter call, e.g. `getFoo()`. */
private val GETTER_CALL = Regex("""^get([A-Z].*)?\(\)$""")

/** Setter call with one argument, e.g. `setFoo(value)`. */
private val SETTER_CALL = Regex("""^set([A-Z].*?)\((.+)\)$""")

/**
 * Fix handler for TrailingWhitespace rule.
 * Removes trailing whitespace from the affected line.
 *
 * **Feature: codenarc-lint-fixes, Property 3: Trailing Whitespace Removal**
 * **Validates: Requirements 2.1**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that removes trailing whitespace, or null if the fix cannot be applied
 */
private fun fixTrailingWhitespace(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line

    // Validate line number is within bounds
    if (lineNumber < 0 || lineNumber >= context.lines.size) {
        return null
    }

    val line = context.lines[lineNumber]
    val trimmedLine = line.trimEnd()

    // Return null if no trailing whitespace to remove (no-op case)
    if (line == trimmedLine) {
        return null
    }

    // Create TextEdit to remove only the trailing whitespace (minimal edit)
    val range = Range(
        Position(lineNumber, trimmedLine.length),
        Position(lineNumber, line.length),
    )

    return TextEdit(range, "")
}

/**
 * Fix handler for UnnecessarySemicolon rule.
 * Removes the unnecessary semicolon from the end of a statement.
 *
 * **Feature: codenarc-lint-fixes, Property 4: Semicolon Removal**
 * **Validates: Requirements 2.2**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that removes the semicolon, or null if the fix cannot be applied
 */
private fun fixUnnecessarySemicolon(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line

    // Validate line number is within bounds
    if (lineNumber < 0 || lineNumber >= context.lines.size) {
        return null
    }

    val line = context.lines[lineNumber]

    // Find the semicolon position - it should be at the end of the trimmed content
    val trimmedLine = line.trimEnd()
    if (trimmedLine.isEmpty() || trimmedLine.last() != ';') {
        return null
    }

    val semicolonIndex = trimmedLine.length - 1

    // Create TextEdit to remove only the semicolon (preserving any trailing whitespace)
    val range = Range(
        Position(lineNumber, semicolonIndex),
        Position(lineNumber, semicolonIndex + 1),
    )

    return TextEdit(range, "")
}

/**
 * Fix handler for ConsecutiveBlankLines rule.
 * Reduces multiple consecutive blank lines to a single blank line.
 *
 * **Feature: codenarc-lint-fixes, Property 5: Consecutive Blank Lines Reduction**
 * **Validates: Requirements 2.3**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that removes extra blank lines, or null if the fix cannot be applied
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
private fun fixConsecutiveBlankLines(context: FixContext): TextEdit? {
    val lines = context.lines
    val diagnosticLine = context.diagnostic.range.start.line

    // Validate line number is within bounds
    if (diagnosticLine < 0 || diagnosticLine >= lines.size) {
        return null
    }

    // CodeNarc reports a raw 0-based index that the diagnostic provider may treat as 1-based, so the
    // diagnostic can sit on the blank run or on the line just above it. Accept both conventions.
    val run = blankRunAt(lines, diagnosticLine) ?: blankRunAt(lines, diagnosticLine + 1) ?: return null

    // Nothing to fix for a single blank line
    if (run.last - run.first + 1 <= 1) {
        return null
    }

    // Keep the first blank line; remove from the start of the second through the end of the run
    return TextEdit(Range(Position(run.first + 1, 0), Position(run.last + 1, 0)), "")
}

/** Returns the maximal run of blank lines containing [line], or null when [line] is out of range or not blank. */
private fun blankRunAt(lines: List<String>, line: Int): IntRange? {
    if (line < 0 || line >= lines.size || !lines[line].isBlank()) return null
    var first = line
    while (first > 0 && lines[first - 1].isBlank()) first--
    var last = line
    while (last + 1 < lines.size && lines[last + 1].isBlank()) last++
    return first..last
}

/**
 * Returns the index of the `package` declaration, skipping blank lines, line comments, and block comments,
 * or null when the first code line is not a package declaration.
 */
private fun findPackageLine(lines: List<String>): Int? {
    var inBlockComment = false
    for ((index, raw) in lines.withIndex()) {
        val (text, stillInBlock) = stripComments(raw.trim(), inBlockComment)
        inBlockComment = stillInBlock
        if (text.isNotEmpty() && !text.startsWith("//") && !text.startsWith("#!")) {
            return if (text.startsWith("package ") || text.startsWith("package\t")) index else null
        }
    }
    return null
}

/** Removes leading block comments from [text]; returns the remaining code and whether a block comment is still open. */
private fun stripComments(text: String, startInBlock: Boolean): Pair<String, Boolean> {
    var rest = text
    var inBlock = startInBlock
    var done = false
    while (!done) {
        if (inBlock) {
            val close = rest.indexOf("*/")
            if (close < 0) {
                rest = ""
                done = true
            } else {
                rest = rest.substring(close + 2).trim()
                inBlock = false
            }
        } else if (rest.startsWith("/*")) {
            inBlock = true
            rest = rest.substring(2)
        } else {
            done = true
        }
    }
    return rest to inBlock
}

/**
 * Fix handler for BlankLineBeforePackage rule.
 * Removes the run of blank lines before the package statement that the diagnostic points at.
 *
 * CodeNarc reports a raw 0-based index, so the diagnostic may sit on a blank line, on the line above it, or
 * (as older tests assumed) on the package line itself. The package line is located by scanning the text.
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that removes the blank lines, or null if the fix cannot be applied
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
private fun fixBlankLineBeforePackage(context: FixContext): TextEdit? {
    val lines = context.lines
    val diagnosticLine = context.diagnostic.range.start.line
    if (diagnosticLine < 0 || diagnosticLine >= lines.size) {
        return null
    }

    val packageLine = findPackageLine(lines) ?: return null
    if (packageLine == 0) {
        return null
    }

    val run = if (diagnosticLine >= packageLine) {
        blankRunAt(lines, packageLine - 1)
    } else {
        blankRunAt(lines, diagnosticLine) ?: blankRunAt(lines, diagnosticLine + 1)
    } ?: return null

    // Only runs that precede the package statement
    if (run.last >= packageLine) {
        return null
    }

    return TextEdit(Range(Position(run.first, 0), Position(run.last + 1, 0)), "")
}

/**
 * Fix handler for SpaceBeforeOpeningBrace rule.
 * Adds a space before an opening brace when it's missing.
 *
 * **Feature: codenarc-lint-fixes**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that adds a space before the brace, or null if the fix cannot be applied
 */
@Suppress("ReturnCount") // Multiple early returns for clarity in validation chain
private fun fixSpaceBeforeOpeningBrace(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    val lineNumber = range.start.line

    if (lineNumber < 0 || lineNumber >= context.lines.size) return null

    val line = context.lines[lineNumber]
    val braceIndex = range.start.character

    // Validate brace position
    if (braceIndex < 0 || braceIndex >= line.length || line[braceIndex] != '{') {
        return null
    }

    // Already has whitespace - no-op
    if (braceIndex > 0 && line[braceIndex - 1].isWhitespace()) {
        return null
    }

    // Insert space before brace
    return TextEdit(
        Range(Position(lineNumber, braceIndex), Position(lineNumber, braceIndex)),
        " ",
    )
}

/**
 * Fix handler for import removal rules (UnusedImport, DuplicateImport, UnnecessaryGroovyImport, ImportFromSamePackage).
 * Removes the entire import line including the newline character.
 *
 * **Feature: codenarc-lint-fixes, Property 6: Import Line Removal**
 * **Validates: Requirements 3.1, 3.2, 3.3, 3.4**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that removes the import line, or null if the fix cannot be applied
 */
private fun fixRemoveImportLine(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line

    // Validate line number is within bounds
    if (lineNumber < 0 || lineNumber >= context.lines.size) {
        return null
    }

    val isLastLine = lineNumber == context.lines.size - 1
    val isSingleLine = context.lines.size == 1

    return when {
        // Single line file: remove entire content
        isSingleLine -> {
            val range = Range(
                Position(0, 0),
                Position(0, context.lines[0].length),
            )
            TextEdit(range, "")
        }
        // Last line: remove from end of previous line (including newline) to end of this line
        isLastLine -> {
            val previousLineLength = context.lines[lineNumber - 1].length
            val range = Range(
                Position(lineNumber - 1, previousLineLength),
                Position(lineNumber, context.lines[lineNumber].length),
            )
            TextEdit(range, "")
        }
        // First line or middle line: remove from start of line to start of next line
        else -> {
            val range = Range(
                Position(lineNumber, 0),
                Position(lineNumber + 1, 0),
            )
            TextEdit(range, "")
        }
    }
}

// ============================================================================
// Phase 3: Convention Fix Handler Implementations
// ============================================================================

/**
 * Fix handler for UnnecessaryPublicModifier rule.
 * Removes the unnecessary `public` keyword from declarations.
 *
 * In Groovy, the `public` modifier is implicit for classes, methods, and fields,
 * so it's considered unnecessary and can be removed.
 *
 * **Feature: codenarc-lint-fixes, Property 7: Public Modifier Removal**
 * **Validates: Requirements 4.1**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that removes "public ", or null if the fix cannot be applied
 */
private fun fixUnnecessaryPublicModifier(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    val lineNumber = range.start.line

    // Validate line number is within bounds
    if (lineNumber < 0 || lineNumber >= context.lines.size) {
        return null
    }

    val line = context.lines[lineNumber]
    val startIndex = range.start.character
    val endIndex = range.end.character

    // Validate that the diagnostic's range is within the line's bounds
    if (startIndex < 0 || endIndex > line.length || startIndex > endIndex) {
        return null
    }

    // Use the diagnostic's range directly to ensure the fix is applied
    // to the correct location, even if "public" appears multiple times on the line
    // (e.g., in a string literal before the actual modifier).
    // CodeNarc provides the precise location of the violation.
    return TextEdit(range, "")
}

// Placeholder fix handler implementations - will be implemented in later tasks
// These functions return null until their respective implementation tasks are completed.
// The FunctionOnlyReturningConstant warning is expected for placeholders.

/**
 * Fix handler for UnnecessaryDefInVariableDeclaration rule.
 * Removes the unnecessary `def` keyword when a type is already specified.
 *
 * In Groovy, when a variable declaration includes an explicit type, the `def` keyword
 * is redundant and can be removed. For example: `def String x` becomes `String x`.
 *
 * **Feature: codenarc-lint-fixes, Property 8: Def Keyword Removal**
 * **Validates: Requirements 4.2**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that removes "def ", or null if the fix cannot be applied
 */
private fun fixUnnecessaryDef(context: FixContext): TextEdit? {
    // Range validation is handled by LintFixAction.isValidRange() before this handler is called.
    // Use the diagnostic's range directly to ensure the fix is applied
    // to the correct location. CodeNarc provides the precise location of the violation.
    return TextEdit(context.diagnostic.range, "")
}

/**
 * Fix handler for UnnecessaryGetter rule.
 * Converts getter method calls to property access syntax.
 *
 * In Groovy, `obj.getName()` can be simplified to `obj.name` (property access).
 * For acronyms like `getURL()`, the property name preserves the case: `URL`.
 *
 * The handler extracts the property name from the getter method name by:
 * 1. Removing the "get" prefix
 * 2. Lowercasing the first character, unless it's followed by another uppercase
 *    letter (indicating an acronym like URL, ID, URI, etc.)
 *
 * **Feature: codenarc-lint-fixes, Property 9: Getter to Property Access**
 * **Validates: Requirements 4.3**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that replaces the getter call with property access, or null if the fix cannot be applied
 */
private fun fixUnnecessaryGetter(context: FixContext): TextEdit? {
    // Range validation is handled by LintFixAction.isValidRange() before this handler is called.
    val range = context.diagnostic.range
    val lineNumber = range.start.line
    val line = context.lines[lineNumber]
    val startIndex = range.start.character
    val endIndex = range.end.character

    // Extract the getter call from the line using the diagnostic range
    val getterCall = line.substring(startIndex, endIndex)

    // Parse the getter call to extract the property name
    // Expected format: "getXxx()" (zero-argument getter call only)
    val match = GETTER_CALL.matchEntire(getterCall) ?: return null

    val propertyPart = match.groupValues[1]
    if (propertyPart.isEmpty()) {
        return null // "get()" is not a valid getter
    }

    // Convert to property name:
    // - If the property part starts with two uppercase letters (acronym like URL, ID),
    //   keep the original case
    // - Otherwise, lowercase the first character
    val propertyName = if (propertyPart.length >= 2 &&
        propertyPart[0].isUpperCase() &&
        propertyPart[1].isUpperCase()
    ) {
        // Acronym case: keep as-is (e.g., URL, ID, URI)
        propertyPart
    } else {
        // Standard case: lowercase first character (e.g., Name -> name)
        propertyPart.replaceFirstChar { it.lowercase() }
    }

    return TextEdit(range, propertyName)
}

/**
 * Fix handler for UnnecessarySetter rule.
 * Converts setter method calls to property assignment syntax.
 *
 * In Groovy, `obj.setName(value)` can be simplified to `obj.name = value` (property assignment).
 * For acronyms like `setURL(url)`, the property name preserves the case: `URL = url`.
 *
 * The handler extracts the property name from the setter method name by:
 * 1. Removing the "set" prefix
 * 2. Lowercasing the first character, unless it's followed by another uppercase
 *    letter (indicating an acronym like URL, ID, URI, etc.)
 * 3. Extracting the argument value from within the parentheses
 *
 * **Feature: codenarc-lint-fixes, Property 10: Setter to Property Assignment**
 * **Validates: Requirements 4.4**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that replaces the setter call with property assignment, or null if the fix cannot be applied
 */
private fun fixUnnecessarySetter(context: FixContext): TextEdit? {
    // Range validation is handled by LintFixAction.isValidRange() before this handler is called.
    val range = context.diagnostic.range
    val lineNumber = range.start.line
    val line = context.lines[lineNumber]
    val startIndex = range.start.character
    val endIndex = range.end.character

    // Extract the setter call from the line using the diagnostic range
    val setterCall = line.substring(startIndex, endIndex)

    // Parse the setter call to extract the property name and argument
    // Expected format: "setXxx(value)" where value can be any expression
    val match = SETTER_CALL.matchEntire(setterCall) ?: return null

    val propertyPart = match.groupValues[1]
    val argumentValue = match.groupValues[2]

    if (propertyPart.isEmpty()) {
        return null // "set()" is not a valid setter
    }

    // Convert to property name:
    // - If the property part starts with two uppercase letters (acronym like URL, ID),
    //   keep the original case
    // - Otherwise, lowercase the first character
    val propertyName = if (propertyPart.length >= 2 &&
        propertyPart[0].isUpperCase() &&
        propertyPart[1].isUpperCase()
    ) {
        // Acronym case: keep as-is (e.g., URL, ID, URI)
        propertyPart
    } else {
        // Standard case: lowercase first character (e.g., Name -> name)
        propertyPart.replaceFirstChar { it.lowercase() }
    }

    // Create the property assignment: "propertyName = value"
    val propertyAssignment = "$propertyName = $argumentValue"

    return TextEdit(range, propertyAssignment)
}

/**
 * Fix handler for UnnecessaryDotClass rule.
 * Removes the unnecessary `.class` suffix from class literals.
 *
 * In Groovy, `String.class` can be simplified to just `String` since Groovy
 * automatically treats class names as Class objects when needed.
 *
 * The handler extracts the class name by removing the `.class` suffix from
 * the class literal. It handles:
 * - Simple class names: `String.class` -> `String`
 * - Fully qualified names: `java.lang.String.class` -> `java.lang.String`
 * - Inner classes: `Map.Entry.class` -> `Map.Entry`
 *
 * **Feature: codenarc-lint-fixes**
 * **Validates: Requirements 4.5**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that removes ".class" suffix, or null if the fix cannot be applied
 */
private fun fixUnnecessaryDotClass(context: FixContext): TextEdit? {
    // Range validation is handled by LintFixAction.isValidRange() before this handler is called.
    val range = context.diagnostic.range
    if (range.start.line != range.end.line) return null
    val lineNumber = range.start.line
    val line = context.lines[lineNumber]
    val startIndex = range.start.character
    val endIndex = range.end.character

    // Extract the class literal from the line using the diagnostic range
    val classLiteral = line.substring(startIndex, endIndex)

    val className = classLiteral.removeSuffix(".class")
    if (className.isEmpty() || className == classLiteral) return null

    // A line-only diagnostic cannot distinguish code from multiline strings or comments.
    val textIndex = TextIndex(context.content)
    val startOffset = textIndex.offsetOf(range.start)
    val endOffset = textIndex.offsetOf(range.end)
    val tokens = GroovyTokenIndex.build(context.content)
    return if ((startOffset until endOffset).all(tokens::isCodeAt)) {
        TextEdit(range, className)
    } else {
        null
    }
}

/**
 * Fix handler for UnnecessaryGString rule.
 * Converts GStrings (double-quoted strings without interpolation) to single-quoted strings.
 *
 * In Groovy, double-quoted strings (GStrings) support string interpolation, but when
 * no interpolation is used, single-quoted strings are preferred for clarity and
 * slight performance benefit.
 *
 * The handler:
 * 1. Validates the text at the diagnostic range is a double-quoted string
 * 2. Extracts the string content (without quotes)
 * 3. Returns null if the content contains single quotes (would break syntax)
 * 4. Returns a TextEdit replacing double quotes with single quotes
 *
 * Examples:
 * - `"hello"` -> `'hello'`
 * - `""` -> `''`
 * - `"it's"` -> null (cannot convert, contains single quote)
 *
 * **Feature: codenarc-lint-fixes**
 *
 * @param context The fix context containing diagnostic and source information
 * @return A TextEdit that converts to single-quoted string, or null if the fix cannot be applied
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
private fun fixUnnecessaryGString(context: FixContext): TextEdit? {
    // Range validation is handled by LintFixAction.isValidRange() before this handler is called.
    val range = context.diagnostic.range
    val lineNumber = range.start.line
    val line = context.lines[lineNumber]
    val startIndex = range.start.character
    val endIndex = range.end.character

    // Extract the string from the line using the diagnostic range
    val gstring = line.substring(startIndex, endIndex)

    // Validate it's a double-quoted string
    if (!gstring.startsWith("\"") || !gstring.endsWith("\"") || gstring.length < 2) {
        return null
    }

    // Extract the content (without the surrounding quotes)
    val content = gstring.substring(1, gstring.length - 1)

    // If the content contains single quotes, we cannot convert
    // (it would break the syntax: 'it's' is invalid)
    if (content.contains("'")) {
        return null
    }

    // If the content contains escaped double quotes (\"), we cannot convert
    // (in single-quoted strings, \" is treated as literal backslash + quote, not an escaped quote)
    if (content.contains("\\\"")) {
        return null
    }

    // Create the single-quoted string
    val singleQuotedString = "'$content'"

    return TextEdit(range, singleQuotedString)
}
