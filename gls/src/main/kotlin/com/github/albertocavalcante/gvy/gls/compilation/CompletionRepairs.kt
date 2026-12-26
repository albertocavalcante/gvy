// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import java.io.Closeable
import java.net.URI
import java.nio.file.Path

/** The reservation remains responsible for the loader until the result reaches this waiter. */
internal suspend fun <T : Any> PendingDelivery.deliverIfCurrent(current: () -> Boolean, receive: suspend () -> T?): T? {
    var delivered = false
    try {
        val value = receive()?.takeIf { current() }
        currentCoroutineContext().ensureActive()
        delivered = value != null
        return value
    } finally {
        // On success the caller takes over this reservation until its query finishes.
        if (!delivered) leave(false)
    }
}

internal class CompletionRepair(
    val capture: CapturedCompilation,
    val source: SnapshotSource,
    val line: Int,
    val character: Int,
) {
    val queryLock = Mutex()

    fun isCurrent(): Boolean = source.workerCurrent() && capture.isCurrent()

    fun matches(other: CompletionRepair): Boolean = line == other.line && character == other.character &&
        source.workerCurrent() && other.source.workerCurrent() && capture.canShare(other.capture)
}

internal class RepairOutcome(val result: ParseResult?)

/** Detached choice inputs: no rejected parse result or loader is retained. */
@Suppress("LongParameterList") // The original request and each attempted producer jointly define the choice.
internal class CompletionSelection(
    private val source: SnapshotSource,
    private val content: String,
    private val line: Int,
    private val character: Int,
    private val mode: ParseMode,
    private val proofs: List<() -> Boolean>,
) {
    fun matches(other: SnapshotSource, text: String, line: Int, character: Int, mode: ParseMode): Boolean =
        content == text && this.line == line && this.character == character && this.mode == mode &&
            source.matches(other) && source.workerCurrent() && other.workerCurrent() &&
            other.isCurrent() && proofs.all { it() }

    fun isCurrent(): Boolean = source.workerCurrent() && source.isCurrent() && proofs.all { it() }
}

/** A delivered repair retains the producer's complete freshness proof through the completion query. */
internal class CompletionRepairResult(
    val result: ParseResult,
    val identity: CompletionRepair,
    val selection: CompletionSelection? = null,
    val isCurrent: () -> Boolean,
) : Closeable {
    private val reservation = SharedValue<PendingDelivery?>(identity.capture.delivery)

    fun borrow(
        request: CompletionRepair,
        selection: CompletionSelection? = null,
        extraCurrent: () -> Boolean = { true },
    ): CompletionRepairResult? {
        val producer = identity
        if (!producer.capture.delivery.retain()) return null
        return CompletionRepairResult(result, producer, selection) {
            request.isCurrent() && producer.isCurrent() && extraCurrent()
        }
    }

    override fun close() {
        reservation.exchange(null)?.leave(false)
    }
}

