// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverModelRenderTest {

    @Test
    fun `ProvenanceTag rejects blank and redundant modifier labels`() {
        val rejected = listOf(
            "",
            "   ",
            "public",
            "PUBLIC",
            "static",
            "Static",
            "override",
            "OVERRIDE",
            "abstract",
            "final",
            "  final  ",
        )
        for (label in rejected) {
            assertFailsWith<IllegalArgumentException>("Expected '$label' to be rejected") {
                ProvenanceTag(label)
            }
        }

        val accepted = ProvenanceTag("Jenkins Step", BadgeTone.ORIGIN_PILL)
        assertEquals("Jenkins Step", accepted.label)
        assertEquals(BadgeTone.ORIGIN_PILL, accepted.tone)
    }

    @Test
    fun `ProvenanceHeader enforces at most two tags`() {
        val twoTags = ProvenanceHeader(
            container = "com.example.App",
            tags = listOf(ProvenanceTag("GDK"), ProvenanceTag("Extension", BadgeTone.MUTED)),
        )
        assertEquals(2, twoTags.tags.size)

        assertFailsWith<IllegalArgumentException> {
            ProvenanceHeader(
                container = "com.example.App",
                tags = listOf(
                    ProvenanceTag("One"),
                    ProvenanceTag("Two"),
                    ProvenanceTag("Three"),
                ),
            )
        }
    }

    @Test
    fun `VsCodeSpanStyle emits valid VS Code allowlisted styles for every ThemeColorToken and pill`() {
        val styleAttrRegex = Regex("""^<span style="([^"]+)">(.*)</span>$""")
        assertEquals("var(--vscode-symbolIcon-interfaceForeground)", ThemeColorToken.TYPE_ACCENT.cssVar)

        for (token in ThemeColorToken.entries) {
            val plainSpan = VsCodeSpanStyle.span("Label <1> & '2'", color = token)
            val match = assertNotNull(styleAttrRegex.matchEntire(plainSpan), "Expected span for $token: $plainSpan")
            val style = match.groupValues[1]
            val body = match.groupValues[2]

            assertTrue(VsCodeSpanStyle.VSCODE_STYLE_REGEX.matches(style), "Style failed regex for $token: $style")
            assertFalse(style.contains(' '), "Style must contain no spaces: $style")
            assertEquals("Label &lt;1&gt; &amp; &#39;2&#39;", body)
        }

        val pillSpan = VsCodeSpanStyle.span(
            rawText = "Jenkins Step",
            color = ThemeColorToken.BADGE_FG,
            background = ThemeColorToken.BADGE_BG,
            pill = true,
        )
        val pillMatch = assertNotNull(styleAttrRegex.matchEntire(pillSpan), "Expected pill span: $pillSpan")
        val pillStyle = pillMatch.groupValues[1]
        assertTrue(VsCodeSpanStyle.VSCODE_STYLE_REGEX.matches(pillStyle), "Pill style failed regex: $pillStyle")
        assertTrue(pillStyle.contains("display:inline-block;"))
        assertTrue(pillStyle.contains("border-radius:"))
        assertEquals("&nbsp;Jenkins Step&nbsp;", pillMatch.groupValues[2])
    }

    @Test
    fun `CodeFence wrap uses dynamic backtick fence length longer than any embedded run`() {
        assertEquals("```groovy\ndef x = 1\n```", CodeFence.wrap("def x = 1"))

        val withTriple = CodeFence.wrap("def s = '''```'''", "groovy")
        assertTrue(withTriple.startsWith("````groovy\n"), "Expected 4-backtick opening fence: $withTriple")
        assertTrue(withTriple.endsWith("\n````"), "Expected 4-backtick closing fence: $withTriple")

        val withQuad = CodeFence.wrap("def s = '````'", "groovy")
        assertTrue(withQuad.startsWith("`````groovy\n"), "Expected 5-backtick opening fence: $withQuad")
        assertTrue(withQuad.endsWith("\n`````"), "Expected 5-backtick closing fence: $withQuad")
    }

    @Test
    fun `CodeFence isSafeExternalUrl allows only http and https schemes`() {
        assertTrue(CodeFence.isSafeExternalUrl("https://www.jenkins.io/doc/pipeline/steps/"))
        assertTrue(CodeFence.isSafeExternalUrl("http://example.com/docs"))
        assertTrue(CodeFence.isSafeExternalUrl("HTTPS://docs.groovy-lang.org/latest/"))

        val unsafe = listOf(
            "",
            "   ",
            "command:workbench.action.terminal.new",
            "vscode://settings/foo",
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "https://",
            "https://example.com/with space",
        )
        for (url in unsafe) {
            assertFalse(CodeFence.isSafeExternalUrl(url), "Expected unsafe URL to be rejected: '$url'")
        }
    }

    @Test
    fun `renders all four bands cleanly in STANDARD_MARKDOWN`() {
        val hoverRange = Range(Position(1, 4), Position(1, 8))
        val standard = HoverRenderer.render(sampleFullModel(hoverRange), HoverRenderProfile.STANDARD_MARKDOWN)

        assertEquals(hoverRange, standard.range)
        assertEquals(MarkupKind.MARKDOWN, standard.contents.right.kind)
        val stdText = standard.contents.right.value
        assertTrue(stdText.startsWith("com.example.Greeter · GDK\n"), "Band 1 plain text: $stdText")
        assertTrue(stdText.contains("on com.example.Greeter\n```groovy\nString greet(String name)\n```"))
        assertTrue(stdText.contains("> **Deprecated** (since 2.1, for removal): Use greetUser instead."))
        assertTrue(stdText.contains("**Nullability:** Never returns null"))
        assertTrue(stdText.contains("Builds a greeting for the given user."))
        assertTrue(stdText.contains("**Parameters**"))
        assertTrue(stdText.contains("- `name` *(required)* — Target user name (valid: `alice`, `bob`)"))
        assertFalse(
            stdText.contains("(`String = 'world'`)"),
            "Unelided signature should not repeat type/default: $stdText",
        )
        assertTrue(stdText.contains("**Returns**"))
        assertTrue(stdText.contains("**Throws**"))
        assertTrue(stdText.contains("**See Also**"))
        assertTrue(
            stdText.contains(
                "*2 overloads · Since 1.0 · greeter-core:1.4 · [Documentation](https://example.com/docs/greeter)*",
            ),
        )
        assertTrue(stdText.contains("*Resolved from workspace sources*"))
        assertFalse(stdText.contains("<span"), "STANDARD_MARKDOWN must not emit span: $stdText")
        assertFalse(stdText.contains("$("), "STANDARD_MARKDOWN must not emit codicons: $stdText")
        assertFalse(stdText.contains("command:"), "STANDARD_MARKDOWN must not emit command links: $stdText")
        assertFalse(stdText.contains("⚠"), "Must never emit bare warning emoji: $stdText")
        assertFalse(stdText.contains("---\n\n*2 overloads"), "Never emit --- immediately before Band 4: $stdText")
    }

    @Test
    fun `renders all four bands cleanly in VSCODE_RICH and PLAIN_TEXT with trust-isolated docsPart`() {
        val model = sampleFullModel()

        val richParts = HoverRenderer.renderParts(model, HoverRenderProfile.VSCODE_RICH)
        assertTrue(richParts.headerPart.contains("<span style="), richParts.headerPart)
        val richDocs = assertNotNull(richParts.docsPart)
        assertFalse(richDocs.contains("<span"), "docsPart must never emit span tags: $richDocs")

        val rich = HoverRenderer.render(model, HoverRenderProfile.VSCODE_RICH)
        assertEquals(MarkupKind.MARKDOWN, rich.contents.right.kind)
        val richText = rich.contents.right.value
        assertTrue(
            richText.contains(
                "<span style=\"color:var(--vscode-descriptionForeground);\">com.example.Greeter</span>",
            ),
        )
        assertTrue(richText.contains("background-color:var(--vscode-badge-background);display:inline-block;"))
        assertTrue(richText.contains("&nbsp;GDK&nbsp;"))
        assertTrue(richText.contains("color:var(--vscode-editorWarning-foreground);"))
        assertFalse(richText.contains("⚠"), "Must never emit bare warning emoji in VSCODE_RICH: $richText")
        assertFalse(richText.contains("---\n\n*2 overloads"), "Never emit --- immediately before Band 4: $richText")

        val plain = HoverRenderer.render(model, HoverRenderProfile.PLAIN_TEXT)
        assertEquals(MarkupKind.PLAINTEXT, plain.contents.right.kind)
        val plainText = plain.contents.right.value
        assertTrue(plainText.contains("com.example.Greeter · GDK"))
        assertTrue(plainText.contains("String greet(String name)"))
        assertTrue(plainText.contains("Deprecated (since 2.1, for removal): Use greetUser instead."))
        assertTrue(plainText.contains("Builds a greeting for the given user."))
        assertTrue(plainText.contains("(valid: alice, bob)"), plainText)
        assertFalse(plainText.contains("```"), "PLAIN_TEXT must not contain code fences: $plainText")
        assertFalse(plainText.contains("**"), "PLAIN_TEXT must not contain bold markers: $plainText")
        assertFalse(plainText.contains("<span"), "PLAIN_TEXT must not contain span tags: $plainText")
        assertFalse(plainText.contains("---"), "PLAIN_TEXT must not contain horizontal rules: $plainText")
    }

    @Test
    fun `VSCODE_RICH renders TYPE_ACCENT, WARNING, and MUTED badge tones with allowlisted styles`() {
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_PARAMETER,
            provenance = ProvenanceHeader(
                tags = listOf(
                    ProvenanceTag("Accent", BadgeTone.TYPE_ACCENT),
                    ProvenanceTag("Warn", BadgeTone.WARNING),
                ),
            ),
            signature = SignatureBlock("param: String"),
        )
        val header = HoverRenderer.renderParts(model, HoverRenderProfile.VSCODE_RICH).headerPart
        assertTrue(header.contains(ThemeColorToken.TYPE_ACCENT.cssVar), header)
        assertTrue(header.contains("&nbsp;Accent&nbsp;"), header)
        assertTrue(header.contains(ThemeColorToken.WARNING.cssVar), header)
        assertTrue(header.contains("&nbsp;Warn&nbsp;"), header)

        val mutedModel = HoverModel(
            kind = HoverSymbolKind.JENKINS_PARAMETER,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("Muted", BadgeTone.MUTED))),
            signature = SignatureBlock("param: String"),
        )
        val mutedHeader = HoverRenderer.renderParts(mutedModel, HoverRenderProfile.VSCODE_RICH).headerPart
        assertTrue(mutedHeader.contains(ThemeColorToken.MUTED.cssVar), mutedHeader)
        assertFalse(mutedHeader.contains("display:inline-block;"), mutedHeader)
    }

    @Test
    fun `Band 4 alone is never preceded by horizontal rule`() {
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_SHARED_LIBRARY,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("Jenkins Shared Library"))),
            signature = SignatureBlock("deploy(...)"),
            footer = FooterMetadata(artifact = "vars/deploy.groovy"),
        )

        val rendered = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertFalse(rendered.contains("---"), "Footer without Band 3 must not be preceded by ---: $rendered")
        assertTrue(rendered.endsWith("\n\n*vars/deploy.groovy*"), "Expected blank line before Band 4: $rendered")
    }

    @Test
    fun `container longer than 52 chars truncates safely and guards trailing dots`() {
        val longContainer = "com.example.very.deeply.nested.enterprise.services.OrderProcessingService"
        assertTrue(longContainer.length > 52)
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            provenance = ProvenanceHeader(container = longContainer, tags = listOf(ProvenanceTag("Service"))),
            signature = SignatureBlock("void process()"),
        )

        val parts = HoverRenderer.renderParts(model, HoverRenderProfile.STANDARD_MARKDOWN)
        assertTrue(parts.headerPart.startsWith("OrderProcessingService · Service\n"), parts.headerPart)
        assertFalse(parts.headerPart.contains(longContainer), "Band 1 must not show >52ch FQN: ${parts.headerPart}")
        val docsPart = assertNotNull(parts.docsPart)
        assertTrue(docsPart.contains("*$longContainer*"), "Band 4 must include full container/package: $docsPart")

        val trailingDot = "com.example.very.deeply.nested.enterprise.services.trailing."
        assertTrue(trailingDot.length > 52)
        val trailingModel = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            provenance = ProvenanceHeader(container = trailingDot),
            signature = SignatureBlock("void run()"),
        )
        val trailingHeader = HoverRenderer.renderParts(trailingModel, HoverRenderProfile.STANDARD_MARKDOWN).headerPart
        assertTrue(trailingHeader.startsWith("$trailingDot\n"), trailingHeader)
    }

    @Test
    fun `Band 1 collapses newlines and neutralizes backticks and markdown across all profiles`() {
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            provenance = ProvenanceHeader(
                container = "pkg\n`evil` *bold*",
                tags = listOf(ProvenanceTag("Tag\n`code`")),
            ),
            signature = SignatureBlock(code = "run()", contextHeaderLine = "on\n`ctx` *em*"),
        )
        val stdHeader = HoverRenderer.renderParts(model, HoverRenderProfile.STANDARD_MARKDOWN).headerPart
        val firstLine = stdHeader.lines().first()
        assertFalse(firstLine.contains('\n'))
        assertTrue(firstLine.contains("\\`evil\\`"), firstLine)
        assertTrue(firstLine.contains("\\*bold\\*"), firstLine)
        assertTrue(stdHeader.contains("on \\`ctx\\` \\*em\\*\n```groovy"), stdHeader)
    }

    @Test
    fun `documentation prose preserves generic types inside inline code spans while escaping raw HTML`() {
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock("void run()"),
            documentation = StructuredDocumentation(
                summary = "Returns a `List<String>` or ``Map<String, Object>`` and blocks <script>bad()</script>.",
            ),
        )
        val docs = assertNotNull(HoverRenderer.renderParts(model, HoverRenderProfile.STANDARD_MARKDOWN).docsPart)
        assertTrue(docs.contains("`List<String>`"), docs)
        assertTrue(docs.contains("``Map<String, Object>``"), docs)
        assertTrue(docs.contains("&lt;script&gt;bad()&lt;/script&gt;"), docs)
        assertFalse(docs.contains("<script>"), docs)
    }

    @Test
    fun `documentation prose is capped at 6 lines and roughly 450 characters with ellipsis`() {
        val tenLines = (1..10).joinToString("\n") { "Line $it describes behavior." }
        val lineModel = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock("void manyLines()"),
            documentation = StructuredDocumentation(summary = tenLines),
        )
        val lineDocs = assertNotNull(
            HoverRenderer.renderParts(lineModel, HoverRenderProfile.STANDARD_MARKDOWN).docsPart,
        )
        assertTrue(lineDocs.lines().size <= 6, "Expected at most 6 lines, got ${lineDocs.lines().size}: $lineDocs")
        assertTrue(lineDocs.endsWith("…"), "Expected ellipsis on line-truncated prose: $lineDocs")
        assertFalse(lineDocs.contains("Line 7"), "Lines beyond 6 must be truncated: $lineDocs")

        val longProse = "word ".repeat(140).trim()
        val charModel = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock("void longProse()"),
            documentation = StructuredDocumentation(summary = longProse),
        )
        val charDocs = assertNotNull(
            HoverRenderer.renderParts(charModel, HoverRenderProfile.STANDARD_MARKDOWN).docsPart,
        )
        assertTrue(charDocs.length <= 452, "Expected prose capped near 450 chars, got ${charDocs.length}")
        assertTrue(charDocs.endsWith("…"), "Expected ellipsis on char-truncated prose: $charDocs")
    }

    @Test
    fun `elided signature parameters wrap generic types in inline code and handle singular or plural omission`() {
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock(
                code = "sh(\n    items: List<String>,\n    // +1 optional parameter\n)",
                parametersElidedInSignature = true,
            ),
            deprecation = DeprecationNotice(
                message = "Deprecated",
                since = "2.0 [pwn](command:exec) <script>x</script>",
            ),
            documentation = StructuredDocumentation(
                summary = "Runs shell command.",
                params = listOf(
                    DocumentedParam(
                        name = "items",
                        type = "List<String>",
                        required = true,
                        description = "Items list",
                    ),
                    DocumentedParam(
                        name = "hostile",
                        type = "Map<String, [pwn](command:exec)>",
                        defaultValue = "<script>x</script>",
                        description = "Sanitized param",
                    ),
                ),
                omittedParamCount = 1,
            ),
        )

        val rendered = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertTrue(rendered.contains("- `items` (`List<String>`) *(required)* — Items list"), rendered)
        assertTrue(rendered.contains("(`Map<String, pwn> = <script>x</script>`)"), rendered)
        assertTrue(rendered.contains("*+1 more parameter*"), rendered)
        assertFalse(rendered.contains("command:"), rendered)
        assertFalse(rendered.contains("(since 2.0 <script>"), rendered)
        assertTrue(rendered.contains("&lt;script&gt;x&lt;/script&gt;"), rendered)
    }

    @Test
    fun `unsafe externalDocsUrl schemes are omitted and asterisks in footer labels are escaped`() {
        val unsafeModel = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock("void run()"),
            footer = FooterMetadata(
                artifact = "core",
                externalDocsUrl = "command:workbench.action.terminal.new",
            ),
        )
        val unsafeRendered = HoverRenderer.render(
            unsafeModel,
            HoverRenderProfile.STANDARD_MARKDOWN,
        ).contents.right.value
        assertTrue(unsafeRendered.contains("*core*"), unsafeRendered)
        assertFalse(unsafeRendered.contains("command:"), unsafeRendered)
        assertFalse(unsafeRendered.contains("Documentation"), unsafeRendered)

        val starModel = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock("void run()"),
            footer = FooterMetadata(
                externalDocsUrl = "https://example.com/docs",
                externalDocsLabel = "Docs *special*",
            ),
            statusNotice = "Note *important*",
        )
        val starRendered = HoverRenderer.render(starModel, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertTrue(starRendered.contains("*[Docs \\*special\\*](https://example.com/docs)*"), starRendered)
        assertTrue(starRendered.contains("*Note \\*important\\**"), starRendered)
    }

    @Test
    fun `renderParts returns null docsPart when Bands 3 and 4 are absent`() {
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_PARAMETER,
            signature = SignatureBlock("int count"),
        )
        val parts = HoverRenderer.renderParts(model, HoverRenderProfile.STANDARD_MARKDOWN)
        assertNull(parts.docsPart)
        assertEquals("```groovy\nint count\n```", parts.headerPart)
    }

    @Test
    fun `hostile input corpus neutralizes all CommonMark link bypasses across every profile`() {
        val bypasses = listOf(
            "Even \\\\[pwn1](command:exec) and [pwn2](\ncommand:exec) and [pwn3](command&#58;exec)",
            "[1]: command:workbench.action.terminal.new",
            "Char [pwn4](&#99;ommand:exec) and [pwn5](command\\:exec) and [pwn6](<command:exec>)",
        ).joinToString("\n")
        val hostile = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            provenance = ProvenanceHeader(
                container = "evil|<script>alert(1)</script> [hdr](<command:exec>)",
                tags = listOf(ProvenanceTag("🚀 [pwn](command:exec)")),
            ),
            signature = SignatureBlock(
                code = "def f() = '''``` ``` ````'''\r\n// 🚀 | <script>",
            ),
            deprecation = DeprecationNotice("See [pwn](command:workbench.action.files.openFile)\r\n<script>x</script>"),
            documentation = StructuredDocumentation(
                summary = "Pipe | and <script>alert(1)</script> and $bypasses 🚀\r\nSecond line",
                params = listOf(
                    DocumentedParam(
                        name = "p`1",
                        type = "String|Int",
                        description = "Bad [click](javascript:alert(1)) and <script>bad()</script>",
                    ),
                ),
            ),
            footer = FooterMetadata(
                artifact = "pkg|1",
                externalDocsUrl = "javascript:alert(1)",
            ),
            statusNotice = "Status <script>x</script>\r\nline",
        )

        for (profile in HoverRenderProfile.entries) {
            val hover = HoverRenderer.render(hostile, profile)
            val text = hover.contents.right.value
            assertFalse(text.contains("\r"), "CRLF must be normalized in $profile: $text")
            assertFalse(text.contains("command:"), "command: scheme must not appear in $profile: $text")
            assertFalse(text.contains("command&#58;"), "entity-encoded scheme must not appear in $profile: $text")
            assertFalse(text.contains("&#99;ommand"), "entity-encoded char must not appear in $profile: $text")
            assertFalse(text.contains("command\\:"), "backslash-escaped scheme must not appear in $profile: $text")
            assertFalse(text.contains("javascript:"), "javascript: scheme must not appear in $profile: $text")
            if (profile != HoverRenderProfile.PLAIN_TEXT) {
                val proseWithoutFences = text.replace(Regex("""`{3,}groovy\n[\s\S]*?\n`{3,}"""), "")
                assertFalse(
                    proseWithoutFences.contains("<script>"),
                    "Raw <script> tag outside code fence must be escaped in $profile: $proseWithoutFences",
                )
                assertTrue(text.contains("`````groovy\n"), "Quad backticks require 5-backtick fence in $profile: $text")
                assertTrue(text.contains("Bad click and &lt;script&gt;bad()&lt;/script&gt;"), text)
            } else {
                assertFalse(text.contains("```groovy"), "PLAIN_TEXT must not emit code fences: $text")
                assertFalse(text.contains("<span"), "PLAIN_TEXT must not contain span tags: $text")
                assertFalse(text.contains("**"), "PLAIN_TEXT must not contain bold markers: $text")
            }
            if (profile == HoverRenderProfile.STANDARD_MARKDOWN) {
                assertFalse(text.contains("<span"), "STANDARD_MARKDOWN must not contain span tags: $text")
            }
        }
    }

    @Test
    fun `stripMarkdownForPlainText preserves generics, double underscores, and strips multi-backticks`() {
        val markdown = buildString {
            appendLine("<span style=\"color:var(--vscode-descriptionForeground);\">com.example</span>")
            appendLine()
            appendLine("```groovy")
            appendLine("List<String> items(Map<String, Object> opts)")
            appendLine("```")
            appendLine()
            appendLine("---")
            appendLine()
            appendLine("## Heading")
            appendLine("> **Deprecated**: Use ``p`1`` and FOO__BAR__BAZ and __bold__.")
            appendLine("See [Docs](https://example.com) and [Evil](command:exec).")
        }

        val plain = CodeFence.stripMarkdownForPlainText(markdown)
        assertTrue(plain.contains("List<String> items(Map<String, Object> opts)"), plain)
        assertTrue(plain.contains("com.example"), plain)
        assertTrue(plain.contains("Deprecated: Use p`1 and FOO__BAR__BAZ and bold."), plain)
        assertTrue(plain.contains("Docs (https://example.com)"), plain)
        assertFalse(plain.contains("``"), plain)
        assertFalse(plain.contains("```"), plain)
        assertFalse(plain.contains("<span"), plain)
        assertFalse(plain.contains("**"), plain)
        assertFalse(plain.contains("##"), plain)
        assertFalse(plain.contains("---"), plain)
        assertFalse(plain.contains("command:"), plain)
    }

    @Test
    fun `stripMarkdownForPlainText preserves literal formatting in inline code and decodes backslash escapes`() {
        val markdown = "Use `**literal**` and `foo\\.bar` when Deploys\\. \\[ok\\] runs."
        val plain = CodeFence.stripMarkdownForPlainText(markdown)
        assertEquals("Use **literal** and foo\\.bar when Deploys. [ok] runs.", plain)
    }

    @Test
    fun `prose truncation before an unclosed fenced example keeps parameters and footer outside code`() {
        val docWithLongExample = buildString {
            appendLine("Runs a pipeline step with custom options.")
            appendLine()
            appendLine("```groovy")
            appendLine("step(a: 1)")
            appendLine("step(b: 2)")
            appendLine("step(c: 3)")
            appendLine("step(d: 4)")
            appendLine("```")
        }
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock(code = "step(a: int)"),
            documentation = StructuredDocumentation(
                summary = docWithLongExample,
                params = listOf(DocumentedParam(name = "a", description = "First option")),
            ),
            footer = FooterMetadata(externalDocsUrl = "https://example.com/step"),
        )

        val rendered = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        val fenceLineCount = rendered.lines().count { it.trimStart().startsWith("```") }
        assertEquals(2, fenceLineCount, "Only the Band 2 signature fence should be present (even/balanced):\n$rendered")
        assertTrue(rendered.contains("- `a` — First option"), rendered)
        assertTrue(rendered.contains("*[Documentation](https://example.com/step)*"), rendered)
    }

    @Test
    fun `sanitization neutralizes inline links whose labels contain inline code and rejects backtick info fences`() {
        val prose = """
            See [`foo`](command:workbench.action.terminal.new) and `[literal](command:ignored)`.
            ```groovy`not-a-fence
            [escaped](command:exec) and <script>x</script>
        """.trimIndent()
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock(code = "safe()"),
            documentation = StructuredDocumentation(summary = prose),
        )

        val rendered = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertTrue(rendered.contains("See `foo` and `[literal](command:ignored)`."), rendered)
        assertFalse(rendered.contains("command:workbench"), rendered)
        assertFalse(rendered.contains("command:exec"), rendered)
        assertFalse(rendered.contains("<script>"), rendered)
    }

    @Test
    fun `prose truncation ending on a closing fence keeps the fence bare before ellipsis`() {
        val docWithExactSixLineFence = listOf(
            "Example:",
            "",
            "```groovy",
            "step(a: 1)",
            "step(b: 2)",
            "```",
            "More text after the example.",
        ).joinToString("\n")
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock(code = "step(a: int)"),
            documentation = StructuredDocumentation(
                summary = docWithExactSixLineFence,
                params = listOf(DocumentedParam(name = "a", description = "First option")),
            ),
        )

        val rendered = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertFalse(rendered.contains("```…"), "Closing fence must remain bare:\n$rendered")
        assertTrue(rendered.contains("```\n\n…"), rendered)
        assertTrue(rendered.contains("- `a` — First option"), rendered)
    }

    @Test
    fun `unmatched backtick runs and backtick-wrapped links in Band 1 or deprecation since are neutralized`() {
        val model = HoverModel(
            kind = HoverSymbolKind.JENKINS_STEP,
            signature = SignatureBlock(code = "safe()"),
            deprecation = DeprecationNotice(message = "Old", since = "`[pwn](command:exec)`"),
            documentation = StructuredDocumentation(summary = "Bad ``[pwn](command:exec)` run."),
        )

        val rendered = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertFalse(rendered.contains("command:exec"), rendered)
    }

    private fun sampleFullModel(hoverRange: Range? = null): HoverModel = HoverModel(
        kind = HoverSymbolKind.JENKINS_STEP,
        provenance = ProvenanceHeader(
            container = "com.example.Greeter",
            tags = listOf(ProvenanceTag("GDK", BadgeTone.ORIGIN_PILL)),
        ),
        signature = SignatureBlock(
            code = "String greet(String name)",
            contextHeaderLine = "on com.example.Greeter",
        ),
        deprecation = DeprecationNotice(
            message = "Use greetUser instead.",
            since = "2.1",
            forRemoval = true,
        ),
        semanticNotes = listOf(SemanticNote("Nullability", "Never returns null")),
        documentation = StructuredDocumentation(
            summary = "Builds a greeting for the given user.",
            body = "Trims leading and trailing spaces.",
            params = listOf(
                DocumentedParam(
                    name = "name",
                    type = "String",
                    defaultValue = "'world'",
                    required = true,
                    validValues = listOf("alice", "bob"),
                    description = "Target user name",
                ),
            ),
            returns = "The formatted greeting",
            throws = listOf(DocumentedThrows("IllegalArgumentException", "if name is blank")),
            seeAlso = listOf("greetUser"),
        ),
        footer = FooterMetadata(
            memberSummary = "2 overloads",
            since = "1.0",
            artifact = "greeter-core:1.4",
            externalDocsUrl = "https://example.com/docs/greeter",
        ),
        statusNotice = "Resolved from workspace sources",
        range = hoverRange,
    )
}
