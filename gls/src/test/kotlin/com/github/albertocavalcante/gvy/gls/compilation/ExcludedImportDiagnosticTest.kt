// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ExcludedSource
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExcludedImportDiagnosticTest {
    @TempDir
    lateinit var root: Path

    private fun diagnostics(
        declaration: String,
        expectedExclusion: Boolean = true,
        exclusions: (List<ExcludedSource>) -> List<ExcludedSource> = { it },
    ): List<Diagnostic> {
        val file = Files.writeString(root.resolve("Other Name.groovy"), declaration)
        val text = "import lib.Helper\nnew Helper()\n"
        val request = ParseRequest(
            uri = root.resolve("Use.groovy").toUri(),
            content = text,
            workspaceSources = listOf(file),
            compilePhase = ParseOutcome().requestedPhase,
        )
        val parsed = GroovyParserFacade().parse(request)
        try {
            assertEquals(expectedExclusion, parsed.outcome.excludedSources.isNotEmpty())
            val outcome = parsed.outcome.copy(excludedSources = exclusions(parsed.outcome.excludedSources))
            return CompilationResultMapper().map(parsed.copy(outcome = outcome), text).diagnostics
        } finally {
            parsed.compilationUnit.classLoader.close()
        }
    }

    @Test
    fun `missing dependency points to the excluded declaration and clears after repair`() {
        val problems = diagnostics("package lib\n\nclass Helper extends MissingBase {}\n")
        val problem = problems.first { it.message.trim() == "unable to resolve class lib.Helper" }
        assertEquals(DiagnosticSeverity.Error, problem.severity)
        assertEquals(0, problem.range.start.line)
        val related = assertNotNull(problem.relatedInformation).single()
        assertEquals(root.resolve("Other Name.groovy").toUri().toString(), related.location.uri)
        assertEquals(2, related.location.range.start.line)
        assertTrue(related.message.contains("MissingBase"))
        assertTrue(diagnostics("package lib\nclass Helper {}\n", expectedExclusion = false).isEmpty())
    }

    @Test
    fun `ambiguous evidence keeps the original error without a link`() {
        val declaration = "package lib\nclass Helper extends MissingBase {}\n"
        val duplicate = diagnostics(declaration) { it + it }
        val unrelated = diagnostics(declaration) { sources ->
            sources.map { it.copy(reason = "unexpected token") }
        }
        val multiple = diagnostics(declaration + "class Second {}\n")
        for (problems in listOf(duplicate, unrelated, multiple)) {
            assertTrue(problems.any { it.message.contains("lib.Helper") })
            assertTrue(problems.all { it.relatedInformation.isNullOrEmpty() })
        }
    }

    @Test
    fun `another package with the same simple name is never blamed`() {
        val problems = diagnostics("package other\nclass Helper extends MissingBase {}\n")
        assertTrue(problems.any { it.message.contains("lib.Helper") })
        assertTrue(problems.all { it.relatedInformation.isNullOrEmpty() })
    }
}
