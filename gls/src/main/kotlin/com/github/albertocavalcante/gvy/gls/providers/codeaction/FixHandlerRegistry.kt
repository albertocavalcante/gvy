// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import org.eclipse.lsp4j.TextEdit

/**
 * A function that creates a TextEdit for a specific CodeNarc violation.
 *
 * Returns null if the fix cannot be applied (for example when the diagnostic range is out of bounds,
 * stale, ambiguous, or cannot be rewritten safely without semantic analysis).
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
 * Handler implementations live by category in [FormattingFixHandlers.kt], [ImportFixHandlers.kt],
 * and [ConventionFixHandlers.kt].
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
