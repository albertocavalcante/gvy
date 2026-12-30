// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.build.ExecutionGate
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import com.github.albertocavalcante.gvy.gls.gradle.DependencyManager
import com.github.albertocavalcante.gvy.gls.gradle.WORKSPACE_NOT_TRUSTED
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType

private const val POLLING_INTERVAL_MS = 100L

/**
 * Whether a dependency wait should poll again. A build-file refresh can publish NOT_STARTED for a moment before its
 * successor attempt publishes IN_PROGRESS, so NOT_STARTED ends the wait only when two polls in a row see it.
 */
private fun keepWaiting(state: DependencyManager.State, previous: DependencyManager.State?): Boolean = when (state) {
    DependencyManager.State.IN_PROGRESS -> true
    DependencyManager.State.NOT_STARTED -> previous != DependencyManager.State.NOT_STARTED
    DependencyManager.State.COMPLETED, DependencyManager.State.FAILED -> false
}

/**
 * Polls [publication] until it is terminal, has stayed NOT_STARTED for two polls, or [timeoutMillis] passed. Returns
 * the terminal status, or null otherwise. [sleep] propagates interruption as [Thread.sleep] does.
 */
internal fun awaitTerminalStatus(
    timeoutMillis: Long,
    publication: () -> DependencyManager.Publication?,
    clock: () -> Long = { System.currentTimeMillis() },
    sleep: (Long) -> Unit = { Thread.sleep(it) },
): ResolutionStatus? {
    val deadline = clock() + timeoutMillis
    var current = publication()
    var previous: DependencyManager.State? = null
    while (current != null && keepWaiting(current.state, previous) && clock() < deadline) {
        sleep(POLLING_INTERVAL_MS)
        previous = current.state
        current = publication()
    }
    // Non-null only for COMPLETED or FAILED.
    return current?.status
}

/** Whether nothing was imported because the session does not trust the workspace; not a failed or partial import. */
internal val WorkspaceResolution.isUntrusted: Boolean
    get() = (status as? ResolutionStatus.Warning)?.code == WORKSPACE_NOT_TRUSTED

/**
 * Wraps [onStatusUpdate] for a session that does not trust the workspace: the final healthy, error-free quiescent
 * update keeps its counts but says why the build was not imported. Progress, warnings (such as a failed indexing run)
 * and real errors pass through unchanged. There are no error details, so a client shows no error popup for this
 * deliberate state.
 */
internal fun untrustedStatus(onStatusUpdate: StatusUpdateCallback): StatusUpdateCallback =
    { health, quiescent, message, indexed, total, errorCode, errorDetails ->
        if (health == Health.Ok && quiescent && errorCode == null) {
            onStatusUpdate(health, true, ExecutionGate.DENIED_MESSAGE, indexed, total, WORKSPACE_NOT_TRUSTED, null)
        } else {
            onStatusUpdate(health, quiescent, message, indexed, total, errorCode, errorDetails)
        }
    }

/** The final progress text: a partial resolution never claims a clean load. */
internal fun dependencyProgressText(resolution: WorkspaceResolution): String {
    val count = resolution.dependencies.size
    return if (resolution.isUntrusted) {
        ExecutionGate.DENIED_MESSAGE
    } else if (resolution.status is ResolutionStatus.Warning) {
        "⚠️ Ready with partial dependencies: $count loaded"
    } else {
        "✅ Ready: $count dependencies loaded"
    }
}

/**
 * The completion message for a usable resolution. A partial resolution ([ResolutionStatus.Warning]) is a
 * warning that carries the build tool's detail about what is missing, never the plain "loaded" notice.
 */
internal fun dependencyLoadNotice(resolution: WorkspaceResolution, toolName: String): MessageParams {
    val count = resolution.dependencies.size
    val status = resolution.status
    return MessageParams().apply {
        if (resolution.isUntrusted) {
            type = MessageType.Info
            message = ExecutionGate.DENIED_MESSAGE
        } else if (status is ResolutionStatus.Warning) {
            type = MessageType.Warning
            message = "Dependencies partially loaded: $count JARs from $toolName. ${status.message}"
        } else {
            type = MessageType.Info
            message = "Dependencies loaded: $count JARs from $toolName"
        }
    }
}
