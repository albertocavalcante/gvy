// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceReadBudget
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WorkspaceWatchAndReadBudgetTest {

    @Test
    fun `didChangeWatchedFiles tolerates null changes list without throwing NPE`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val compilationService = GroovyCompilationService()
        val workspaceService = GroovyWorkspaceService(
            compilationService = compilationService,
            symbolIndexer = compilationService.symbolIndexingService,
            coroutineScope = scope,
        )
        try {
            val params = Gson().fromJson("""{"changes":null}""", DidChangeWatchedFilesParams::class.java)
            workspaceService.didChangeWatchedFiles(params)
        } finally {
            scope.cancel()
            compilationService.shutdown()
        }
    }

    @Test
    fun `WorkspaceReadBudget cancels timed out work and releases permit`() {
        val budget = WorkspaceReadBudget(timeoutMillis = 100L, permits = 1)
        val interrupted = CountDownLatch(1)

        val result = budget.read(checkCancelled = {}) {
            try {
                Thread.sleep(5_000L)
                "never"
            } catch (_: InterruptedException) {
                interrupted.countDown()
                Thread.currentThread().interrupt()
                null
            }
        }

        assertNull(result)
        assertTrue(interrupted.await(2, TimeUnit.SECONDS), "Timed-out WorkspaceReadBudget task must be interrupted")
    }
}
