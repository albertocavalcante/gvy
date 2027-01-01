// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.MarkupKind
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Three-profile golden snapshot suite and automated UX/security invariant checks for [HoverRenderer].
 *
 * Run with `-DupdateGolden=true` to regenerate committed golden files after intentional layout changes.
 */
class HoverGoldenTest {

    private val updateGolden: Boolean = System.getProperty("updateGolden").equals("true", ignoreCase = true)

    @Test
    fun `all representative hover cards match golden snapshots and satisfy invariants across all three profiles`() {
        for ((name, model) in representativeCards()) {
            val actualSections = HoverRenderProfile.entries.joinToString("\n\n") { profile ->
                val parts = HoverRenderer.renderParts(model, profile)
                val rendered = HoverRenderer.render(model, profile)
                assertHoverInvariants(name, model, profile, parts, rendered)
                "<!-- profile: ${profile.name} -->\n${rendered.contents.right.value}"
            } + "\n"

            assertMatchesGolden(name, actualSections)
        }
    }

    private fun assertMatchesGolden(name: String, actual: String) {
        val resourcePath = "hover/golden/$name.md"
        if (updateGolden) {
            val goldenFile = Path.of("src/test/resources/$resourcePath")
            Files.createDirectories(goldenFile.parent)
            Files.writeString(goldenFile, actual)
            return
        }
        val stream = javaClass.classLoader.getResourceAsStream(resourcePath)
        val expected = assertNotNull(
            stream,
            "Missing golden file src/test/resources/$resourcePath. Run with -DupdateGolden=true to generate.",
        ).bufferedReader(Charsets.UTF_8).use { CodeFence.normalizeLineEndings(it.readText()) }
        assertEquals(expected, actual, "Golden mismatch for $resourcePath")
    }

    private fun assertHoverInvariants(
        name: String,
        model: HoverModel,
        profile: HoverRenderProfile,
        parts: RenderedHoverParts,
        rendered: Hover,
    ) {
        val markup = assertNotNull(rendered.contents.right, "$name/$profile must produce MarkupContent")
        val expectedKind = if (profile == HoverRenderProfile.PLAIN_TEXT) MarkupKind.PLAINTEXT else MarkupKind.MARKDOWN
        assertEquals(expectedKind, markup.kind, "$name/$profile MarkupKind")

        val text = markup.value
        assertTrue(text.isNotBlank(), "$name/$profile rendered text must not be blank")
        assertFalse(text.contains('\r'), "$name/$profile must not emit CRLF")
        assertContentHygiene(name, profile, text)
        assertDividerDiscipline(name, profile, parts, text)
        assertProfileIsolation(name, profile, parts, text)

        val firstSigLine = model.signature.code.lines().first().trim()
        assertTrue(text.contains(firstSigLine), "$name/$profile missing signature line '$firstSigLine':\n$text")
    }

    private fun assertContentHygiene(name: String, profile: HoverRenderProfile, text: String) {
        for (heading in BANNED_AST_HEADINGS) {
            assertFalse(text.contains(heading), "$name/$profile leaked AST heading '$heading':\n$text")
        }
        for (phrase in BANNED_PLACEHOLDER_PHRASES) {
            assertFalse(text.contains(phrase), "$name/$profile leaked placeholder '$phrase':\n$text")
        }
        assertFalse(text.contains("⚠"), "$name/$profile must never emit bare warning emoji:\n$text")
        assertFalse(text.contains("| Name | Type |"), "$name/$profile must never emit Markdown param tables:\n$text")
        assertFalse(text.contains("command:"), "$name/$profile must not emit command: links:\n$text")
        assertFalse(text.contains("javascript:"), "$name/$profile must not emit javascript: links:\n$text")
        assertFalse(text.contains("<script"), "$name/$profile must not emit raw script tags:\n$text")
    }

    private fun assertDividerDiscipline(
        name: String,
        profile: HoverRenderProfile,
        parts: RenderedHoverParts,
        text: String,
    ) {
        val ruleCount = text.lines().count { it.trim() == "---" }
        if (profile == HoverRenderProfile.PLAIN_TEXT || !parts.hasBand3Content) {
            assertEquals(0, ruleCount, "$name/$profile must not emit horizontal rules:\n$text")
        } else {
            assertEquals(1, ruleCount, "$name/$profile must emit exactly one horizontal rule before Band 3:\n$text")
        }
        assertFalse(
            FOOTER_AFTER_RULE_REGEX.containsMatchIn(text),
            "$name/$profile emitted `---` immediately before Band 4:\n$text",
        )
    }

