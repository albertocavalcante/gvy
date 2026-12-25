// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxCheckResult
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionSource
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetOrigin
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** A version check that fails costs its own findings only, never the parser's result. */
class VersionCheckFailureTest {
    @TempDir
    lateinit var root: Path

    private val version = requireNotNull(GroovyVersion.parse("2.4.21"))
    private val target = TargetGroovyVersion(version, TargetOrigin.DEPENDENCY)
    private val source = "class A { Missing m }\n"

    private fun parsed() = GroovyParserFacade().parse(ParseRequest(URI.create("file:///w/A.groovy"), source))

    private fun failing(failure: Throwable) = CompilationResultMapper { _, _, _ -> throw failure }

    @Test
    fun `a failing check keeps the AST and the parser diagnostics`() {
        val parse = parsed()
        val expected = CompilationResultMapper().map(parse, source).diagnostics
        listOf(IllegalStateException("boom"), StackOverflowError()).forEach { failure ->
            val mapped = failing(failure).map(parse, source, target)
            val cached = failing(failure).mapFromCache(parse, source, target)

            assertNotNull(mapped.ast)
            assertEquals(expected.map { it.code }, mapped.diagnostics.map { it.code })
            assertEquals(expected.size, assertNotNull(cached).diagnostics.size)
        }
    }

    @Test
    fun `cancellation and other fatal errors are let through`() {
        assertFailsWith<CancellationException> { failing(CancellationException("stop")).map(parsed(), source, target) }
        assertFailsWith<InternalError> { failing(InternalError("fatal")).map(parsed(), source, target) }
    }

    @Test
    fun `an open buffer and a file on disk still compile`(): Unit = runBlocking {
        val service = GroovyCompilationService(
            workspaceManager = WorkspaceManager(),
            resultMapper = failing(IllegalStateException("boom")),
        )
        service.workspaceManager.initializeWorkspace(root)
        service.updateGroovySelection(GroovyVersionInfo(version, GroovyVersionSource.OVERRIDE), null)
        val open = root.resolve("A.groovy")
        val closed = Files.writeString(root.resolve("B.groovy"), "class B {}\n")

        assertNotNull(service.compile(open.toUri(), "class A {}\n").ast)
        assertNotNull(service.ensureCompiled(closed.toUri())?.ast)
    }

    @Test
    fun `one parse is checked for readability once per target`() {
        var runs = 0
        val mapper = CompilationResultMapper(
            syntaxCheck = { _, _, _ ->
                runs++
                GroovySyntaxCheckResult.Checked(emptyList())
            },
        )
        // An unresolved class is reported like a syntax error, which is what asks for the check
        val source = "Missing value = null\n"
        val parse = GroovyParserFacade().parse(
            ParseRequest(URI.create("file:///w/Jenkinsfile"), source, compilePhase = Phases.CANONICALIZATION),
        )
        assertEquals(1, parse.diagnostics.size, parse.diagnostics.toString())
        val newer = TargetGroovyVersion(requireNotNull(GroovyVersion.parse("6.0.2")), TargetOrigin.DEPENDENCY)

        repeat(3) {
            mapper.map(parse, source, target)
            mapper.mapFromCache(parse, source, target)
        }
        assertEquals(1, runs)

        repeat(2) { mapper.map(parse, source, newer) }
        assertEquals(2, runs)
    }

    @Test
    fun `a file the parser gave up on is not parsed again for the caveat`() {
        var runs = 0
        val mapper = CompilationResultMapper(
            syntaxCheck = { _, _, _ ->
                runs++
                GroovySyntaxCheckResult.Checked(emptyList())
            },
        )
        val parse = parsed()
        // The source of a syntax error, so that only the outcome can keep the check from running
        val error = ParserDiagnostic(message = "Source nests too deeply", source = "groovy-parser")

        listOf(Fallback.TOO_DEEPLY_NESTED, Fallback.STACK_OVERFLOW).forEach { fallback ->
            val gaveUp = parse.copy(diagnostics = listOf(error), outcome = parse.outcome.copy(fallback = fallback))
            mapper.map(gaveUp, source, target)
        }

        assertEquals(0, runs)
    }

    @Test
    fun `a failing target observer does not cost the compile its result`(): Unit = runBlocking {
        val service = GroovyCompilationService(workspaceManager = WorkspaceManager())
        service.targetObserver = { _, _ -> error("boom") }

        assertNotNull(service.compile(root.resolve("C.groovy").toUri(), "class C {}\n").ast)
    }
}
