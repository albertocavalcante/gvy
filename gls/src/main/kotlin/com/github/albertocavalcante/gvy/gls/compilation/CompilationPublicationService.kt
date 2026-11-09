package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.services.CompilerDocumentState
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionSnapshot
import java.net.URI

/** Compact identity retained with workspace-wide facts; it never retains source buffers or sessions. */
internal data class PublicationContextKey(
    val sourceHash: String,
    val vectorsHash: String,
    val fingerprint: String,
    val workspaceRevision: Long,
    val workerRevision: Long,
    val documentRevision: Long?,
)

/** Captured before queued work starts; execution never borrows a newer compiler environment. */
internal class CompilationPublication(
    val lease: ArtifactPublicationGuard.Publication,
    val content: String,
    val documents: CompilerDocumentState?,
    val inputs: WorkspaceCompilerInputs,
    val worker: WorkerSessionSnapshot,
    val matchesOrigin: Boolean,
    val requireClosed: Boolean,
    val predecessor: ArtifactPublicationGuard.Publication?,
) : AutoCloseable {
    val contextKey = PublicationContextKey(
        contentHash(content),
        contentHash(buildString {
            for (vector in listOf(inputs.classpath, inputs.sourceRoots, inputs.workspaceSources)) {
                append(vector.size).append(':')
                for (path in vector) {
                    val text = path.toAbsolutePath().toString()
                    append(text.length).append(':').append(text)
                }
            }
        }),
        inputs.fingerprint, inputs.revision, worker.revision, documents?.revision,
    )

    override fun close() = lease.close()

    fun withWorkspaceSources(sources: List<java.nio.file.Path>): CompilationPublication =
        withParserInputs(workspaceSources = sources)

    fun withParserInputs(
        sourceRoots: List<java.nio.file.Path> = inputs.sourceRoots,
        workspaceSources: List<java.nio.file.Path> = inputs.workspaceSources,
    ): CompilationPublication = CompilationPublication(
        lease, content, documents,
        inputs.copy(sourceRoots = sourceRoots.toList(), workspaceSources = workspaceSources.toList()),
        worker, matchesOrigin, requireClosed, predecessor,
    )
}

/**
 * Owns the publication lock order: editor lifecycle, artifact gate, workspace, worker, storage.
 * All strategy callbacks, compiler work and derived-fact preparation happen before this boundary.
 */
class CompilationPublicationService(
    val guard: ArtifactPublicationGuard,
    private val documents: DocumentProvider?,
    private val workspace: WorkspaceManager,
    private val workers: WorkerSessionManager,
) {
    internal class Observation(
        val lease: ArtifactPublicationGuard.Publication,
        val documents: CompilerDocumentState?,
        val predecessor: ArtifactPublicationGuard.Publication?,
    ) : AutoCloseable {
        override fun close() = lease.close()
    }

    internal fun observe(uri: URI, predecessor: Observation? = null): Observation {
        val source = predecessor?.predecessor ?: predecessor?.lease
        val lease = guard.capture(uri, source?.sequence)
        return try {
            Observation(lease, predecessor?.documents ?: documents?.captureCompilerState(uri), source)
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }

    internal fun capture(
        uri: URI,
        content: String,
        origin: DocumentSnapshot? = null,
        bindOrigin: Boolean = false,
    ): CompilationPublication = capture(observe(uri), content, origin, bindOrigin = bindOrigin)

    internal fun capture(
        observation: Observation,
        content: String,
        origin: DocumentSnapshot? = null,
        requireClosed: Boolean = false,
        bindOrigin: Boolean = false,
    ): CompilationPublication {
        val lease = observation.lease
        try {
            val capturedDocuments = observation.documents
            return CompilationPublication(
                lease,
                content,
                capturedDocuments,
                workspace.captureCompilerInputs(lease.uri, content),
                workers.captureSnapshot(),
                !bindOrigin || capturedDocuments?.target === origin,
                requireClosed,
                observation.predecessor,
            )
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }

    internal fun activate(publication: CompilationPublication): Boolean =
        withCurrentInputs(publication) { guard.activate(publication.lease, publication.contextKey) }

    internal fun commit(
        publication: CompilationPublication,
        hasStoredFacts: Boolean = true,
        action: () -> Unit,
    ): Boolean = withCurrentInputs(publication) { guard.commit(publication.lease, hasStoredFacts, action) }

    internal fun select(publication: CompilationPublication, action: () -> Unit): Boolean =
        withCurrentInputs(publication) { action(); true }

    /** Validate a pre-IO observation without starting a new source generation. */
    internal fun isCurrent(observation: Observation): Boolean {
        var current = false
        val check = {
            current = guard.isCurrent(observation.lease) &&
                (observation.predecessor?.let { guard.isCurrentStamp(it) } != false)
        }
        val captured = observation.documents
        if (documents != null && captured != null) documents.withCurrentCompilerState(captured, check) else check()
        return current
    }

    /** Validate stored workspace facts without retaining or resolving full compiler input payloads. */
    internal fun withCurrentReceipt(
        lease: ArtifactPublicationGuard.Publication,
        key: PublicationContextKey,
        action: () -> Unit,
    ): Boolean {
        var accepted = false
        val guarded = {
            guard.transaction {
                if (guard.ownsStoredFacts(lease)) {
                    workspace.withCurrentRevision(key.workspaceRevision) {
                        workers.withCurrentRevision(key.workerRevision) {
                            action()
                            accepted = true
                        }
                    }
                }
            }
            Unit
        }
        val revision = key.documentRevision
        if (documents != null && revision != null) documents.withCurrentRevision(revision, guarded) else guarded()
        return accepted
    }

    private fun withCurrentInputs(publication: CompilationPublication, action: () -> Boolean): Boolean {
        if (!publication.matchesOrigin) return false
        if (publication.requireClosed && publication.documents?.target != null) return false
        var accepted = false
        val guarded = {
            guard.transaction {
                if (publication.predecessor?.let { !guard.isCurrentStamp(it) } == true) return@transaction
                workspace.withCurrent(publication.inputs) {
                    workers.withCurrent(publication.worker) { accepted = action() }
                }
            }
            Unit
        }
        val captured = publication.documents
        if (documents != null && captured != null) {
            // Retaining an observed open origin does not authorize a different requested source.
            if (captured.target != null && captured.target.content != publication.content) return false
            documents.withCurrentCompilerState(captured, guarded)
        } else {
            guarded()
        }
        return accepted
    }
}
