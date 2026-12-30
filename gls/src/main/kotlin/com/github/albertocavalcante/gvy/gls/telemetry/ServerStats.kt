// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.telemetry

import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.gls.BuildInfo
import com.github.albertocavalcante.gvy.gls.gradle.DependencyManager
import com.github.albertocavalcante.gvy.gls.verification.EmbeddedBuildStamp
import com.github.albertocavalcante.gvy.gls.verification.embeddedBuildStamp
import com.github.albertocavalcante.gvy.gls.worker.CompilationStats
import com.github.albertocavalcante.gvy.semantics.db.SemanticDBTotals

/**
 * The `groovy/serverStats` result. Its values are numbers, booleans, fixed phase and status words, and the build
 * version and commit, which [embeddedBuildStamp] checks against fixed patterns. It never carries a path, a URI, a
 * project name or exception text. Optional values are left out of the JSON when they are not known.
 */
data class ServerStats(
    val schemaVersion: Int,
    val build: EmbeddedBuildStamp,
    val startup: StartupStats,
    val compilation: CompilationStats? = null,
    val cache: CacheTelemetryStats? = null,
    val semanticDb: SemanticDbStats? = null,
    val workspace: WorkspaceHealthStats? = null,
    val requests: RequestLatencyStats? = null,
)

data class CacheTelemetryStats(
    val size: Int,
    val maxEntries: Int,
    val hits: Long,
    val misses: Long,
    val evictions: Long,
    val hitRate: Double,
)

data class SemanticDbStats(val documentCount: Int, val symbolCount: Int, val occurrenceCount: Int)

data class WorkspaceHealthStats(
    val openDocumentCount: Int,
    val classpathEntryCount: Int,
    val dependencyResolutionStatus: String,
)

data class RequestLatencyStats(val totalRequests: Long, val slowRequests: Long, val maxDurationMs: Long)

/** Fixed wire vocabulary for [WorkspaceHealthStats.dependencyResolutionStatus]. */
enum class DependencyResolutionCategory(val wireName: String) {
    NOT_STARTED("not_started"),
    IN_PROGRESS("in_progress"),
    COMPLETED("completed"),
    WARNING("warning"),
    FAILED("failed"),
}

internal data class RuntimeTelemetrySnapshot(
    val cache: CacheTelemetryStats? = null,
    val semanticDb: SemanticDbStats? = null,
    val workspace: WorkspaceHealthStats? = null,
    val requests: RequestLatencyStats? = null,
)

data class StartupStats(
    val serverStartJvmUptimeMs: Long?,
    val observedOffsetMs: Long,
    /** Every phase, in [StartupPhase] order. */
    val phases: List<StartupPhaseStats>,
)

data class StartupPhaseStats(
    val name: String,
    val status: String,
    val startOffsetMs: Long?,
    val durationMs: Long?,
)

private const val SCHEMA_VERSION = 1
private const val NANOS_PER_MILLI = 1_000_000L

/** Pure conversion from a recorder snapshot, so every phase state can be tested without running a server. */
internal fun serverStats(
    build: BuildInfo,
    snapshot: StartupSnapshot,
    compilation: CompilationStats? = null,
    telemetry: RuntimeTelemetrySnapshot = RuntimeTelemetrySnapshot(),
): ServerStats = ServerStats(
    schemaVersion = SCHEMA_VERSION,
    build = embeddedBuildStamp(build),
    compilation = compilation,
    cache = telemetry.cache,
    semanticDb = telemetry.semanticDb,
    workspace = telemetry.workspace,
    requests = telemetry.requests,
    startup = StartupStats(
        serverStartJvmUptimeMs = snapshot.serverStartJvmUptimeMs,
        observedOffsetMs = snapshot.observedNanos / NANOS_PER_MILLI,
        phases = StartupPhase.entries.map { phase -> phaseStats(phase, snapshot.phases[phase]) },
    ),
)

internal fun cacheTelemetryStats(raw: Map<String, Any>): CacheTelemetryStats {
    val size = ((raw["cachedResults"] as? Number)?.toInt() ?: 0).coerceAtLeast(0)
    val maxEntries = ((raw["maxEntries"] as? Number)?.toInt() ?: 0).coerceAtLeast(0)
    val hits = ((raw["hits"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
    val misses = ((raw["misses"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
    val evictions = ((raw["evictions"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
    val total = hits + misses
    val hitRate = if (total > 0L) hits.toDouble() / total.toDouble() else 0.0
    return CacheTelemetryStats(
        size = size,
        maxEntries = maxEntries,
        hits = hits,
        misses = misses,
        evictions = evictions,
        hitRate = hitRate,
    )
}

internal fun semanticDbStats(totals: SemanticDBTotals): SemanticDbStats = SemanticDbStats(
    documentCount = totals.documentCount,
    symbolCount = totals.totalSymbols,
    occurrenceCount = totals.totalOccurrences,
)

internal fun dependencyResolutionCategory(publication: DependencyManager.Publication?): DependencyResolutionCategory =
    when (publication?.state) {
        null, DependencyManager.State.NOT_STARTED -> DependencyResolutionCategory.NOT_STARTED
        DependencyManager.State.IN_PROGRESS -> DependencyResolutionCategory.IN_PROGRESS
        DependencyManager.State.COMPLETED -> if (publication.status is ResolutionStatus.Warning) {
            DependencyResolutionCategory.WARNING
        } else {
            DependencyResolutionCategory.COMPLETED
        }
        DependencyManager.State.FAILED -> DependencyResolutionCategory.FAILED
    }

private fun phaseStats(phase: StartupPhase, record: PhaseRecord?): StartupPhaseStats {
    val status = record?.status ?: PhaseStatus.PENDING
    val start = record?.startNanos
    val end = record?.endNanos
    return StartupPhaseStats(
        name = phase.wireName,
        status = status.wireName,
        startOffsetMs = start?.let { it / NANOS_PER_MILLI },
        durationMs = if (start != null && end != null) (end - start) / NANOS_PER_MILLI else null,
    )
}
