// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.sources.JavaSourceInspector
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DocumentationModelAdapterTest {

    @Test
    fun `empty documentation adapts to empty parts and leaves HoverModel unchanged`() {
        val adapted = DocumentationModelAdapter.adapt(Documentation.EMPTY)

        assertNull(adapted.deprecation)
        assertNull(adapted.documentation)
        assertNull(adapted.footer)

        val base = HoverModel(
            kind = HoverSymbolKind.METHOD,
            signature = SignatureBlock("void ping()"),
        )
        assertEquals(base, base.withDocumentation(Documentation.EMPTY))
    }

    @Test
    fun `deduplicates summary when description starts with summary prefix`() {
        val doc = Documentation(
            summary = "Adds two numbers",
            description = "Adds two numbers. Handles overflow safely.",
        )

        val adapted = DocumentationModelAdapter.adapt(doc)
        val structured = assertNotNull(adapted.documentation)

        assertEquals("Adds two numbers. Handles overflow safely.", structured.summary)
        assertNull(structured.body)
    }

    @Test
    fun `deduplicates truncated HTML summary before normalizing so bold markup does not duplicate summary`() {
        val doc = Documentation(
            summary = "Returns <b>formatted...",
            description = "Returns <b>formatted</b> output for callers.",
        )

        val adapted = DocumentationModelAdapter.adapt(doc)
        val structured = assertNotNull(adapted.documentation)

        assertEquals("Returns **formatted** output for callers.", structured.summary)
        assertNull(structured.body)
    }

    @Test
    fun `does not treat inheritDoc inside code spans or fences as active inheritance and caps expansion`() {
        val codeOnly = Documentation(
            summary = "Example: `{@inheritDoc}...",
            description = "Example: `{@inheritDoc}`\n\n```groovy\n// {@inheritDoc}\n```",
        )
        assertFalse(DocumentationInheritance.containsInheritDoc(codeOnly))
        val unchanged = DocumentationInheritance.merge(
            codeOnly,
            Documentation(summary = "Parent text", description = "Parent text"),
        )
        assertEquals(codeOnly.description, unchanged.description)

        val bigParent = Documentation(description = "X".repeat(12_000))
        val amplifyingChild = Documentation(
            description = List(6) { "{@inheritDoc}" }.joinToString(" "),
        )
        val bounded = DocumentationInheritance.merge(amplifyingChild, bigParent)
        assertTrue(bounded.description.length <= MAX_INHERITED_DOC_CHARS, "Length=${bounded.description.length}")
        assertFalse(DocumentationInheritance.containsInheritDoc(bounded))
    }

    @Test
    fun `keeps summary and body separate when description does not repeat summary`() {
        val doc = Documentation(
            summary = "Computes the hash using {@code SHA-256}.",
            description = "See {@link java.security.MessageDigest#getInstance(String)} for details.",
        )

        val adapted = DocumentationModelAdapter.adapt(doc)
        val structured = assertNotNull(adapted.documentation)

        assertEquals("Computes the hash using `SHA-256`.", structured.summary)
        assertEquals("See `MessageDigest.getInstance(String)` for details.", structured.body)
    }

    @Test
    fun `maps params, returns, throws, see, deprecated, since, and author into structured bands`() {
        val doc = Documentation(
            summary = "Formats a greeting.",
            params = linkedMapOf(
                "name" to "the target {@code String}",
                "loud" to "whether to uppercase",
            ),
            returnDoc = "the formatted message",
            throws = linkedMapOf("IllegalArgumentException" to "when {@code name} is blank"),
            see = listOf("{@link #greetAll(List)}"),
            deprecated = "Use {@link #formatGreeting(String)} instead.",
            since = "1.2",
            author = "Ada Lovelace",
        )

        val adapted = DocumentationModelAdapter.adapt(doc)

        assertEquals(DeprecationNotice("Use `formatGreeting(String)` instead."), adapted.deprecation)
        val structured = assertNotNull(adapted.documentation)
        assertEquals("Formats a greeting.", structured.summary)
        assertEquals(
            listOf(
                DocumentedParam(name = "name", description = "the target `String`"),
                DocumentedParam(name = "loud", description = "whether to uppercase"),
            ),
            structured.params,
        )
        assertEquals("the formatted message", structured.returns)
        assertEquals(
            listOf(DocumentedThrows("IllegalArgumentException", "when `name` is blank")),
            structured.throws,
        )
        assertEquals(listOf("`greetAll(List)`"), structured.seeAlso)
        assertEquals(FooterMetadata(since = "1.2", author = "Ada Lovelace"), adapted.footer)
    }

    @Test
    fun `withDocumentation merges cleanly into existing model and renders without tables or warning emoji`() {
        val base = HoverModel(
            kind = HoverSymbolKind.CLASS,
            provenance = ProvenanceHeader(container = "com.example"),
            signature = SignatureBlock("class Greeter"),
            footer = FooterMetadata(memberSummary = "2 methods · 1 field"),
        )
        val doc = Documentation(
            summary = "Formats greetings.",
            params = linkedMapOf("a" to "first", "b" to "second"),
            deprecated = "Use ModernGreeter.",
            since = "2.0",
            author = "Grace Hopper",
        )

        val merged = base.withDocumentation(doc)
        val rendered = HoverRenderer.render(merged, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value

        assertTrue(rendered.contains("> **Deprecated**: Use ModernGreeter."), rendered)
        assertFalse(rendered.contains("⚠"), rendered)
        assertTrue(rendered.contains("- `a` — first"), rendered)
        assertTrue(rendered.contains("- `b` — second"), rendered)
        assertFalse(rendered.contains("| Name |"), "Must not render Markdown parameter table:\n$rendered")
        assertTrue(rendered.contains("*2 methods · 1 field · Since 2.0 · Author: Grace Hopper*"), rendered)
        assertFalse(rendered.contains("---\n\n*2 methods"), "Never emit --- before Band 4:\n$rendered")
    }

    @Test
    fun `deduplicates ellipsis-truncated summary and filters blank param, throws, and empty rendered tags`() {
        val longDescription = "Processes incoming billing events across distributed partitions " +
            "and writes durable audit records to storage."
        val truncatedSummary = longDescription.take(100) + "..."
        val doc = Documentation(
            summary = truncatedSummary,
            description = longDescription,
            params = linkedMapOf("   " to "ignored", " id " to "record id"),
            returnDoc = "{@literal }",
            throws = linkedMapOf("" to "ignored", " IOException " to "on disk error"),
            since = "{@literal }",
            author = "   ",
        )

        val adapted = DocumentationModelAdapter.adapt(doc)
        val structured = assertNotNull(adapted.documentation)

        assertEquals(longDescription, structured.summary)
        assertNull(structured.body)
        assertEquals(listOf(DocumentedParam(name = "id", description = "record id")), structured.params)
        assertNull(structured.returns)
        assertEquals(
            listOf(DocumentedThrows(exception = "IOException", description = "on disk error")),
            structured.throws,
        )
        assertNull(adapted.footer)
    }

    @Test
    fun `merge helpers preserve incoming omittedParamCount and externalDocsLabel when existing fields are blank`() {
        val existingDoc =
            StructuredDocumentation(summary = "Existing summary", params = emptyList(), omittedParamCount = 0)
        val incomingDoc = StructuredDocumentation(
            summary = "Incoming summary",
            params = listOf(DocumentedParam("a", description = "first")),
            omittedParamCount = 3,
        )
        val mergedDoc = assertNotNull(mergeStructuredDocumentation(existingDoc, incomingDoc))
        assertEquals("Existing summary", mergedDoc.summary)
        assertEquals(1, mergedDoc.params.size)
        assertEquals(3, mergedDoc.omittedParamCount)

        val existingFooter = FooterMetadata(since = "   ", externalDocsUrl = "   ", externalDocsLabel = "Default")
        val incomingFooter = FooterMetadata(
            since = "2.0",
            externalDocsUrl = "https://example.com/api",
            externalDocsLabel = "API Reference",
        )
        val mergedFooter = assertNotNull(mergeFooterMetadata(existingFooter, incomingFooter))
        assertEquals("2.0", mergedFooter.since)
        assertEquals("https://example.com/api", mergedFooter.externalDocsUrl)
        assertEquals("API Reference", mergedFooter.externalDocsLabel)
    }

    @Test
    fun `normalizes HTML markup across summary, body, params, returns, throws, deprecated, and seeAlso`() {
        val doc = Documentation(
            summary = "<p>Parses <code>JSON</code> input.</p>",
            description = "<p>Parses <code>JSON</code> input.</p><ul><li>Supports <b>UTF-8</b></li></ul>",
            params = linkedMapOf("raw" to "the <i>encoded</i> <script>alert(1)</script>payload"),
            returnDoc = "a <code>Map&lt;String, Object&gt;</code>",
            throws = linkedMapOf(
                "IllegalArgumentException" to "if <a href=\"javascript:alert(1)\">input</a> is invalid",
            ),
            deprecated = "Use <a href=\"https://example.com/v2\">v2 API</a>.",
            see = listOf("<a href=\"https://example.com/spec\">JSON Spec</a>"),
        )

        val adapted = DocumentationModelAdapter.adapt(doc)
        val structured = assertNotNull(adapted.documentation)

        assertTrue(structured.summary.contains("Parses `JSON` input."), structured.summary)
        assertTrue(structured.summary.contains("- Supports **UTF-8**"), structured.summary)
        assertFalse(structured.summary.contains("<p>"), structured.summary)
        assertEquals("the *encoded* payload", structured.params.single().description)
        assertEquals("a `Map<String, Object>`", structured.returns)
        assertEquals("if input is invalid", structured.throws.single().description)
        assertEquals(DeprecationNotice("Use [v2 API](https://example.com/v2)."), adapted.deprecation)
        assertEquals(listOf("[JSON Spec](https://example.com/spec)"), structured.seeAlso)
    }

    @Test
    fun `does not duplicate wrapped or inline-tagged Java Javadoc first sentence`() {
        val inspector = JavaSourceInspector()
        val wrappedSource = """
            package com.example;

            /**
             * First sentence that
             * wraps across two lines. Second sentence follows.
             */
            public class WrappedDoc {}
        """.trimIndent()
        val wrappedDoc = assertNotNull(inspector.inspectClassFromContent(wrappedSource, "com.example.WrappedDoc"))
            .documentation
        val wrappedStructured = assertNotNull(DocumentationModelAdapter.adapt(wrappedDoc).documentation)
        assertNull(wrappedStructured.body, "Wrapped first sentence must not duplicate into body")
        assertEquals(1, wrappedStructured.summary.split("First sentence that").size - 1, wrappedStructured.summary)

        val inlineTagSource = """
            package com.example;

            /**
             * The {@link java.lang.System} class provides <code>out</code>
             * and {@code err} streams. It cannot be instantiated.
             */
            public class TaggedDoc {}
        """.trimIndent()
        val taggedDoc = assertNotNull(inspector.inspectClassFromContent(inlineTagSource, "com.example.TaggedDoc"))
            .documentation
        val taggedStructured = assertNotNull(DocumentationModelAdapter.adapt(taggedDoc).documentation)
        assertNull(taggedStructured.body, "Inline-tagged first sentence must not duplicate into body")
        assertTrue(taggedStructured.summary.contains("The `System` class provides `out`"), taggedStructured.summary)
        assertTrue(
            taggedStructured.summary.contains("`err` streams. It cannot be instantiated."),
            taggedStructured.summary,
        )
        assertEquals(
            1,
            taggedStructured.summary.split("It cannot be instantiated.").size - 1,
            taggedStructured.summary,
        )

        val oneLineSource = """
            package com.example;

            /**
             * Concise one-line summary. Extra detail.
             */
            public class OneLineDoc {}
        """.trimIndent()
        val oneLineDoc = assertNotNull(inspector.inspectClassFromContent(oneLineSource, "com.example.OneLineDoc"))
            .documentation
        val oneLineStructured = assertNotNull(DocumentationModelAdapter.adapt(oneLineDoc).documentation)
        assertNull(oneLineStructured.body)
        assertEquals("Concise one-line summary. Extra detail.", oneLineStructured.summary)

        val punctuationOnlySummary = Documentation(summary = "...", description = "Actual description.")
        val adaptedPunctuation = assertNotNull(DocumentationModelAdapter.adapt(punctuationOnlySummary).documentation)
        assertEquals("...", adaptedPunctuation.summary)
        assertEquals("Actual description.", adaptedPunctuation.body)
    }
}
