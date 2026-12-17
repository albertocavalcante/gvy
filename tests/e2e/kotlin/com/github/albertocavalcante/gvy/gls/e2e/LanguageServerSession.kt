// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.testing.api.GroovyLanguageServerProtocol
import com.github.albertocavalcante.gvy.gls.testing.client.HarnessLanguageClient
import org.eclipse.lsp4j.jsonrpc.RemoteEndpoint
import org.eclipse.lsp4j.services.LanguageServer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** An LSP connection and the process, streams and executor exclusively owned by that connection. */
class LanguageServerSession internal constructor(
    val process: Process?,
    val server: LanguageServer,
    val endpoint: RemoteEndpoint,
    val client: HarnessLanguageClient,
    private val resources: SessionResources = SessionResources(),
    private val exitCode: CompletableFuture<Int>? = null,
    private val typedServerProxy: GroovyLanguageServerProtocol? = null,
    private val wireCapture: BoundedWireCapture? = null,
    val runtimeEvidence: RuntimeEvidence? = null,
    private val stderrEvidence: (() -> StderrEvidence)? = null,
    private val privateCleanup: Boolean = false,
    private val listener: Future<*>? = null,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val inputClosed = AtomicBoolean()

    /** Null means no stderr observer was installed, not that zero bytes were observed. */
    fun snapshotStderrEvidence(): StderrEvidence? = stderrEvidence?.invoke()

    /** A bounded immutable observation, independent of SDK decoding. Null means capture was not installed. */
    fun snapshotWireEvidence(): WireEvidenceSnapshot? = wireCapture?.snapshot()

    val groovyServer: GroovyLanguageServerProtocol
        get() = checkNotNull(typedServerProxy) {
            "Typed server proxy not available; use Launcher.Builder with GroovyLanguageServerProtocol"
        }

    /** Process exit can precede the final read. Wait before cleanup cancels the stdio listener. */
    internal fun awaitListener(timeout: Duration) {
        require(!timeout.isNegative && !timeout.isZero) { "Listener timeout must be positive" }
        checkNotNull(listener) { "No stdio listener" }.get(timeout.toNanos(), TimeUnit.NANOSECONDS)
    }

    /** Sends exit and validates its observed outcome, independently of unconditional teardown. */
    fun exit(expectedCode: Int = 0, timeout: Duration = EXIT_TIMEOUT) {
        require(!timeout.isNegative && !timeout.isZero) { "Exit timeout must be positive" }
        val inProcessExit = if (process == null) checkNotNull(exitCode) { "No in-process exit observer" } else null
        server.exit()
        val actualCode = if (process != null) {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw TimeoutException("Language server did not exit within $timeout")
            }
            process.exitValue()
        } else {
            checkNotNull(inProcessExit).get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        }
        if (actualCode != expectedCode) {
            throw AssertionError("Language server exited with code $actualCode (expected $expectedCode)")
        }
    }

    /**
     * Closes the server process's stdin without sending `shutdown` or `exit`, as a client that crashed would.
     * Idempotent. An in-process server has no stdin, so this fails instead of pretending.
     */
    fun closeServerInput() {
        val stdio = checkNotNull(process) { "closeStdin needs a stdio server; an in-process server has no stdin" }
        if (inputClosed.compareAndSet(false, true)) stdio.outputStream.close()
    }

    /**
     * Waits for the server process to exit on its own and returns its exit code. When the process outlives [timeout]
     * this throws an [AssertionError] (not a [TimeoutException]) because a lingering server is a finding about the
     * server, so a scenario can declare it as a known failure. A non-null [expectedCode] must equal the exit code.
     */
    fun awaitProcessExit(timeout: Duration, expectedCode: Int? = null): Int {
        require(!timeout.isNegative && !timeout.isZero) { "Exit timeout must be positive" }
        val stdio = checkNotNull(process) { "awaitExit needs a stdio server; an in-process server has no process" }
        val actualCode = try {
            stdio.onExit().get(timeout.toMillis(), TimeUnit.MILLISECONDS).exitValue()
        } catch (_: TimeoutException) {
            val cause = if (inputClosed.get()) " after stdin closed" else ""
            throw AssertionError("server still alive ${timeout.toMillis()}ms$cause (pid ${pidOf(stdio)})")
        }
        if (expectedCode != null && actualCode != expectedCode) {
            throw AssertionError("Language server exited with code $actualCode (expected $expectedCode)")
        }
        return actualCode
    }

    private fun pidOf(process: Process): String = try {
        process.pid().toString()
    } catch (_: UnsupportedOperationException) {
        "unknown"
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (!privateCleanup) {
            resources.close()
        } else {
            try {
                resources.close()
            } catch (failure: Throwable) {
                rethrowLocalControl(failure)
                throw IllegalStateException("Session cleanup failed")
            }
        }
    }

    private companion object {
        val EXIT_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}
