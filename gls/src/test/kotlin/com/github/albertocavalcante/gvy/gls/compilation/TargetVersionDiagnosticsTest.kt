// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetOrigin
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TargetVersionDiagnosticsTest {
    private val mapper = CompilationResultMapper()
    private val loaded = version("4.0.33")

    private fun version(raw: String) = requireNotNull(GroovyVersion.parse(raw))

    private fun target(raw: String, origin: TargetOrigin = TargetOrigin.DEPENDENCY, jenkins: Boolean = false) =
        TargetGroovyVersion(version(raw), origin, jenkins)

    private fun parse(source: String): ParseResult = GroovyParserFacade().parse(
        ParseRequest(URI.create("file:///w/Jenkinsfile"), source, compilePhase = Phases.CANONICALIZATION),
    )

    private fun map(source: String, target: TargetGroovyVersion?) =
        mapper.map(parse(source), source, target, loaded).diagnostics

    @Test
    fun `a lambda is an error on Groovy 2_4 and nothing on Groovy 4`() {
        val source = "def list = [1]\nlist.each(x -> x)\n"

        val old = map(source, target("2.4.21")).single()
        assertEquals("groovy-version", old.code.left)
        assertEquals("gvy", old.source)
        assertEquals(DiagnosticSeverity.Error, old.severity)
        assertEquals(
            "Groovy 3.0 or later is needed for lambda expressions; this project targets Groovy 2.4.21",
            old.message,
        )
        assertTrue(map(source, target("4.0.33")).isEmpty())
    }

    @Test
    fun `an unknown target reports nothing`() {
        assertTrue(map("def list = [1]\nlist.each(x -> x)\n", null).isEmpty())
    }

    @Test
    fun `a Jenkins target names Jenkins`() {
        val diagnostic = map("[1].each(x -> x)\n", target("2.4.21", TargetOrigin.JENKINS, jenkins = true)).single()

        assertEquals(
            "Groovy 3.0 or later is needed for lambda expressions; Jenkins runs Groovy 2.4.21",
            diagnostic.message,
        )
    }

    @Test
    fun `an override is named in the message`() {
        val diagnostic = map("[1].each(x -> x)\n", target("2.5.0", TargetOrigin.OVERRIDE)).single()

        assertTrue(diagnostic.message.endsWith("this project targets Groovy 2.5.0 (groovy.language.version)"))
    }

    @Test
    fun `a var declaration warns that it is read differently on Groovy 2_4`() {
        val diagnostic = map("var x = 1\n", target("2.4.21")).single()

        assertEquals("groovy-version-meaning", diagnostic.code.left)
        assertEquals(DiagnosticSeverity.Warning, diagnostic.severity)
        assertEquals(
            "On Groovy 2.4.21 this is read differently than on Groovy 3.0 or later " +
                "(local variables declared with var). General rule: 2.x already compiles var x = 1 with var as an " +
                "ordinary type name; the keyword meaning is 3.0.",
            diagnostic.message,
        )
    }

    @Test
    fun `the Jenkins form of the warning does not repeat the version`() {
        val message = map("var x = 1\n", target("2.4.21", TargetOrigin.JENKINS, jenkins = true)).single().message

        assertTrue(message.startsWith("On Groovy 2.4.21, which Jenkins runs, this is read differently"))
        assertEquals(1, Regex("2\\.4\\.21").findAll(message).count())
    }

    @Test
    fun `findings are computed once per parse and target`() {
        val source = "[1].each(x -> x)\n"
        val parsed = parse(source)

        val first = mapper.mapFromCache(parsed, source, target("2.4.21"), loaded)!!.diagnostics.single()
        val second = mapper.mapFromCache(parsed, source, target("2.4.21"), loaded)!!.diagnostics.single()
        val other = mapper.mapFromCache(parsed, source, target("2.5.0"), loaded)!!.diagnostics.single()

        assertTrue(first.range === second.range, "the second mapping reuses the findings")
        assertTrue(other.message.contains("2.5.0"))
    }

    @Test
    fun `the range is zero based and counts UTF-16 units after an emoji`() {
        // The emoji is two UTF-16 units, so the lambda starts at character 15 of line 1, not 14.
        val source = "def s = '😀'; [1].each(x -> x)\n"
        val start = source.indexOf("x ->")

        val range = map(source, target("2.4.21")).single().range

        assertEquals(Position(0, start), range.start)
        assertEquals(Range(Position(0, start), range.end), range)
        assertTrue(range.end.character > start)
    }

    @Test
    fun `a cached result is reported once per mapping, not accumulated`() {
        val source = "[1].each(x -> x)\n"
        val parsed = parse(source)

        val first = mapper.map(parsed, source, target("2.4.21"), loaded)
        val again = mapper.mapFromCache(parsed, source, target("2.4.21"), loaded)

        assertEquals(1, first.diagnostics.size)
        assertEquals(1, assertNotNull(again).diagnostics.size)
    }

    @Test
    fun `a syntax error carries the caveat when the target line differs`() {
        val source = "class A { def f( }\n"

        val plain = map(source, target("4.0.30"))
        val annotated = map(source, target("6.0.2"))

        val syntaxErrors = plain.filter { it.severity == DiagnosticSeverity.Error }
        assertTrue(syntaxErrors.isNotEmpty(), "fixture needs a host syntax error")
        assertEquals(syntaxErrors.size, annotated.size)
        annotated.zip(plain).forEach { (withCaveat, without) ->
            assertEquals(
                without.message + " (gvy parsed this with Groovy 4.0.33; the target is Groovy 6.0.2)",
                withCaveat.message,
            )
            assertEquals(without.range, withCaveat.range)
            assertEquals(without.code, withCaveat.code)
        }
    }

    @Test
    fun `a construct with no recorded change of meaning is not reported`() {
        val source = "class O { class I {} }\ndef o = new O()\ndef i = o.new I()\n"

        assertTrue(map(source, target("2.4.21")).none { it.code?.left?.startsWith("groovy-version") == true })
    }

    @Test
    fun `an unresolved class carries no caveat`() {
        val diagnostics = map("Missing value = null\n", target("6.0.2"))

        assertTrue(diagnostics.any { it.message.contains("unable to resolve class Missing") }, "$diagnostics")
        assertTrue(diagnostics.none { it.message.contains("gvy parsed this") }, "$diagnostics")
    }

    @Test
    fun `a missing class whose name starts with val carries no caveat`() {
        val result = map("Valid value = null\nvalFoo missing = null\n", target("6.0.2"))

        assertTrue(result.any { "unable to resolve class valFoo" in it.message }, result.toString())
        assertTrue(result.none { "gvy parsed this" in it.message }, result.toString())
    }

    @Test
    fun `the val of Groovy 6 carries the caveat although Groovy 4 reads it as a class name`() {
        val diagnostics = map("val x = 1\n", target("6.0.2"))

        assertTrue(diagnostics.any { it.message.contains("gvy parsed this") }, "$diagnostics")
    }

    @Test
    fun `no caveat when the target is unknown`() {
        val source = "class A { def f( }\n"

        assertTrue(map(source, null).none { it.message.contains("gvy parsed this") })
    }
}