    private fun assertProfileIsolation(
        name: String,
        profile: HoverRenderProfile,
        parts: RenderedHoverParts,
        text: String,
    ) {
        when (profile) {
            HoverRenderProfile.STANDARD_MARKDOWN -> {
                assertFalse(text.contains("<span"), "$name/STANDARD_MARKDOWN must not emit <span>:\n$text")
                assertFalse(text.contains("$("), "$name/STANDARD_MARKDOWN must not emit codicons:\n$text")
            }
            HoverRenderProfile.PLAIN_TEXT -> {
                assertFalse(text.contains("<span"), "$name/PLAIN_TEXT must not emit <span>:\n$text")
                assertFalse(text.contains("$("), "$name/PLAIN_TEXT must not emit codicons:\n$text")
                assertFalse(text.contains("```"), "$name/PLAIN_TEXT must not emit code fences:\n$text")
                assertFalse(text.contains("**"), "$name/PLAIN_TEXT must not emit bold markers:\n$text")
            }
            HoverRenderProfile.VSCODE_RICH -> {
                assertFalse(text.contains("$("), "$name/VSCODE_RICH must not emit codicons:\n$text")
                parts.docsPart?.let { docs ->
                    assertFalse(docs.contains("<span"), "$name/VSCODE_RICH docsPart must not emit <span>:\n$docs")
                }
                for (match in SPAN_TAG_REGEX.findAll(parts.headerPart)) {
                    val style = match.groupValues[1]
                    assertTrue(
                        VsCodeSpanStyle.VSCODE_STYLE_REGEX.matches(style),
                        "$name/VSCODE_RICH span style violates VS Code allowlist: '$style'",
                    )
                    assertFalse(
                        HEX_COLOR_REGEX.containsMatchIn(style),
                        "$name/VSCODE_RICH span style must use CSS variables, not hex colors: '$style'",
                    )
                }
            }
        }
    }

    private fun representativeCards(): List<Pair<String, HoverModel>> =
        declarationCards() + callAndPropertyCards() + variableAndContextualCards() + listOf(jenkinsCompressedCard())

    private fun declarationCards(): List<Pair<String, HoverModel>> = listOf(
        "01-class-declaration" to HoverModel(
            kind = HoverSymbolKind.CLASS,
            provenance = ProvenanceHeader(container = "com.example.billing"),
            signature = SignatureBlock("class InvoiceService extends BaseService implements Closeable"),
            footer = FooterMetadata(memberSummary = "4 methods · 2 fields"),
        ).withDocumentation(
            Documentation(
                summary = "Processes customer invoices and emits audit events.",
                since = "1.4",
                author = "Billing Team",
            ),
        ),
        "02-enum-declaration" to HoverModel(
            kind = HoverSymbolKind.ENUM,
            provenance = ProvenanceHeader(container = "com.example.orders"),
            signature = SignatureBlock("enum OrderStatus"),
            footer = FooterMetadata(memberSummary = "1 method · 3 fields"),
        ).withDocumentation(
            Documentation(summary = "Lifecycle states for a customer order."),
        ),
        "03-annotation-type" to HoverModel(
            kind = HoverSymbolKind.ANNOTATION_TYPE,
            provenance = ProvenanceHeader(container = "com.example.meta"),
            signature = SignatureBlock("@interface Audited"),
            footer = FooterMetadata(memberSummary = "1 method"),
        ),
        "04-method-full-groovydoc" to HoverModel(
            kind = HoverSymbolKind.METHOD,
            provenance = ProvenanceHeader(container = "com.example.billing.InvoiceService"),
            signature = SignatureBlock(
                code = listOf(
                    "Invoice createInvoice(",
                    "    String customerId,",
                    "    BigDecimal amount,",
                    "    Currency currency = USD",
                    ")",
                ).joinToString("\n"),
            ),
        ).withDocumentation(
            Documentation(
                summary = "Creates a new invoice for the given customer using {@code BigDecimal}.",
                params = linkedMapOf(
                    "customerId" to "unique customer identifier",
                    "amount" to "positive invoice total",
                    "currency" to "ISO currency code",
                ),
                returnDoc = "the persisted {@link Invoice} record",
                throws = linkedMapOf("IllegalArgumentException" to "if {@code amount} is not positive"),
                see = listOf("{@link #createInvoice(InvoiceRequest)}"),
                deprecated = "Use {@link #createInvoice(InvoiceRequest)} instead.",
                since = "1.0",
                author = "Ada Lovelace",
            ),
        ),
    )

    private fun callAndPropertyCards(): List<Pair<String, HoverModel>> = listOf(
        "05-gdk-method-call" to HoverModel(
            kind = HoverSymbolKind.EXTENSION_METHOD,
            provenance = ProvenanceHeader(
                container = "org.codehaus.groovy.runtime.DefaultGroovyMethods",
                tags = listOf(ProvenanceTag("GDK", BadgeTone.ORIGIN_PILL)),
            ),
            signature = SignatureBlock("List<T> findAll(Closure closure)"),
            documentation = StructuredDocumentation(summary = "Finds all values matching the closure condition."),
        ),
        "06-dynamic-method-call" to HoverModel(
            kind = HoverSymbolKind.METHOD,
            provenance = ProvenanceHeader(
                container = "client",
                tags = listOf(ProvenanceTag("dynamic", BadgeTone.WARNING)),
            ),
            signature = SignatureBlock("client.fetchInvoice(id)"),
        ),
        "07-resolved-property-access" to HoverModel(
            kind = HoverSymbolKind.PROPERTY,
            provenance = ProvenanceHeader(
                container = "com.example.orders.Customer",
                tags = listOf(ProvenanceTag("safe (?.)", BadgeTone.MUTED)),
            ),
            signature = SignatureBlock("String displayName"),
        ).withDocumentation(
            Documentation(summary = "Customer display name formatted for receipts."),
        ),
        "10-constructor-call" to HoverModel(
            kind = HoverSymbolKind.CONSTRUCTOR,
            provenance = ProvenanceHeader(
                container = "com.example.animals.Animal",
                tags = listOf(ProvenanceTag("super constructor", BadgeTone.MUTED)),
            ),
            signature = SignatureBlock("super(name)"),
        ),
    )

