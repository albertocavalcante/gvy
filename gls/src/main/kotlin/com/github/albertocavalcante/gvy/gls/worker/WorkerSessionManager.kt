// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.worker

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import java.util.concurrent.ConcurrentHashMap

interface WorkerSession {
    fun parse(request: ParseRequest): ParseResult
}

class InProcessWorkerSession(private val parser: GroovyParserFacade) : WorkerSession {
    override fun parse(request: ParseRequest): ParseResult = parser.parse(request)
}

class WorkerSessionManager(
    defaultSession: WorkerSession,
    private val sessionFactory: (WorkerDescriptor) -> WorkerSession,
) {
    /** The Groovy version, the worker chosen for it (null: none) and the worker's session, replaced as one value. */
    private class Selection(val version: GroovyVersionInfo?, val worker: WorkerDescriptor?, val session: WorkerSession)

    private var dispatches = 0L
    private var workspaceEntries = 0L
    private var openEntries = 0L

    @Synchronized
    private fun recordDispatch(request: ParseRequest) {
        dispatches++
        workspaceEntries += request.workspaceSources.size
        openEntries += request.openSources.size
    }

    private fun counted(session: WorkerSession): WorkerSession = object : WorkerSession {
        override fun parse(request: ParseRequest): ParseResult {
            recordDispatch(request)
            return session.parse(request)
        }
    }

    private val defaultSession = counted(defaultSession)
    private val sessions = ConcurrentHashMap<String, WorkerSession>()
    private val selection = SharedValue(Selection(null, null, this.defaultSession))

    /** The selected Groovy version, or null before any was selected. */
    val selectedVersion: GroovyVersionInfo? get() = selection.value.version

    /** The selected worker, or null when the default session parses. */
    val selectedWorker: WorkerDescriptor? get() = selection.value.worker

    /**
     * Selects [version] and [worker] (null: the default session) together, and returns whether that changed the
     * selected worker in a way that can change a parse result: not between no worker and the built-in one, which
     * would otherwise drop every compiled file and index for nothing.
     *
     * The version, the worker and its session are published as one value, so a reader never sees one call's version
     * or worker with another call's. Racing calls each publish a whole selection and the last one stays; each reports
     * a change against the selection it replaced.
     */
    fun select(version: GroovyVersionInfo?, worker: WorkerDescriptor?): Boolean {
        // Built before the swap. Two first uses of one id racing may each build a session: getOrPut keeps the one
        // stored first, both callers use it, and the other is discarded unused.
        val session = worker?.let { selected -> sessions.getOrPut(selected.id) { counted(sessionFactory(selected)) } }
            ?: defaultSession
        val previous = selection.exchange(Selection(version, worker, session)).worker
        return previous != worker && !(previous.parsesWithLoadedCompiler() && worker.parsesWithLoadedCompiler())
    }

    /** Cumulative session dispatches, not internal compiler attempts or completed source trees. */
    @Synchronized
    fun stats(): CompilationStats = CompilationStats(
        parseDispatches = dispatches,
        workspaceSourceEntries = workspaceEntries,
        openSourceEntries = openEntries,
        compilerInternalsCovered = false,
    )

    internal fun current(): WorkerSession = selection.value.session

    fun parse(request: ParseRequest): ParseResult = current().parse(request)
}

/** Fixed, aggregate observations; source identities and compiler-internal work are not recorded. */
data class CompilationStats(
    val parseDispatches: Long,
    val workspaceSourceEntries: Long,
    val openSourceEntries: Long,
    val compilerInternalsCovered: Boolean,
)
