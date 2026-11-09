package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionSnapshot
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import io.mockk.every

/** Adapt legacy unit doubles to immutable captures; real-manager race tests exercise actual epochs. */
internal fun WorkspaceManager.stubCompilerInputCapture() {
    every { captureCompilerInputs(any(), any()) } answers {
        WorkspaceCompilerInputs(
            getConfigurationFingerprint(), getClasspathForFile(firstArg(), secondArg()).toList(),
            getSourceRoots().toList(), getWorkspaceSources().toList(), 0,
        )
    }
    every { isCurrent(any()) } answers {
        firstArg<WorkspaceCompilerInputs>().fingerprint == getConfigurationFingerprint()
    }
    every { withCurrent(any(), any()) } answers {
        isCurrent(firstArg()).also { current -> if (current) secondArg<() -> Unit>().invoke() }
    }
}

/** The captured fake session retains the same parser behavior the unit test configured. */
internal fun WorkerSessionManager.stubWorkerSessionCapture() {
    val capturedSession = object : WorkerSession {
        override fun parse(request: ParseRequest): ParseResult = this@stubWorkerSessionCapture.parse(request)
    }
    val captured = WorkerSessionSnapshot(capturedSession, 0)
    every { captureSnapshot() } returns captured
    every { isCurrent(any()) } answers {
        firstArg<WorkerSessionSnapshot>().let { it.session === capturedSession && it.revision == 0L }
    }
    every { withCurrent(any(), any()) } answers {
        isCurrent(firstArg()).also { current -> if (current) secondArg<() -> Unit>().invoke() }
    }
}
