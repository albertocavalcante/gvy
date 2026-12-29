// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixContext
import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixHandlerRegistry
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.UnusedImportDetector
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.RuleContext
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.builtin.PrintlnDebugRule
import com.github.albertocavalcante.gvy.gls.providers.semantictokens.JenkinsSemanticTokenProvider
import com.github.albertocavalcante.gvy.gls.providers.semantictokens.SemanticTokensEncoder
import com.github.albertocavalcante.gvy.gls.providers.testing.TestDiscoveryProvider
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class GlsProviderBugFixesTest {

    @Test
    fun `FixHandlerRegistry returns null instead of crashing on multi-line ranges`() {
        val content = "obj.getName(\n)\n"
        val lines = content.lines()
        val multiLineRange = Range(Position(0, 4), Position(1, 1))
        val diag = Diagnostic(multiLineRange, "UnnecessaryGetter", DiagnosticSeverity.Warning, "CodeNarc")
        val ctx = FixContext(diag, content, lines, "file:///Sample.groovy")

        assertNull(FixHandlerRegistry.getHandler("UnnecessaryGetter")?.invoke(ctx))
        assertNull(FixHandlerRegistry.getHandler("UnnecessarySetter")?.invoke(ctx))
        assertNull(FixHandlerRegistry.getHandler("UnnecessaryGString")?.invoke(ctx))
    }

    @Test
    fun `TestDiscoveryProvider parseWorkspaceUri handles spaces in plain paths`() {
        val uri = TestDiscoveryProvider.parseWorkspaceUri("/tmp/my workspace/project")
        assertNotNull(uri)
        assertTrue(uri.toString().contains("my%20workspace"))
    }

    @Test
    fun `UnusedImportDetector recognizes static import aliases, throws clauses, and array component types`() {
        val code = """
            import java.io.IOException
            import java.util.Date
            import static java.lang.Math.PI as MY_PI

            class Sample {
                void run(Date[] dates) throws IOException {
                    def x = MY_PI
                }
            }
        """.trimIndent()
        val parsed = GroovyParserFacade().parse(ParseRequest(URI.create("file:///Sample.groovy"), code))
        val module = checkNotNull(parsed.ast)

        val unused = UnusedImportDetector.detectUnusedImports(module)
        assertTrue(unused.isEmpty(), "Expected all imports to be detected as used, got: ${unused.map { it.text }}")
    }

    @Test
    fun `SemanticTokensEncoder skips overlapping tokens on the same line`() {
        val tokens = listOf(
            JenkinsSemanticTokenProvider.SemanticToken(line = 0, startChar = 4, length = 5, tokenType = 1),
            JenkinsSemanticTokenProvider.SemanticToken(line = 0, startChar = 4, length = 5, tokenType = 2),
            JenkinsSemanticTokenProvider.SemanticToken(line = 0, startChar = 12, length = 3, tokenType = 3),
        )
        val encoded = SemanticTokensEncoder.encode(tokens)
        assertEquals(10, encoded.size, "Overlapping duplicate token must be skipped")
    }

    @Test
    fun `PrintlnDebugRule ignores println inside string literals`(): Unit = runBlocking {
        val rule = PrintlnDebugRule()
        val context = mockk<RuleContext>(relaxed = true) {
            every { isJenkinsFile(any()) } returns false
        }
        val diags = rule.analyze(
            URI.create("file:///Sample.groovy"),
            "def msg = \"println(hello)\"\n",
            context,
        )
        assertTrue(diags.isEmpty(), "String literal containing println( should not trigger warning")
    }
}
