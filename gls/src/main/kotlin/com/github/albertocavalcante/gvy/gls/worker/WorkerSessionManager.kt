package com.github.albertocavalcante.gvy.gls.worker

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

interface WorkerSession {
    fun parse(request: ParseRequest): ParseResult
}

class InProcessWorkerSession(private val parser: GroovyParserFacade) : WorkerSession {
    override fun parse(request: ParseRequest): ParseResult = parser.parse(request)
}

/** A selected session and its selection lifetime, including switches back to the same session. */
internal data class WorkerSessionSnapshot(val session: WorkerSession, val revision: Long)

class WorkerSessionManager(
    private val defaultSession: WorkerSession,
    private val sessionFactory: (WorkerDescriptor) -> WorkerSession,
) {
    private val sessions = ConcurrentHashMap<String, WorkerSession>()
    private val activeSession = AtomicReference(defaultSession)
    private val selectionLock = Any()
    private var selectionRevision = 0L

    fun select(worker: WorkerDescriptor?) {
        // Session factories can perform IO or reenter the manager. Resolve them before taking the lock.
        val session = if (worker == null) defaultSession else sessions.getOrPut(worker.id) { sessionFactory(worker) }
        synchronized(selectionLock) {
            activeSession.set(session)
            selectionRevision++
        }
    }

    internal fun captureSnapshot(): WorkerSessionSnapshot = synchronized(selectionLock) {
        WorkerSessionSnapshot(activeSession.get(), selectionRevision)
    }

    internal fun isCurrent(snapshot: WorkerSessionSnapshot): Boolean = synchronized(selectionLock) {
        snapshot.revision == selectionRevision && snapshot.session === activeSession.get()
    }

    /** Runs prepared storage mutations after document, artifact and workspace locks; never invokes a parser. */
    internal fun withCurrent(snapshot: WorkerSessionSnapshot, action: () -> Unit): Boolean = synchronized(selectionLock) {
        if (snapshot.revision != selectionRevision || snapshot.session !== activeSession.get()) {
            return@synchronized false
        }
        action()
        true
    }

    /** Revision-only guard for stored receipts; no session or parser is retained by the receipt. */
    internal fun withCurrentRevision(revision: Long, action: () -> Unit): Boolean = synchronized(selectionLock) {
        if (selectionRevision != revision) return@synchronized false
        action()
        true
    }

    fun parse(request: ParseRequest): ParseResult = activeSession.get().parse(request)
}