/** In-flight repairs are shared, but never installed as the document's current parse. */
internal class CompletionRepairs(
    private val dependencies: CompilationOrchestratorDependencies,
    private val selectSources: (URI, WorkspaceModel) -> List<Path>,
) {
    private val cache = dependencies.cacheService

    fun capture(uri: URI, content: String): SnapshotSource? {
        val source = SnapshotSource(dependencies, uri)
        if (source.buffer != null && source.buffer.snapshot.content != content) return null
        return source.takeIf { it.isCurrent() && it.workerCurrent() }
    }

    suspend fun compile(
        source: SnapshotSource,
        content: String,
        line: Int,
        character: Int,
        phase: Int,
    ): CompletionRepairResult? {
        currentCoroutineContext().ensureActive()
        dependencies.waiterScope.coroutineContext.ensureActive()
        val capture = CapturedCompilation(selectSources, source, content, phase, dependencies.modeFor())
        val request = CompletionRepair(capture, source, line, character)
        if (!request.isCurrent()) return null
        return reuse(request) ?: joinRepair(request)
    }

    /** Borrow a previously chosen result without replaying the other copies that led to that choice. */
    fun selected(source: SnapshotSource, content: String, line: Int, character: Int): CompletionRepairResult? {
        val cached = cache.lastRepair.value ?: return null
        val choice = cached.selection ?: return null
        fun current() = choice.matches(source, content, line, character, dependencies.modeFor())
        if (!current()) return null
        val borrowed = cached.borrow(cached.identity, extraCurrent = ::current) ?: return null
        return if (cache.lastRepair.value === cached && current()) {
            borrowed
        } else {
            borrowed.close()
            null
        }
    }

    /** Install only the chosen parse and detached evidence of every attempted copy. */
    @Suppress("LongParameterList") // Preserve the original request and every decision's proof.
    fun rememberSelection(
        source: SnapshotSource,
        content: String,
        line: Int,
        character: Int,
        selected: CompletionRepairResult,
        proofs: List<() -> Boolean>,
    ) {
        val identity = selected.identity
        val choice = CompletionSelection(source, content, line, character, identity.capture.mode, proofs)
        if (!choice.isCurrent() || !selected.isCurrent()) return
        val retained = selected.borrow(identity, selection = choice) ?: return
        var previous: CompletionRepairResult? = null
        var installed = false
        cache.ownership.commit(identity.capture.ticket) {
            if (identity.capture.ticketsCurrent() && dependencies.waiterScope.isActive) {
                previous = cache.lastRepair.exchange(retained)
                installed = true
            }
        }
        previous?.close()
        if (!installed) retained.close()
        if (installed && (!dependencies.waiterScope.isActive || !choice.isCurrent())) {
            cache.lastRepair.update { if (it === retained) null else it }
            retained.close()
        }
    }

    private fun reuse(request: CompletionRepair): CompletionRepairResult? {
        val completed = cache.lastRepair.value ?: return null
        return if (request.matches(completed.identity) && request.isCurrent()) completed.borrow(request) else null
    }

    private suspend fun joinRepair(request: CompletionRepair): CompletionRepairResult? {
        val pending = dependencies.cacheService.repairJobs.register(
            request.source.uri,
            request,
            request.capture.ticket,
            request::matches,
        ) {
            dependencies.waiterScope.async(dependencies.ioDispatcher, start = CoroutineStart.LAZY) { produce(request) }
        }
        val result = pending.identity.capture.delivery.deliverIfCurrent(
            current = { request.isCurrent() && pending.identity.isCurrent() },
        ) {
            if (!pending.identity.isCurrent()) pending.retire()
            pending.deferred.start()
            val outcome = try {
                pending.awaitUnlessRetired()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!dependencies.waiterScope.isActive ||
                    (!pending.retired.isCompleted && pending.identity.isCurrent())
                ) {
                    throw cancelled
                }
                null
            }
            currentCoroutineContext().ensureActive()
            outcome?.result
        } ?: return null
        val producer = pending.identity
        val entry = CompletionRepairResult(result, producer) {
            request.isCurrent() && producer.isCurrent()
        }
        var delivered = false
        try {
            remember(entry)
            currentCoroutineContext().ensureActive()
            delivered = true
            return entry
        } finally {
            if (!delivered) entry.close()
        }
    }

    private fun remember(entry: CompletionRepairResult) {
        var previous: CompletionRepairResult? = null
        val identity = entry.identity
        cache.ownership.commit(identity.capture.ticket) {
            if (identity.capture.ticketsCurrent() && dependencies.waiterScope.isActive) {
                previous = cache.lastRepair.exchange(entry.borrow(identity))
            }
        }
        // Dropping the last reservation may close the loader. Never do that under the ownership fence.
        previous?.close()
        // Shutdown may have cleared the cache between the scope check and the exchange.
        if (!dependencies.waiterScope.isActive) cache.lastRepair.exchange(null)?.close()
        // An edit may also have arrived between delivery and the exchange. Only retire this producer.
        val cached = cache.lastRepair.value ?: return
        if (cached.identity === identity && !identity.source.isCurrent()) {
            cache.lastRepair.update { if (it === cached) null else it }
            cached.close()
        }
    }

    private suspend fun produce(request: CompletionRepair): RepairOutcome {
        if (!request.isCurrent()) return RepairOutcome(null)
        val result = request.capture.parse()
        val loader = result.compilationUnit.classLoader
        var transferred = false
        try {
            currentCoroutineContext().ensureActive()
            if (!request.isCurrent()) return RepairOutcome(null)
            request.capture.delivery.hold(loader)
            transferred = true
            return RepairOutcome(result)
        } finally {
            if (!transferred) loader.close()
        }
    }
}
