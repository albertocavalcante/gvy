// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

@file:Suppress("ktlint:standard:function-naming")

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow

/**
 * Tests the structure of the code action that each registered fix rule produces.
 *
 * **Feature: codenarc-lint-fixes, Property 12: Code Action Structure Validity**
 * **Validates: Requirements 6.1, 6.2, 6.3**
 */
class CodeActionStructurePropertyTest {

    private val lintFixAction = LintFixAction()
    private val testUri = "file:///test.groovy"

    /**
     * Code Action Structure Validity
     * **Feature: codenarc-lint-fixes, Property 12: Code Action Structure Validity**
     * **Validates: Requirements 6.1, 6.2, 6.3**
     *
     * Every registered rule produces one CodeAction, which should have:
     * (a) kind equal to CodeActionKind.QuickFix
     * (b) a non-empty title
     * (c) the original diagnostic in its diagnostics list
     * (d) at least one text edit for the document
     */
    @Test
    fun `property - code actions have valid structure`(): Unit = forEveryRule { ruleName, diagnostic, action ->
        // (a) kind equal to CodeActionKind.QuickFix
        assertEquals(CodeActionKind.QuickFix, action.kind, ruleName)

        // (b) a non-empty title
        assertFalse(action.title.isNullOrBlank(), ruleName)

        // (c) the original diagnostic in its diagnostics list
        assertEquals(listOf(diagnostic), action.diagnostics, ruleName)

        // (d) at least one text edit for the document
        assertFalse(action.edit?.changes?.get(testUri).isNullOrEmpty(), ruleName)
    }

    /**
     * Code Action Title Matches Registry
     * **Feature: codenarc-lint-fixes, Property 12: Code Action Structure Validity**
     * **Validates: Requirements 6.3**
     *
     * Every registered rule produces one CodeAction, whose title should match
     * the title registered in FixHandlerRegistry for that rule.
     */
    @Test
    fun `property - code action title matches registry title`(): Unit = forEveryRule { ruleName, _, action ->
        assertEquals(FixHandlerRegistry.getTitle(ruleName), action.title, ruleName)
    }

    /**
     * Code Action Edit Targets Correct URI
     * **Feature: codenarc-lint-fixes, Property 12: Code Action Structure Validity**
     * **Validates: Requirements 6.1**
     *
     * Every registered rule produces one CodeAction, whose edit should change
     * only the URI that was passed to createLintFixActions.
     */
    @Test
    fun `property - code action edit targets correct URI`(): Unit = forEveryRule { ruleName, _, action ->
        assertEquals(setOf(testUri), action.edit?.changes?.keys, ruleName)
        assertFalse(action.edit?.changes?.get(testUri).isNullOrEmpty(), ruleName)
    }

    /** Requires exactly one action from every registered rule, then applies [check] to it. */
    private fun forEveryRule(check: (String, Diagnostic, CodeAction) -> Unit) {
        var checked = 0
        for (ruleName in FixHandlerRegistry.getRegisteredRules()) {
            val (content, diagnostic) = contentForRule(ruleName)
            val actions = assertDoesNotThrow(ruleName) {
                lintFixAction.createLintFixActions(testUri, listOf(diagnostic), content)
            }
            assertEquals(1, actions.size, ruleName)
            check(ruleName, diagnostic, actions.single())
            checked++
        }
        assertEquals(15, checked)
    }

    /**
     * Generates appropriate content and diagnostic for each rule type.
     */
    private fun contentForRule(ruleName: String): Pair<String, Diagnostic> = when (ruleName) {
        "TrailingWhitespace" -> "def x = 1   \n" to createDiagnostic(ruleName, 0, 0, 12)
        "UnnecessarySemicolon" -> "def x = 1;\n" to createDiagnostic(ruleName, 0, 0, 10)
        "ConsecutiveBlankLines" -> "def x = 1\n\n\ndef y = 2\n" to createDiagnostic(ruleName, 1, 0, 0)
        "BlankLineBeforePackage" -> "\n\npackage com.example\n" to createDiagnostic(ruleName, 2, 0, 19)
        "UnusedImport", "DuplicateImport", "UnnecessaryGroovyImport", "ImportFromSamePackage" ->
            "import java.util.List\nclass Test {}\n" to createDiagnostic(ruleName, 0, 0, 21)
        "UnnecessaryPublicModifier" -> "public class Test {}\n" to createDiagnostic(ruleName, 0, 0, 7)
        "UnnecessaryDefInVariableDeclaration" -> "def String x = 'hello'\n" to createDiagnostic(ruleName, 0, 0, 4)
        "UnnecessaryGetter" -> "obj.getName()\n" to createDiagnostic(ruleName, 0, 4, 13)
        "UnnecessarySetter" -> "obj.setName(value)\n" to createDiagnostic(ruleName, 0, 4, 18)
        "UnnecessaryDotClass" -> "def c = String.class\n" to createDiagnostic(ruleName, 0, 8, 20)
        "SpaceBeforeOpeningBrace" -> "class Test{}\n" to createDiagnostic(ruleName, 0, 10, 11)
        "UnnecessaryGString" -> "def x = \"hello\"\n" to createDiagnostic(ruleName, 0, 8, 15)
        else -> error("No test content for rule $ruleName")
    }

    private fun createDiagnostic(ruleName: String, line: Int, startChar: Int, endChar: Int): Diagnostic =
        Diagnostic().apply {
            range = Range(Position(line, startChar), Position(line, endChar))
            message = if (ruleName == "UnnecessaryDotClass") {
                "String.class can be rewritten as String"
            } else {
                "CodeNarc: $ruleName violation"
            }
            source = "CodeNarc"
            code = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(ruleName)
            severity = DiagnosticSeverity.Warning
        }
}
