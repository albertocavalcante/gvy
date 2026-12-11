// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.gradle

import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

private const val DEFAULT_STATE_TIMEOUT_MILLIS = 5_000L

/**
 * Waits for [state]. A terminal state is published only after the completion or failure callback returns, so a test
 * released from inside that callback must wait for the state instead of reading it at once.
 */
internal suspend fun DependencyManager.awaitState(
    state: DependencyManager.State,
    timeoutMillis: Long = DEFAULT_STATE_TIMEOUT_MILLIS,
) {
    withTimeout(timeoutMillis) {
        while (getState() != state) yield()
    }
}
