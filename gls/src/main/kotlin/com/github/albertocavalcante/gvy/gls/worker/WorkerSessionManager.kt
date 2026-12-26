// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.worker

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.nativeapi.CompilationWork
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

    internal val editorCompilations = EditorCompilations()

    private var dispatches = 0L
    private var workspaceEntries = 0L
    private var openEntries = 0L
    private var measuredDispatches = 0L
    private var compilerWork: CompilationWork? = null
    private var workOverflowed = false

    @Synchronized
    private fun recordDispatch(request: ParseRequest) {
        dispatches++
        workspaceEntries += request.workspaceSources.size
        openEntries += request.openSources.size
    }

    /** Record only returned measurements; an exception or an in-flight call remains uncovered. */
    @Synchronized
    private fun recordWork(work: CompilationWork?) {
        if (work == null || !work.isValid()) return
        measuredDispatches++
        if (workOverflowed) return
        try {
            compilerWork = compilerWork?.plus(work) ?: work
        } catch (_: ArithmeticException) {
            compilerWork = null
            workOverflowed = true
        }
    }

    private fun counted(session: WorkerSession): WorkerSession = object : WorkerSession {
        override fun parse(request: ParseRequest): ParseResult {
            recordDispatch(request)
            val result = session.parse(request)
            recordWork(result.compilationWork)
            return result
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

    /** Cumulative dispatches and returned native work; in-flight or unmeasured calls are not covered. */
    @Synchronized
    fun stats(): CompilationStats = CompilationStats(
        parseDispatches = dispatches,
        workspaceSourceEntries = workspaceEntries,
        openSourceEntries = openEntries,
        measuredDispatches = measuredDispatches,
        compilerWork = compilerWork,
        compilerInternalsCovered = dispatches > 0 && measuredDispatches == dispatches && !workOverflowed,
    )

    internal fun current(): WorkerSession = selection.value.session

    fun parse(request: ParseRequest): ParseResult = current().parse(request)
}

/** Fixed, aggregate observations; source identities and compiler error text are never recorded. */
data class CompilationStats(
    val parseDispatches: Long,
    val workspaceSourceEntries: Long,
    val openSourceEntries: Long,
    val compilerInternalsCovered: Boolean,
    val measuredDispatches: Long = 0,
    val compilerWork: CompilationWork? = null,
)

/** An overflow makes the aggregate unknown instead of publishing a wrapped count. */
private operator fun CompilationWork.plus(other: CompilationWork) = CompilationWork(
    compilerAttempts = Math.addExact(compilerAttempts, other.compilerAttempts),
    astBuildsStarted = Math.addExact(astBuildsStarted, other.astBuildsStarted),
    astBuildsCompleted = Math.addExact(astBuildsCompleted, other.astBuildsCompleted),
    stubRetries = Math.addExact(stubRetries, other.stubRetries),
    exclusionRetries = Math.addExact(exclusionRetries, other.exclusionRetries),
    conversionRetries = Math.addExact(conversionRetries, other.conversionRetries),
    overflowRetries = Math.addExact(overflowRetries, other.overflowRetries),
)

/** A malformed worker measurement cannot establish either totals or coverage. */
private fun CompilationWork.isValid(): Boolean = compilerAttempts >= 0 && astBuildsCompleted in 0..astBuildsStarted &&
    (compilerAttempts > 0 || astBuildsStarted == 0L) && retriesMatchAttempts()

private fun CompilationWork.retriesMatchAttempts(): Boolean {
    // Each attempt after the first has exactly one cause. Subtract so a malformed sum cannot wrap.
    var remaining = if (compilerAttempts == 0L) 0L else compilerAttempts - 1
    for (count in longArrayOf(stubRetries, exclusionRetries, conversionRetries, overflowRetries)) {
        if (count !in 0..remaining) return false
        remaining -= count
    }
    return remaining == 0L
}
