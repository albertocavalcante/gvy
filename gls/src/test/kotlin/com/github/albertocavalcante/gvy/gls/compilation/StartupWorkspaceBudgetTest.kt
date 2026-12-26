// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.config.StartupBudget
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.worker.InProcessWorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class StartupWorkspaceBudgetTest {
    @TempDir
    lateinit var root: Path

    private fun fixture(count: Int, dense: Boolean): Pair<WorkspaceCompiler, AtomicInteger> {
        val src = Files.createDirectories(root.resolve("src"))
        repeat(count) { i ->
            val field = if (dense) "C${(i + 1) % count} next" else "String value"
            Files.writeString(src.resolve("C$i.groovy"), "class C$i { $field }")
        }
        val worker = InProcessWorkerSession(GroovyParserFacade())
        val semanticCalls = AtomicInteger()
        val recording = object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult {
                if (request.compilePhase == Phases.SEMANTIC_ANALYSIS) semanticCalls.incrementAndGet()
                return worker.parse(request)
            }
        }
        val manager = WorkspaceManager()
        manager.initializeWorkspace(root)
        val sessions = WorkerSessionManager(recording) { recording }
        return WorkspaceCompiler(sessions, manager, SemanticIndexer(WorkspaceSymbolIndex(GroovySemanticDB()))) to
            semanticCalls
    }

    @Test
    fun `empty workspace still reports admission`(): Unit = runBlocking {
        val (compiler, _) = fixture(0, dense = false)
        var admitted = false
        assertNotNull(compiler.compileStartup(StartupBudget(500)) { admitted = true })
        kotlin.test.assertTrue(admitted)
    }

    @Test
    fun `dense workspace over the budget submits no semantic jobs`(): Unit = runBlocking {
        val (compiler, calls) = fixture(65, dense = true)
        assertNull(compiler.compileStartup(StartupBudget(500)))
        assertEquals(0, calls.get())
    }

    @Test
    fun `sparse workspace within the budget compiles every source`(): Unit = runBlocking {
        val (compiler, calls) = fixture(65, dense = false)
        val result = assertNotNull(compiler.compileStartup(StartupBudget(500)))
        assertEquals(65, result.compiled.size)
        assertEquals(65, calls.get())
    }

    @Test
    fun `a changed workspace is checked against the file cap again at admission`(): Unit = runBlocking {
        val (compiler, calls) = fixture(6, dense = false)
        assertNull(compiler.compileStartup(StartupBudget(5)))
        assertEquals(0, calls.get())
    }

    @Test
    fun `explicit workspace compile remains available after startup admission is declined`(): Unit = runBlocking {
        val (compiler, calls) = fixture(5, dense = true)
        assertNull(compiler.compileStartup(StartupBudget(5, maxEntries = 16L)))
        assertEquals(0, calls.get())
        val explicit = compiler.compileWorkspace()
        assertEquals(5, explicit.compiled.size)
        assertEquals(5, calls.get())
    }
}
