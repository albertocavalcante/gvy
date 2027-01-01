// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContentGenerator
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverProvider
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallMetadataResolver
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderProfile
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class InjectedHoverIntegrationTest {

    @TempDir
    lateinit var tempDir: Path

    private fun createHoverSetup(): Triple<GroovyCompilationService, DocumentProvider, HoverProvider> {
        val documents = DocumentProvider()
        val compilation = GroovyCompilationService(documentProvider = documents)
        val semantics = GroovySemantics(compilation.classpathService.getTypeLookup())
        val resolver = MethodCallMetadataResolver(compilation.classpathService, compilation.gdkProvider, semantics)
        val generator = HoverContentGenerator(semantics, resolver)
        val provider = HoverProvider(compilation, documents, generator)
        return Triple(compilation, documents, provider)
    }

    @Test
    fun `injected regex hover renders cleanly across STANDARD_MARKDOWN, VSCODE_RICH, and PLAIN_TEXT profiles`(): Unit =
        runTest {
            val (compilation, documents, provider) = createHoverSetup()
            val code = """def p = ~/(?i)(?<id>\d+)/"""
            val uri = URI.create("file:///regex-profiles.groovy")
            documents.put(uri, code)
            compilation.compile(uri, code)
            val pos = Position(0, code.indexOf("id"))

            val standard = assertNotNull(
                provider.provideHover(uri.toString(), pos, HoverRenderProfile.STANDARD_MARKDOWN),
            )
            assertEquals(MarkupKind.MARKDOWN, standard.contents.right.kind)
            assertContains(standard.contents.right.value, "```regex")
            assertContains(standard.contents.right.value, "**Status:**")
            assertContains(standard.contents.right.value, "case-insensitive")
            assertFalse(standard.contents.right.value.contains("<span"))

            val rich = assertNotNull(provider.provideHover(uri.toString(), pos, HoverRenderProfile.VSCODE_RICH))
            assertEquals(MarkupKind.MARKDOWN, rich.contents.right.kind)
            assertContains(rich.contents.right.value, "<span")
            assertContains(rich.contents.right.value, "regex")
            assertContains(rich.contents.right.value, "case-insensitive")

            val plain = assertNotNull(provider.provideHover(uri.toString(), pos, HoverRenderProfile.PLAIN_TEXT))
            assertEquals(MarkupKind.PLAINTEXT, plain.contents.right.kind)
            assertContains(plain.contents.right.value, "Status: Valid regex")
            assertContains(plain.contents.right.value, "Flags: case-insensitive")
            assertFalse(plain.contents.right.value.contains("```"))
            assertFalse(plain.contents.right.value.contains("<span"))
        }

    @Test
    fun `injected Jenkins cron hover works end-to-end on Jenkinsfile across all render profiles`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            pipeline {
                triggers {
                    cron('H 4 * * 1-5')
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///Jenkinsfile")
        documents.put(uri, code)
        compilation.compile(uri, code)
        val pos = Position(2, code.lines()[2].indexOf("H 4") + 1)

        val standard = assertNotNull(provider.provideHover(uri.toString(), pos, HoverRenderProfile.STANDARD_MARKDOWN))
        assertEquals(MarkupKind.MARKDOWN, standard.contents.right.kind)
        assertContains(standard.contents.right.value, "Jenkins trigger · cron")
        assertContains(standard.contents.right.value, "04:00")

        val rich = assertNotNull(provider.provideHover(uri.toString(), pos, HoverRenderProfile.VSCODE_RICH))
        assertContains(rich.contents.right.value, "<span")
        assertContains(rich.contents.right.value, "04:00")

        val plain = assertNotNull(provider.provideHover(uri.toString(), pos, HoverRenderProfile.PLAIN_TEXT))
        assertEquals(MarkupKind.PLAINTEXT, plain.contents.right.kind)
        assertContains(plain.contents.right.value, "Schedule:")
        assertFalse(plain.contents.right.value.contains("```"))
    }

    @Test
    fun `injected doc-link hover works end-to-end across all render profiles`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            /** Greets a user. */
            class Greeter {}

            /** See {@link Greeter}. */
            class App {}
        """.trimIndent()
        val uri = URI.create("file:///doclink-profiles.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)
        val pos = Position(3, code.lines()[3].indexOf("Greeter") + 2)

        val standard = assertNotNull(provider.provideHover(uri.toString(), pos, HoverRenderProfile.STANDARD_MARKDOWN))
        assertContains(standard.contents.right.value, "class Greeter")
        assertContains(standard.contents.right.value, "Greets a user.")

        val rich = assertNotNull(provider.provideHover(uri.toString(), pos, HoverRenderProfile.VSCODE_RICH))
        assertContains(rich.contents.right.value, "class Greeter")
        assertContains(rich.contents.right.value, "Greets a user.")

        val plain = assertNotNull(provider.provideHover(uri.toString(), pos, HoverRenderProfile.PLAIN_TEXT))
        assertEquals(MarkupKind.PLAINTEXT, plain.contents.right.kind)
        assertContains(plain.contents.right.value, "class Greeter")
        assertContains(plain.contents.right.value, "Greets a user.")
    }

    @Test
    fun `HoverProvider handles tilde, dollar-slashy escapes, regex ops, invalid regex, and GStrings`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            def a = ~/[unclosed/
            def b = $/price: $$\d+$/end/$
            def c = "abc" =~ '\\d+'
        """.trimIndent()
        val uri = URI.create("file:///regex-e2e.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)

        // Hover directly on `~` of `~/[unclosed/`
        val tildePos = Position(0, code.lines()[0].indexOf('~'))
        val tildeHover = assertNotNull(provider.provideHover(uri.toString(), tildePos))
        assertContains(tildeHover.contents.right.value, "invalid regex")
        assertContains(tildeHover.contents.right.value, "Unclosed character class")

        // Escaped dollar-slashy via real Groovy lexer
        val dsPos = Position(1, code.lines()[1].indexOf("price"))
        val dsHover = assertNotNull(provider.provideHover(uri.toString(), dsPos))
        assertContains(dsHover.contents.right.value, "Valid regex")

        // RHS of `=~` via real Groovy lexer
        val findPos = Position(2, code.lines()[2].indexOf("\\\\d"))
        val findHover = assertNotNull(provider.provideHover(uri.toString(), findPos))
        assertContains(findHover.contents.right.value, "Valid regex")

        // Interpolated GString inside cron(...) on Jenkinsfile must NOT report false syntax error
        val jenkinsCode = "def h = '4'\npipeline { triggers { cron(\"H \$h * * *\") } }"
        val jenkinsUri = URI.create("file:///Jenkinsfile")
        documents.put(jenkinsUri, jenkinsCode)
        compilation.compile(jenkinsUri, jenkinsCode)
        assertNull(provider.provideHover(jenkinsUri.toString(), Position(1, jenkinsCode.lines()[1].indexOf("H "))))
    }

    @Test
    fun `HoverProvider rejects division and GString tilde false positives and preserves emoji UTF-16 ranges`(): Unit =
        runTest {
            val (compilation, documents, provider) = createHoverSetup()
            val code = """
                def x = 10 / 2 / 5
                def foo = 'bar'
                def r1 = ~/${'$'}foo/
                def r2 = ~"${'$'}{foo}"
                def r3 = ~$/${'$'}foo/$
                def r4 = ~"${'$'}{foo('bar')}"
                def g1 = "path ${'$'}foo ~/abc/"
                def g2 = "approx ~'5s' for ${'$'}foo"
                def emoji = "🚀"; def p = ~/\d+/
            """.trimIndent()
            val uri = URI.create("file:///gstring-false-positives.groovy")
            documents.put(uri, code)
            compilation.compile(uri, code)

            // Division operators must never trigger regex hover
            assertNull(provider.provideHover(uri.toString(), Position(0, code.lines()[0].indexOf('2'))))

            // Interpolated GString after `~` (hovering both on `~` and inside) must never produce a regex card
            for (line in 2..5) {
                val tildeCol = code.lines()[line].indexOf('~')
                for (col in listOf(tildeCol, tildeCol + 2)) {
                    val value = provider.provideHover(uri.toString(), Position(line, col))?.contents?.right?.value
                    assertFalse(
                        value?.contains("regex", ignoreCase = true) == true,
                        "Interpolated GString on line $line col $col must not trigger regex hover: $value",
                    )
                }
            }

            // `~` inside a GString must never trigger regex hover
            assertNull(provider.provideHover(uri.toString(), Position(6, code.lines()[6].indexOf('~'))))
            assertNull(provider.provideHover(uri.toString(), Position(6, code.lines()[6].indexOf("abc"))))
            assertNull(provider.provideHover(uri.toString(), Position(7, code.lines()[7].indexOf('~'))))
            assertNull(provider.provideHover(uri.toString(), Position(7, code.lines()[7].indexOf("5s"))))

            // Emoji before regex on the same line preserves exact UTF-16 Range
            val emojiLine = code.lines()[8]
            val regexStart = emojiLine.indexOf('~')
            val emojiRegex = assertNotNull(provider.provideHover(uri.toString(), Position(8, regexStart + 2)))
            assertContains(emojiRegex.contents.right.value, "Valid regex")
            assertEquals(Range(Position(8, regexStart), Position(8, emojiLine.length)), emojiRegex.range)

            // Emoji + CRLF on Jenkinsfile cron preserves exact UTF-16 Range
            val cronCode = "pipeline {\r\n    triggers { /* 🚀 */ cron('H 4 * * 1-5') }\r\n}\r\n"
            val cronUri = URI.create("file:///Jenkinsfile")
            documents.put(cronUri, cronCode)
            compilation.compile(cronUri, cronCode)
            val cronLine = cronCode.split("\r\n")[1]
            val litStart = cronLine.indexOf("'H")
            val litEnd = cronLine.indexOf("1-5'") + "1-5'".length
            val cronHover = assertNotNull(provider.provideHover(cronUri.toString(), Position(1, litStart + 2)))
            assertContains(cronHover.contents.right.value, "04:00")
            assertEquals(Range(Position(1, litStart), Position(1, litEnd)), cronHover.range)
        }

    @Test
    fun `Jenkins cron hover honors configured JenkinsFileDetector patterns and empty pattern opt-out`(): Unit =
        runTest {
            val (compilation, documents, provider) = createHoverSetup()
            compilation.workspaceManager.initializeWorkspace(tempDir)
            val varsDir = tempDir.resolve("vars")
            Files.createDirectories(varsDir)

            val pipelineCode = "pipeline {\n    triggers { cron('H 4 * * 1-5') }\n}\n"
            val cronCol = pipelineCode.lines()[1].indexOf("H 4") + 1

            val matchingUris = listOf(
                tempDir.resolve("Jenkinsfile-prod").toUri(),
                tempDir.resolve("deploy.Jenkinsfile").toUri(),
                varsDir.resolve("build.groovy").toUri(),
            )
            for (uri in matchingUris) {
                documents.put(uri, pipelineCode)
                compilation.compile(uri, pipelineCode)
                val hover = assertNotNull(
                    provider.provideHover(uri.toString(), Position(1, cronCol)),
                    "Expected cron hover for default Jenkins pattern match: $uri",
                )
                assertContains(hover.contents.right.value, "04:00")
            }

            // Disabling filePatterns in AUTO mode disables Jenkins cron hover on Jenkinsfile.
            compilation.updateServerConfiguration(
                ServerConfiguration(jenkinsConfig = JenkinsConfiguration(filePatterns = emptyList())),
            )
            val disabledUri = tempDir.resolve("Jenkinsfile").toUri()
            documents.put(disabledUri, pipelineCode)
            compilation.compile(disabledUri, pipelineCode)
            assertNull(provider.provideHover(disabledUri.toString(), Position(1, cronCol)))
        }
}
