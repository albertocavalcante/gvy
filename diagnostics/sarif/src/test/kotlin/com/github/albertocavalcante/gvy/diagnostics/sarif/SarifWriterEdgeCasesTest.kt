// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.sarif

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SarifWriterEdgeCasesTest {

    @Test
    fun `matches CodeNarc source case-insensitively, preserves numeric codes, and snapshots results`() {
        val writer = SarifWriter()
        val codeNarcDiag = Diagnostic(
            Range(Position(0, 0), Position(0, 1)),
            "msg",
            DiagnosticSeverity.Warning,
            "CodeNarc",
        )
        val numericCodeDiag = Diagnostic(
            Range(Position(1, 0), Position(1, 1)),
            "num",
            DiagnosticSeverity.Error,
            "groovy-compiler",
        ).apply {
            code = Either.forRight(42)
        }

        writer.addDiagnostic("file:///A.groovy", codeNarcDiag)
        val firstSnapshot = writer.build()
        writer.addDiagnostic("file:///A.groovy", numericCodeDiag)
        val secondSnapshot = writer.build()

        assertEquals(1, firstSnapshot.runs.single().results.size, "build() must return an immutable snapshot")
        assertEquals("CodeNarcRule", firstSnapshot.runs.single().results.single().ruleId)
        assertEquals(2, secondSnapshot.runs.single().results.size)
        assertEquals("42", secondSnapshot.runs.single().results[1].ruleId)
    }
}
