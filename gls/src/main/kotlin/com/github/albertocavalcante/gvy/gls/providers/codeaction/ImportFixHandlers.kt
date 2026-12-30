// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit

/**
 * Fix handler for import removal rules (UnusedImport, DuplicateImport, UnnecessaryGroovyImport,
 * ImportFromSamePackage). Removes the entire import line including its newline.
 */
internal fun fixRemoveImportLine(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line
    if (lineNumber < 0 || lineNumber >= context.lines.size) {
        return null
    }

    val isLastLine = lineNumber == context.lines.size - 1
    val isSingleLine = context.lines.size == 1

    return when {
        isSingleLine -> {
            val range = Range(
                Position(0, 0),
                Position(0, context.lines[0].length),
            )
            TextEdit(range, "")
        }
        isLastLine -> {
            val previousLineLength = context.lines[lineNumber - 1].length
            val range = Range(
                Position(lineNumber - 1, previousLineLength),
                Position(lineNumber, context.lines[lineNumber].length),
            )
            TextEdit(range, "")
        }
        else -> {
            val range = Range(
                Position(lineNumber, 0),
                Position(lineNumber + 1, 0),
            )
            TextEdit(range, "")
        }
    }
}
