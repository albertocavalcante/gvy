// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.progress

import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressCreateParams
import org.eclipse.lsp4j.WorkDoneProgressEnd
import org.eclipse.lsp4j.WorkDoneProgressReport
import org.eclipse.lsp4j.jsonrpc.JsonRpcException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageClient
import java.util.UUID

/**
 * Handles LSP progress reporting to show dependency resolution progress to users.
 * Creates and sends work-done progress only when the client declared support at initialization.
 *
 * Not thread-safe: its state is a plain field, so calls must not overlap and each must happen before the next, as on
 * one coroutine or in callbacks a lock serializes. An update or end before the begin is dropped, so begin before
 * starting the work that reports.
 */
class ProgressReporter(private val client: LanguageClient?, internal val supportsWorkDoneProgress: Boolean) {
    private val logger = KotlinLogging.logger {}
    private val progressToken = "groovy-lsp-deps-${UUID.randomUUID()}"
    private var isActive = false

    /**
     * Starts a new progress notification for dependency resolution.
     *
     * @param title The title to display in the progress UI
     * @param initialMessage Optional initial progress message
     */
    // Generic exception handling removed
    fun startDependencyResolution(
        title: String = "Resolving Gradle dependencies",
        initialMessage: String = "Initializing...",
    ) {
        if (client == null || !supportsWorkDoneProgress) {
            logger.debug { "Work-done progress is unavailable for this client" }
            return
        }

        try {
            // Create progress token
            client.createProgress(
                WorkDoneProgressCreateParams().apply {
                    token = Either.forLeft(progressToken)
                },
            )

            // Begin progress
            client.notifyProgress(
                ProgressParams().apply {
                    token = Either.forLeft(progressToken)
                    value = Either.forLeft(
                        WorkDoneProgressBegin().apply {
                            this.title = title
                            this.message = initialMessage
                            this.percentage = 0
                            this.cancellable = false // Dependencies can't be cancelled safely
                        },
                    )
                },
            )

            isActive = true
            logger.debug { "Started progress reporting: $title" }
        } catch (e: JsonRpcException) {
            logger.warn { "JSON-RPC error starting progress reporting: ${e.message}" }
        } catch (e: IllegalStateException) {
            logger.warn { "Illegal state while starting progress reporting: ${e.message}" }
        }
    }

    /**
     * Updates the progress with a new message and optional percentage.
     *
     * @param message The progress message to display
     * @param percentage Optional completion percentage (0-100)
     */
    // Generic exception handling removed
    fun updateProgress(message: String, percentage: Int? = null) {
        if (client == null || !isActive) {
            logger.debug { "Progress update skipped - client unavailable or not active: $message" }
            return
        }

        try {
            client.notifyProgress(
                ProgressParams().apply {
                    token = Either.forLeft(progressToken)
                    value = Either.forLeft(
                        WorkDoneProgressReport().apply {
                            this.message = message
                            this.percentage = percentage
                        },
                    )
                },
            )

            logger.debug { "Updated progress: $message ${percentage?.let { "($it%)" } ?: ""}" }
        } catch (e: JsonRpcException) {
            logger.warn { "JSON-RPC error updating progress: ${e.message}" }
        } catch (e: IllegalStateException) {
            logger.warn { "Illegal state while updating progress: ${e.message}" }
        }
    }

    /**
     * Completes the progress notification with a final message.
     *
     * @param message The completion message to display
     */
    // Generic exception handling removed
    fun complete(message: String) {
        if (client == null || !isActive) {
            logger.debug { "Progress completion skipped - client unavailable or not active: $message" }
            return
        }

        try {
            client.notifyProgress(
                ProgressParams().apply {
                    token = Either.forLeft(progressToken)
                    value = Either.forLeft(
                        WorkDoneProgressEnd().apply {
                            this.message = message
                        },
                    )
                },
            )

            isActive = false
            logger.debug { "Completed progress: $message" }
        } catch (e: JsonRpcException) {
            logger.warn { "JSON-RPC error completing progress: ${e.message}" }
        } catch (e: IllegalStateException) {
            logger.warn { "Illegal state while completing progress: ${e.message}" }
        }
    }

    /**
     * Completes progress reporting due to an error.
     *
     * @param errorMessage The error message to display
     */
    fun completeWithError(errorMessage: String) {
        complete("⚠️ $errorMessage")
    }

    /**
     * Checks if progress reporting is currently active.
     */
    fun isActive(): Boolean = isActive

    /**
     * Cancels/ends progress reporting if active.
     */
    fun cancel() {
        if (isActive) {
            complete("Cancelled")
        }
    }
}
