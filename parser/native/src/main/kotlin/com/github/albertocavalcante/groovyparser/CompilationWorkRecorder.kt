// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.CompilationWork

internal enum class AttemptReason { INITIAL, STUB, EXCLUSION, CONVERSION, OVERFLOW }

/** Per-invocation counters, shared by all recursive attempts and their parser plugins. */
internal class CompilationWorkRecorder {
    private var attempts = 0L
    private var astStarted = 0L
    private var astCompleted = 0L
    private var stubRetries = 0L
    private var exclusionRetries = 0L
    private var conversionRetries = 0L
    private var overflowRetries = 0L

    @Synchronized
    fun started() {
        astStarted++
    }

    @Synchronized
    fun completed() {
        astCompleted++
    }

    @Synchronized
    fun attempt(reason: AttemptReason) {
        attempts++
        when (reason) {
            AttemptReason.INITIAL -> Unit
            AttemptReason.STUB -> stubRetries++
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
        stubRetries = stubRetries,
        exclusionRetries = exclusionRetries,
        conversionRetries = conversionRetries,
        overflowRetries = overflowRetries,
    )
}
