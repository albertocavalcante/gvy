// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.gvy.gls.providers.imports.ImportLineParser
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit

/**
 * Fix handler for import removal rules (UnusedImport, DuplicateImport, UnnecessaryGroovyImport,
 * ImportFromSamePackage). Removes the entire import line including its newline only when the line
 * holds a single complete import statement.
 */
internal fun fixRemoveImportLine(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line
    val line = context.lines.getOrNull(lineNumber) ?: return null
    if (ImportLineParser.parse(line) == null) {
        return null
    }

    val isLastLine = lineNumber == context.lines.size - 1
    val isSingleLine = context.lines.size == 1

    return when {
        isSingleLine -> {
            val range = Range(
                Position(0, 0),
                Position(0, line.length),
            )
            TextEdit(range, "")
        }
        isLastLine -> {
            val previousLineLength = context.lines[lineNumber - 1].length
            val range = Range(
                Position(lineNumber - 1, previousLineLength),
                Position(lineNumber, line.length),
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
