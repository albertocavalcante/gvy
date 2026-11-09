package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import kotlinx.coroutines.Deferred
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionSnapshot

/** Inputs that must agree before callers can share a pending compilation. */
internal class CompilationIdentity(
    val content: String,
    val configurationFingerprint: String,
    val document: DocumentSnapshot?,
    val inputs: WorkspaceCompilerInputs? = null,
    val worker: WorkerSessionSnapshot? = null,
    val openSources: Map<java.net.URI, String> = emptyMap(),
    val documentRevision: Long? = null,
) {
    fun matches(other: CompilationIdentity): Boolean = content == other.content &&
        configurationFingerprint == other.configurationFingerprint && document === other.document &&
        inputs == other.inputs && worker?.session === other.worker?.session &&
        worker?.revision == other.worker?.revision && openSources == other.openSources &&
        documentRevision == other.documentRevision

    override fun equals(other: Any?): Boolean = other is CompilationIdentity && matches(other)

    override fun hashCode(): Int = listOf(
        content, configurationFingerprint, System.identityHashCode(document), inputs,
        System.identityHashCode(worker?.session), worker?.revision, openSources, documentRevision,
    ).hashCode()
}

/** A pending job retains its immutable inputs, including an open buffer's reference identity. */
internal class PendingCompilation(
    val identity: CompilationIdentity,
    val deferred: Deferred<CompilationResult>,
    val authority: CompilationPublication? = null,
) {
    // A registered LAZY coroutine is shareable before it becomes active.
    val isPending: Boolean get() = !deferred.isCompleted && !deferred.isCancelled
}
