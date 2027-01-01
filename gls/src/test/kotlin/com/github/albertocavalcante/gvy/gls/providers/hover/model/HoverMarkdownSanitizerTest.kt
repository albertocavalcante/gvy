// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HoverMarkdownSanitizerTest {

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

    @Test
    fun `neutralizes unsafe links whose quoted titles contain unbalanced parentheses`() {
        val prose = """
            See [click1](command:foo "a (") and [click2](javascript:alert(1) 'a (')
            and [safe](https://example.com/it's) and [angled](<https://example.com>).
        """.trimIndent()
        val model = HoverModel(
            kind = HoverSymbolKind.METHOD,
            signature = SignatureBlock(code = "safe()"),
            documentation = StructuredDocumentation(summary = prose),
        )

        val rendered = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertFalse(rendered.contains("command:"), rendered)
        assertFalse(rendered.contains("javascript:"), rendered)
        assertTrue(rendered.contains("See click1 and click2"), rendered)
        assertTrue(rendered.contains("[safe](https://example.com/it's)"), rendered)
        assertTrue(rendered.contains("[angled](https://example.com)"), rendered)
        assertFalse(rendered.contains("&lt;https://example.com&gt;"), rendered)
    }

    @Test
    fun `escapes multi-line raw HTML tags in prose and HTML inside externalDocsLabel`() {
        val prose = "Line1 <span\nstyle=\"color:red\">bad</span> and <a\nhref=\"command:foo\">click</a>"
        val model = HoverModel(
            kind = HoverSymbolKind.METHOD,
            signature = SignatureBlock(code = "safe()"),
            documentation = StructuredDocumentation(summary = prose),
            footer = FooterMetadata(
                externalDocsUrl = "https://example.com/docs",
                externalDocsLabel = "Docs <script>alert(1)</script>",
            ),
        )

        for (profile in listOf(HoverRenderProfile.STANDARD_MARKDOWN, HoverRenderProfile.VSCODE_RICH)) {
            val parts = HoverRenderer.renderParts(model, profile)
            val docs = assertNotNull(parts.docsPart)
            assertFalse(docs.contains("<span"), "$profile docsPart leaked multi-line span:\n$docs")
            assertFalse(docs.contains("<a\n"), "$profile docsPart leaked multi-line anchor:\n$docs")
            assertFalse(docs.contains("<script>"), "$profile footer leaked script tag:\n$docs")
            assertTrue(docs.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), docs)
        }
    }

    @Test
    fun `neutralizes unsafe reference link definitions inside blockquotes, lists, and multi-line forms`() {
        val prose = listOf(
            "> [q]: command:workbench.action.terminal.new",
            "- [item]: command:workbench.action.terminal.new",
            "[multi",
            "label]: command:workbench.action.terminal.new",
            "[titled]: command:workbench.action.terminal.new \"line1",
            "line2\"",
        ).joinToString("\n")
        val model = HoverModel(
            kind = HoverSymbolKind.METHOD,
            signature = SignatureBlock(code = "safe()"),
            documentation = StructuredDocumentation(summary = prose),
        )

        for (profile in HoverRenderProfile.entries) {
            val rendered = HoverRenderer.render(model, profile).contents.right.value
            assertFalse(rendered.contains("command:"), "$profile leaked reference definition:\n$rendered")
        }
        val std = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertTrue(std.contains("> q"), std)
        assertTrue(std.contains("- item"), std)
        assertTrue(std.contains("multi label"), std)
        assertTrue(std.contains("titled"), std)
    }

    @Test
    fun `malformed outer link title cannot smuggle an inner unsafe command link`() {
        val prose = """
            [a](https://example.com "x) [b](command:exec "y") and [ok](https://example.com/a_(b) "title (1)")
        """.trimIndent()
        val model = HoverModel(
            kind = HoverSymbolKind.METHOD,
            signature = SignatureBlock(code = "safe()"),
            documentation = StructuredDocumentation(summary = prose),
        )

        for (profile in HoverRenderProfile.entries) {
            val rendered = HoverRenderer.render(model, profile).contents.right.value
            assertFalse(rendered.contains("command:exec"), "$profile leaked smuggled command link:\n$rendered")
        }
        val std = HoverRenderer.render(model, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertTrue(std.contains("""[ok](https://example.com/a_(b) "title (1)")"""), std)
    }
}
