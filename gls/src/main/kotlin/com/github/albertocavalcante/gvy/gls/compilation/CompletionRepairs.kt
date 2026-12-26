// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.concurrent.SharedValue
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

/** A delivered repair retains the producer's complete freshness proof through the completion query. */
internal class CompletionRepairResult(
    val result: ParseResult,
    val identity: CompletionRepair,
    val isCurrent: () -> Boolean,
) : Closeable {
    private val reservation = SharedValue<PendingDelivery?>(identity.capture.delivery)

    fun borrow(request: CompletionRepair): CompletionRepairResult? {
        if (!identity.capture.delivery.retain()) return null
        return CompletionRepairResult(result, identity) { request.isCurrent() && identity.isCurrent() }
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
        val entry = CompletionRepairResult(result, pending.identity) {
            request.isCurrent() && pending.identity.isCurrent()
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
