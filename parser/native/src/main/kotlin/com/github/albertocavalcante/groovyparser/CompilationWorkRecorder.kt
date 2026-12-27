// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.AstBuildOrigins
import com.github.albertocavalcante.nativeapi.CompilationWork
import com.github.albertocavalcante.nativeapi.StubRetryReasons
import org.codehaus.groovy.control.SourceUnit
import java.util.IdentityHashMap

internal enum class AttemptReason {
    INITIAL,
    UNRESOLVED,
    CORRECTION,
    LOCATOR_CAP,
    MIXED,
    EXCLUSION,
    CONVERSION,
    OVERFLOW,
}

internal enum class AstOrigin { REQUESTED, OPEN, WORKSPACE, LOCATED, GENERATED, OTHER }

/** Use object identity. Real editor paths can look like stub names, and Groovy can load additional inputs itself. */
internal fun SourceUnit.recordOrigin(origin: AstOrigin) {
    val factory = configuration.pluginFactory as? AnalysisParserPluginFactory ?: return
    factory.work.register(this, origin)
}

/** Per-invocation counters, shared by all recursive attempts and their parser plugins. */
internal class CompilationWorkRecorder {
    private val origins = IdentityHashMap<SourceUnit, AstOrigin>()
    private val completedByOrigin = LongArray(AstOrigin.entries.size)
    private var attempts = 0L
    private var astStarted = 0L
    private var astCompleted = 0L
    private var unresolved = 0L
    private var correction = 0L
    private var locatorCap = 0L
    private var mixed = 0L
    private var exclusionRetries = 0L
    private var conversionRetries = 0L
    private var overflowRetries = 0L

    @Synchronized
    fun started() {
        astStarted++
    }

    @Synchronized
    fun register(source: SourceUnit, origin: AstOrigin) {
        origins.putIfAbsent(source, origin)
    }

    @Synchronized
    fun completed(source: SourceUnit) {
        val origin = origins[source] ?: AstOrigin.OTHER
        completedByOrigin[origin.ordinal]++
        astCompleted++
    }

    /** Configurations can outlive the attempt. Drop even the sources whose build never completed. */
    inline fun <T> measureAttempt(reason: AttemptReason, compile: () -> T): T {
        attempt(reason)
        return try {
            compile()
        } finally {
            synchronized(this) { origins.clear() }
        }
    }

    @Synchronized
    private fun attempt(reason: AttemptReason) {
        attempts++
        when (reason) {
            AttemptReason.INITIAL -> Unit
            AttemptReason.UNRESOLVED -> unresolved++
            AttemptReason.CORRECTION -> correction++
            AttemptReason.LOCATOR_CAP -> locatorCap++
            AttemptReason.MIXED -> mixed++
            AttemptReason.EXCLUSION -> exclusionRetries++
            AttemptReason.CONVERSION -> conversionRetries++
            AttemptReason.OVERFLOW -> overflowRetries++
        }
    }

    @Synchronized
    fun snapshot() = CompilationWork(
        compilerAttempts = attempts,
        astBuildsStarted = astStarted,
        astBuildsCompleted = astCompleted,
        stubRetries = unresolved + correction + locatorCap + mixed,
        stubReasons = StubRetryReasons(unresolved, correction, locatorCap, mixed),
        exclusionRetries = exclusionRetries,
        conversionRetries = conversionRetries,
        overflowRetries = overflowRetries,
        astOrigins = AstBuildOrigins(
            requested = completedByOrigin[AstOrigin.REQUESTED.ordinal],
            open = completedByOrigin[AstOrigin.OPEN.ordinal],
            workspace = completedByOrigin[AstOrigin.WORKSPACE.ordinal],
            located = completedByOrigin[AstOrigin.LOCATED.ordinal],
            generated = completedByOrigin[AstOrigin.GENERATED.ordinal],
            other = completedByOrigin[AstOrigin.OTHER.ordinal],
        ),
    )
}