    private fun variableAndContextualCards(): List<Pair<String, HoverModel>> = listOf(
        "08-inferred-local-variable" to HoverModel(
            kind = HoverSymbolKind.LOCAL_VARIABLE,
            provenance = ProvenanceHeader(
                container = "local",
                tags = listOf(ProvenanceTag("inferred", BadgeTone.TYPE_ACCENT)),
            ),
            signature = SignatureBlock("ArrayList<Integer> scores"),
        ),
        "09-dynamic-local-variable" to HoverModel(
            kind = HoverSymbolKind.LOCAL_VARIABLE,
            provenance = ProvenanceHeader(
                container = "local",
                tags = listOf(ProvenanceTag("dynamic", BadgeTone.WARNING)),
            ),
            signature = SignatureBlock("def payload"),
        ),
        "11-contextual-hex-literal" to HoverModel(
            kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("hex literal", BadgeTone.MUTED))),
            signature = SignatureBlock("int 0xFF"),
            semanticNotes = listOf(SemanticNote("Value", "255 · 0b11111111")),
        ),
        "12-contextual-gstring-map-key" to HoverModel(
            kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("GString map key", BadgeTone.WARNING))),
            signature = SignatureBlock("\"key_\${id}\""),
            semanticNotes = listOf(
                SemanticNote(
                    label = "Hazard",
                    value = "GString keys do not equal String keys in Map lookups; " +
                        "call `.toString()` if looking up by String.",
                ),
            ),
        ),
        "13-closure" to HoverModel(
            kind = HoverSymbolKind.CLOSURE,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("closure", BadgeTone.TYPE_ACCENT))),
            signature = SignatureBlock("{ String name, int age = 25 -> ... }"),
        ),
    )

    private fun jenkinsCompressedCard(): Pair<String, HoverModel> = "14-jenkins-step-compressed" to HoverModel(
        kind = HoverSymbolKind.JENKINS_STEP,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("Jenkins Step", BadgeTone.ORIGIN_PILL))),
        signature = SignatureBlock(
            code = listOf(
                "deployRelease(",
                "    service: String,",
                "    cluster: String,",
                "    optFirst: String = alpha,",
                "    optSecond: int = 30,",
                "    optThird: boolean = false,",
                "    // +6 optional parameters",
                ")",
            ).joinToString("\n"),
            parametersElidedInSignature = true,
        ),
        deprecation = DeprecationNotice(message = "Legacy step. Use `deployV2` instead.", since = "3.0"),
        documentation = StructuredDocumentation(
            summary = "Deploys a release artifact to the target cluster.",
            params = listOf(
                DocumentedParam("service", "String", required = true, description = "Target service"),
                DocumentedParam("cluster", "String", required = true, description = "Cluster name"),
                DocumentedParam("optFirst", "String", defaultValue = "alpha", description = "First optional"),
                DocumentedParam("optSecond", "int", defaultValue = "30", description = "Timeout seconds"),
                DocumentedParam("optThird", "boolean", defaultValue = "false", description = "Dry run flag"),
            ),
            omittedParamCount = 6,
        ),
        footer = FooterMetadata(
            artifact = "deploy-plugin",
            externalDocsUrl = "https://www.jenkins.io/doc/pipeline/steps/deploy-plugin/",
        ),
    )

    private companion object {
        val BANNED_AST_HEADINGS = listOf(
            "### Method",
            "### Class",
            "### Field",
            "### Property",
            "### Parameter",
            "### Variable Declaration",
            "### Property Access",
            "### Method Call",
            "### Constructor Call",
            "### Binary Expression",
            "### Closure",
            "### List Literal",
            "### Map Literal",
            "### String literal",
            "### GString",
            "### Import",
            "### Package",
            "### Annotation",
            "### Expression",
        )
        val BANNED_PLACEHOLDER_PHRASES = listOf(
            "No documentation available",
            "No additional symbol information is available.",
            "No information available",
        )
        val SPAN_TAG_REGEX = Regex("""<span style="([^"]+)">""")
        val HEX_COLOR_REGEX = Regex("""#[0-9a-fA-F]{3,8}""")
        val FOOTER_AFTER_RULE_REGEX = Regex("""---\n\n\*[^*\n]+\*\s*$""")
    }
}
