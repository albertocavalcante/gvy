// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HtmlToMarkdownNormalizerTest {

    @Test
    fun `converts JDK Javadoc paragraphs, inline code, emphasis, and lists to CommonMark`() {
        val html = """
            <p>Returns a <b>sublist</b> of <i>this</i> list between <code>fromIndex</code> and <tt>toIndex</tt>.</p>
            <p>Supported operations:</p>
            <ul>
                <li><strong>Fast</strong> random access</li>
                <li><em>Structural</em> updates via <kbd>add</kbd></li>
            </ul>
            <ol>
                <li>First step</li>
                <li>Second step</li>
            </ol>
        """.trimIndent()

        val md = HtmlToMarkdownNormalizer.normalize(html)

        assertTrue(
            md.contains("Returns a **sublist** of *this* list between `fromIndex` and `toIndex`."),
            "Actual:\n$md",
        )
        assertTrue(md.contains("Supported operations:"), "Actual:\n$md")
        assertTrue(md.contains("- **Fast** random access"), "Actual:\n$md")
        assertTrue(md.contains("- *Structural* updates via `add`"), "Actual:\n$md")
        assertTrue(md.contains("1. First step"), "Actual:\n$md")
        assertTrue(md.contains("2. Second step"), "Actual:\n$md")
        assertFalse(md.contains("<p>"), md)
        assertFalse(md.contains("<li>"), md)
        assertFalse(md.contains("<code>"), md)
    }

    @Test
    fun `converts pre, pre-code, and pre-inline-code blocks into fenced code blocks preserving indentation`() {
        val preCode = """
            <p>Example:</p>
            <pre><code>
            List&lt;String&gt; items = new ArrayList&lt;&gt;();
                items.add("hello");
            </code></pre>
        """.trimIndent()

        val mdCode = HtmlToMarkdownNormalizer.normalize(preCode)
        assertTrue(
            mdCode.contains(
                "```\nList<String> items = new ArrayList<>();\n    items.add(\"hello\");\n```",
            ),
            mdCode,
        )

        val preInlineTag = """
            <p>Groovy example:</p>
            <pre>{@code
            def map = [a: 1]
                map.each { k, v -> println "${'$'}k=${'$'}v" }
            }</pre>
        """.trimIndent()

        val mdTag = HtmlToMarkdownNormalizer.normalize(preInlineTag)
        assertTrue(
            mdTag.contains("```\ndef map = [a: 1]\n    map.each { k, v -> println \"\$k=\$v\" }\n```"),
            mdTag,
        )
    }

    @Test
    fun `converts headings to bold paragraphs without raw markdown heading hashes and replaces hr safely`() {
        val html = """
            <h2>Overview</h2>
            <p>Line one<br/>Line two<br>Line three</p>
            <hr/>
            <blockquote>Quoted note<br />second line</blockquote>
        """.trimIndent()

        val md = HtmlToMarkdownNormalizer.normalize(html)

        assertTrue(md.contains("**Overview**"), md)
        assertFalse(md.contains("## Overview"), "Headings must not emit # hashes:\n$md")
        assertTrue(md.contains("Line one  \nLine two  \nLine three"), md)
        assertFalse(md.contains("---"), "Must not emit horizontal rule dashes:\n$md")
        assertTrue(md.contains("> Quoted note  \n> second line"), md)
    }

    @Test
    fun `allows safe external links and strips unsafe or relative href schemes to plain label`() {
        val html = """
            See <a href="https://docs.oracle.com/en/java/?a=1&amp;b=2">Java Docs</a>,
            <a href="http://example.com/guide">Guide</a>,
            <a href="javascript:alert(1)">Evil JS</a>,
            <a href="command:workbench.action.terminal.new">Evil Cmd</a>,
            <a href="data:text/html,boom">Evil Data</a>,
            <a href="file:///etc/passwd">Evil File</a>,
            and <a href="relative/path.html">Relative</a>.
        """.trimIndent()

        val md = HtmlToMarkdownNormalizer.normalize(html)

        assertTrue(md.contains("[Java Docs](https://docs.oracle.com/en/java/?a=1&b=2)"), md)
        assertTrue(md.contains("[Guide](http://example.com/guide)"), md)
        assertTrue(md.contains("Evil JS"), md)
        assertTrue(md.contains("Evil Cmd"), md)
        assertTrue(md.contains("Evil Data"), md)
        assertTrue(md.contains("Evil File"), md)
        assertTrue(md.contains("Relative"), md)
        assertFalse(md.contains("javascript:"), md)
        assertFalse(md.contains("command:"), md)
        assertFalse(md.contains("data:"), md)
        assertFalse(md.contains("file:"), md)
        assertFalse(md.contains("relative/path.html"), md)
    }

    @Test
    fun `strips dangerous script, style, iframe, object, embed blocks and unwraps benign tags`() {
        val html = """
            <p>Safe intro.</p>
            <SCRIPT type="text/javascript">
                alert("xss");
            </SCRIPT>
            <style>.x { color: red; }</style>
            <iframe src="https://evil.example">frame body</iframe>
            <object data="x.swf">obj body</object>
            <embed src="x.swf"/>
            <span style="color:red">Spoofed</span>
            <div class="note">Kept note</div>
            <!-- hidden comment -->
            <dl><dt>Key</dt><dd>Value description</dd></dl>
        """.trimIndent()

        val md = HtmlToMarkdownNormalizer.normalize(html)

        assertTrue(md.contains("Safe intro."), md)
        assertTrue(md.contains("Spoofed"), md)
        assertTrue(md.contains("Kept note"), md)
        assertTrue(md.contains("**Key**"), md)
        assertTrue(md.contains("- Value description"), md)
        assertFalse(md.contains("alert"), md)
        assertFalse(md.contains("color: red"), md)
        assertFalse(md.contains("evil.example"), md)
        assertFalse(md.contains("frame body"), md)
        assertFalse(md.contains("obj body"), md)
        assertFalse(md.contains("x.swf"), md)
        assertFalse(md.contains("<span"), md)
        assertFalse(md.contains("<div"), md)
        assertFalse(md.contains("hidden comment"), md)
    }

    @Test
    fun `decodes named and numeric HTML entities cleanly without double-decoding`() {
        val html = "A &amp; B &lt;T&gt; &quot;quoted&quot; &#39;single&#39; " +
            "&apos;apos&apos; &nbsp; &#65; &#x42; &amp;lt;"

        val md = HtmlToMarkdownNormalizer.normalize(html)

        assertEquals("A & B <T> \"quoted\" 'single' 'apos'   A B &lt;", md)
    }

    @Test
    fun `preserves Groovy generic type arguments without mistaking them for HTML tags`() {
        val text = "Returns List<String>, Map<K, V>, Foo<Bar>, Pair<A, B>, and Optional<B>."

        val md = HtmlToMarkdownNormalizer.normalize(text)

        assertEquals(text, md)
    }

    @Test
    fun `preserves existing Markdown inline code spans and fenced code blocks verbatim`() {
        val markdown = """
            Use `<script>notStripped()</script>` and `<b>literal</b>`.

            ```html
            <p>Keep <b>raw</b> &amp; untouched</p>
            ```

            <p>Outside is <b>normalized</b>.</p>
        """.trimIndent()

        val md = HtmlToMarkdownNormalizer.normalize(markdown)

        assertTrue(md.contains("`<script>notStripped()</script>`"), md)
        assertTrue(md.contains("`<b>literal</b>`"), md)
        assertTrue(md.contains("```html\n<p>Keep <b>raw</b> &amp; untouched</p>\n```"), md)
        assertTrue(md.contains("Outside is **normalized**."), md)
    }

    @Test
    fun `normalizes realistic Jenkins vars txt HTML snippet cleanly`() {
        val jenkinsVarsHtml = """
            <p>Builds and publishes the service artifact.</p>
            <p>Usage:</p>
            <pre><code>deployService(env: 'staging', dryRun: true)</code></pre>
            <p>See <a href="https://jenkins.example.com/deploy">deployment guide</a> for <var>env</var> options.</p>
        """.trimIndent()

        val md = HtmlToMarkdownNormalizer.normalize(jenkinsVarsHtml)

        assertTrue(md.contains("Builds and publishes the service artifact."), md)
        assertTrue(md.contains("```\ndeployService(env: 'staging', dryRun: true)\n```"), md)
        assertTrue(md.contains("[deployment guide](https://jenkins.example.com/deploy)"), md)
        assertTrue(md.contains("*env* options."), md)
        assertFalse(md.contains("<p>"), md)
        assertFalse(md.contains("<var>"), md)
    }

    @Test
    fun `preserves PascalCase generics matching HTML tag names while stripping ALL-CAPS dangerous tags`() {
        val generics = "Types: List<Object>, List<Script>, List<Style>, Optional<Data>, " +
            "List<Source>, List<Param>, List<Link>."
        assertEquals(generics, HtmlToMarkdownNormalizer.normalize(generics))

        val allCapsDangerous = "<p>Safe</p><SCRIPT>alert(1)</SCRIPT><OBJECT>bad</OBJECT>End"
        val cleaned = HtmlToMarkdownNormalizer.normalize(allCapsDangerous)
        assertTrue(cleaned.contains("Safe"), cleaned)
        assertTrue(cleaned.contains("End"), cleaned)
        assertFalse(cleaned.contains("alert"), cleaned)
        assertFalse(cleaned.contains("bad"), cleaned)
    }

    @Test
    fun `preserves generics and comparisons inside code and pre tags while stripping benign HTML`() {
        assertEquals("`List<String>`", HtmlToMarkdownNormalizer.normalize("<code>List<String></code>"))
        assertEquals("`List<Object>`", HtmlToMarkdownNormalizer.normalize("<code>List<Object></code>"))
        assertEquals("`a<b && c>d`", HtmlToMarkdownNormalizer.normalize("<code>a<b && c>d</code>"))
        assertEquals("`italic`", HtmlToMarkdownNormalizer.normalize("<code><i>italic</i></code>"))

        val pre = HtmlToMarkdownNormalizer.normalize("<pre><code>Map<String, Object> m</code></pre>")
        assertTrue(pre.contains("```\nMap<String, Object> m\n```"), pre)
    }

    @Test
    fun `strips dangerous tags with long attributes, comma attributes, or self-closing slash`() {
        val padding = "a".repeat(600)
        val hostile = "<p>Start</p>" +
            "<script data-pad=\"$padding\">alert('long')</script>" +
            "<script x=a,b>alert('comma')</script>" +
            "<script/>alert('slash')</script>" +
            "<p>Finish</p>"

        val md = HtmlToMarkdownNormalizer.normalize(hostile)

        assertTrue(md.contains("Start"), md)
        assertTrue(md.contains("Finish"), md)
        assertFalse(md.contains("alert"), md)
        assertFalse(md.contains(padding), md)
    }

    @Test
    fun `handles deeply nested tags and thousands of unclosed tags safely without overflow`() {
        val deep = "<b>".repeat(500) + "deep text" + "</b>".repeat(500)
        val deepMd = HtmlToMarkdownNormalizer.normalize(deep)
        assertTrue(deepMd.contains("deep text"), deepMd)

        val unclosed = "<b>".repeat(5000) + "tail"
        val unclosedMd = HtmlToMarkdownNormalizer.normalize(unclosed)
        assertTrue(unclosedMd.contains("tail"), unclosedMd)
    }

    @Test
    fun `parses real href attributes accurately and blocks entity-encoded unsafe schemes`() {
        val trickAttrs = """<a data-href="https://wrong.example" title='href="https://evil.example"' """ +
            """href='https://good.example'>Good</a>"""
        assertEquals("[Good](https://good.example)", HtmlToMarkdownNormalizer.normalize(trickAttrs))

        val encodedSchemes = """<a href="&#106;avascript:alert(1)">JS</a> """ +
            """<a href="command&#58;exec">Cmd</a>"""
        val cleaned = HtmlToMarkdownNormalizer.normalize(encodedSchemes)
        assertEquals("JS Cmd", cleaned)
    }

    @Test
    fun `handles supplementary unicode entities, backticks in code and pre, and nested list indent`() {
        val supp = HtmlToMarkdownNormalizer.normalize("Supp: &#x1D800; Bad: &#xD800;")
        assertTrue(supp.contains(String(Character.toChars(0x1D800))), supp)
        assertTrue(supp.contains("&#xD800;"), supp)

        val fencedTicks = HtmlToMarkdownNormalizer.normalize("<pre>```groovy\nprintln 1\n```</pre>")
        assertTrue(fencedTicks.startsWith("````\n"), fencedTicks)

        val inlineTicks = HtmlToMarkdownNormalizer.normalize("<code>a`b</code>")
        assertEquals("``a`b``", inlineTicks)

        val nestedList = HtmlToMarkdownNormalizer.normalize("<ul><li>Outer<ul><li>Inner</li></ul></li></ul>")
        assertTrue(nestedList.contains("- Outer\n  - Inner"), "Expected 2-space nested list:\n$nestedList")
        assertFalse(nestedList.contains("    - Inner"), "Must not double-indent to code block:\n$nestedList")
    }

    @Test
    fun `handles HTML comments containing fences, escaped angle brackets, hard breaks, and indented code`() {
        val commentWithFence = "<!--\n```groovy\ndef hidden = 1\n```\n-->\nVisible"
        assertEquals("Visible", HtmlToMarkdownNormalizer.normalize(commentWithFence))

        val escapedTag = """Use \<br> literally"""
        assertEquals("""Use \<br> literally""", HtmlToMarkdownNormalizer.normalize(escapedTag))

        val hardBreak = "First line  \nSecond line"
        assertEquals("First line  \nSecond line", HtmlToMarkdownNormalizer.normalize(hardBreak))

        val indentedCode = "Intro.\n\n    def x = 1\n    println x"
        assertEquals("Intro.\n\n    def x = 1\n    println x", HtmlToMarkdownNormalizer.normalize(indentedCode))

        val leadingIndentedCode = "    def leading = 1\n    println leading"
        assertEquals(leadingIndentedCode, HtmlToMarkdownNormalizer.normalize(leadingIndentedCode))

        val manyAmpersands = "&".repeat(4_000) + "&amp;"
        val decoded = HtmlToMarkdownNormalizer.normalize(manyAmpersands)
        assertEquals("&".repeat(4_001), decoded)
    }

    @Test
    fun `preserves spaced and leading PascalCase generics while stripping mixed-case closed dangerous tags`() {
        val spaced = "Returns List <Object> or <Object> foo() and public <Style> void render(Style s)."
        assertEquals(spaced, HtmlToMarkdownNormalizer.normalize(spaced))

        val hostileMixed = "Before <Script>alert(1)</Script> after <SCRIPT>evil()</SCRIPT> end."
        val cleaned = HtmlToMarkdownNormalizer.normalize(hostileMixed)
        assertTrue(cleaned.contains("Before"), cleaned)
        assertTrue(cleaned.contains("after"), cleaned)
        assertTrue(cleaned.contains("end."), cleaned)
        assertFalse(cleaned.contains("alert"), cleaned)
        assertFalse(cleaned.contains("evil"), cleaned)

        // Directly attached generic stays intact even when an unrelated closing tag appears later
        val attachedWithLaterClose = "Returns List<Object> and closes </object> safely."
        assertTrue(HtmlToMarkdownNormalizer.normalize(attachedWithLaterClose).contains("List<Object>"))

        // Leading / space-separated ALL-CAPS HTML tags stay HTML, not generics
        assertEquals("**bold**", HtmlToMarkdownNormalizer.normalize("<B>bold</B>"))
        assertEquals("Use **bold**", HtmlToMarkdownNormalizer.normalize("Use <B>bold</B>"))
    }

    @Test
    fun `ignores escaped or inline-code pre and comment delimiters, comments in tags, and indents ordered lists`() {
        val codePre = "Use `<pre>` here\n```groovy\n<b>keep</b>\n```"
        assertEquals(codePre, HtmlToMarkdownNormalizer.normalize(codePre))

        val escapedPre = "Use \\<pre> here\n```groovy\n<b>keep</b>\n```"
        assertEquals(escapedPre, HtmlToMarkdownNormalizer.normalize(escapedPre))

        val commentInBold = "<b><!-- </b> -->keep</b>"
        assertEquals("**keep**", HtmlToMarkdownNormalizer.normalize(commentInBold))

        val commentInList = "<ul><li>first <!-- </li> -->still first</li><li>second</li></ul>"
        val listMd = HtmlToMarkdownNormalizer.normalize(commentInList)
        assertTrue(listMd.contains("- first still first"), listMd)
        assertTrue(listMd.contains("- second"), listMd)

        val orderedNested = "<ol><li>Item<ul><li>Nested</li></ul></li></ol>"
        val orderedMd = HtmlToMarkdownNormalizer.normalize(orderedNested)
        assertEquals("1. Item\n   - Nested", orderedMd)
    }

    @Test
    fun `renders Javadoc inline tags inside pre and code blocks while preserving Markdown code verbatim`() {
        assertEquals(
            "```\nassert 2 == list.find { it > 1 }\n```",
            HtmlToMarkdownNormalizer.normalize("<pre>assert 2 == list.find { it {@code >} 1 }</pre>"),
        )
        assertEquals(
            "`Foo.bar`",
            HtmlToMarkdownNormalizer.normalize("<code>{@link Foo#bar}</code>"),
        )
        assertEquals(
            "`List.size()`",
            HtmlToMarkdownNormalizer.normalize("<code>{@linkplain java.util.List#size()}</code>"),
        )
        assertEquals(
            "`MAX`",
            HtmlToMarkdownNormalizer.normalize("<code>{@value #MAX}</code>"),
        )
        assertEquals(
            "```\n@Override\n```",
            HtmlToMarkdownNormalizer.normalize("<pre>{@literal @}Override</pre>"),
        )
        assertEquals(
            "```\na < b or c > d\n```",
            HtmlToMarkdownNormalizer.normalize("<pre>{@code a < b} or {@code c > d}</pre>"),
        )
        assertEquals(
            "```\nitems.each { nested }\n```",
            HtmlToMarkdownNormalizer.normalize("<pre>{@code items.each { nested } }</pre>"),
        )

        val markdownCode = """
            <p>Inline `{@code >}` stays raw.</p>

            ```groovy
            // {@code >} and {@link Foo#bar}
            ```
        """.trimIndent()
        val md = HtmlToMarkdownNormalizer.normalize(markdownCode)
        assertTrue(md.contains("Inline `{@code >}` stays raw."), md)
        assertTrue(md.contains("// {@code >} and {@link Foo#bar}"), md)
    }

    @Test
    fun `emits Markdown hard line breaks for compact table rows and inline br without extra blank lines`() {
        val compactTable =
            "<table><tr><th>Key</th><th>Value</th></tr><tr><td>a</td><td>1</td></tr></table>"
        assertEquals("Key — Value  \na — 1", HtmlToMarkdownNormalizer.normalize(compactTable))

        val multilineTable = """
            <table>
                <tr><th>Key</th><th>Value</th></tr>
                <tr><td>a</td><td>1</td></tr>
            </table>
        """.trimIndent()
        assertEquals("Key — Value  \na — 1", HtmlToMarkdownNormalizer.normalize(multilineTable))

        assertEquals("one  \ntwo", HtmlToMarkdownNormalizer.normalize("<p>one<br>two</p>"))
        assertEquals("> one  \n> two", HtmlToMarkdownNormalizer.normalize("<blockquote>one<br>two</blockquote>"))
        assertEquals("- one  \n  two", HtmlToMarkdownNormalizer.normalize("<ul><li>one<br>two</li></ul>"))
        assertEquals("one  \ntwo", HtmlToMarkdownNormalizer.normalize("<p>one<br>\ntwo</p>"))
        assertEquals("one\n\ntwo", HtmlToMarkdownNormalizer.normalize("<p>one<br>\n\ntwo</p>"))
    }

    @Test
    fun `preserves indentation in pre-code-javadoc blocks, multi-code pre blocks, and literal spaces`() {
        val preCodeJavadoc = "<pre><code>{@code\n    def a = 1\n    def b = 2\n}</code></pre>"
        assertEquals(
            "```\n    def a = 1\n    def b = 2\n```",
            HtmlToMarkdownNormalizer.normalize(preCodeJavadoc),
        )

        val twoMultilineCodeBlocks = """
            <pre>
            {@code
                def a = 1
                def b = 2
            }
            {@code
                def c = 3
                def d = 4
            }
            </pre>
        """.trimIndent()
        assertEquals(
            "```\n    def a = 1\n    def b = 2\n    def c = 3\n    def d = 4\n```",
            HtmlToMarkdownNormalizer.normalize(twoMultilineCodeBlocks),
        )

        assertEquals(
            "```\na b\n```",
            HtmlToMarkdownNormalizer.normalize("<pre>a{@literal  }b</pre>"),
        )
        assertEquals(
            "`A & B`",
            HtmlToMarkdownNormalizer.normalize("<code>{@link Foo A &amp; B}</code>"),
        )
        assertEquals(
            "`A & B`",
            HtmlToMarkdownNormalizer.normalize("<code>{@linkplain Foo <i>A</i> &amp; B}</code>"),
        )
        assertEquals(
            "`A &amp; B`",
            HtmlToMarkdownNormalizer.normalize("<code>{@code A &amp; B}</code>"),
        )
    }

    @Test
    @Timeout(5)
    fun `handles repeated unclosed inline Javadoc openers in linear time`() {
        val repeated = "{@".repeat(10_000)
        assertEquals(
            "```\n$repeated\n```",
            HtmlToMarkdownNormalizer.normalize("<pre>$repeated</pre>"),
        )
        assertEquals(
            "```\n$repeated}\n```",
            HtmlToMarkdownNormalizer.normalize("<pre>$repeated}</pre>"),
        )
    }
}
