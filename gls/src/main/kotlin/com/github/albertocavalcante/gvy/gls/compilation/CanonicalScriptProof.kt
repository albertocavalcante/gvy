// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.nativeapi.ParseRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Bound outstanding filesystem observations, including any still in a blocking system call after
 * the caller leaves. Keep the optional proof budget separate from interactive source selection.
 */
internal class WorkspaceReadBudget(private val timeoutMillis: Long = 1_000L, permits: Int = 2) {
    private val slots = Semaphore(permits)
    private val executor = Dispatchers.IO.asExecutor()

    fun <T> read(checkCancelled: () -> Unit, observe: (() -> Unit) -> T): T? {
        checkCancelled()
        if (!slots.tryAcquire()) return null
        val abandoned = OnceFlag()
        val released = OnceFlag()
        fun releaseSlotOnce() {
            if (released.trySet()) slots.release()
        }
        val work = FutureTask {
            observe {
                if (abandoned.isSet) throw CancellationException("Workspace read expired")
            }
        }
        try {
            executor.execute {
                try {
                    work.run()
                } finally {
                    releaseSlotOnce()
                }
            }
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            releaseSlotOnce()
            throw failure
        }
        return try {
            await(work, checkCancelled)
        } finally {
            abandoned.set()
            if (!work.isDone) {
                work.cancel(true)
            }
        }
    }

    private fun <T> await(work: FutureTask<T>, checkCancelled: () -> Unit): T? {
        repeat(POLLS) {
            checkCancelled()
            try {
                return work.get(timeoutMillis / POLLS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Recheck caller cancellation even if the filesystem cannot interrupt a read.
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
        }
        return null
    }

    private companion object {
        const val POLLS = 20
    }
}

private val proofReader = WorkspaceReadBudget()

/** Closed-source digests from selection and source-root artifacts observed before the semantic compile. */
internal class ScriptSelectionInputs private constructor(
    private val roots: List<Path>,
    private val classpath: List<Path>,
    private val closedDigests: Map<Path, String>,
    private val observed: Set<Path>,
    private val rootArtifacts: Map<Path, String>,
) {
    /** An unknown path, changed input, link or over-budget tree makes reuse unavailable. */
    fun isCurrent(checkCancelled: () -> Unit): Boolean = proofReader.read(checkCancelled, ::verify) == true

    private fun verify(checkCancelled: () -> Unit): Boolean = try {
        inventory(roots, classpath, observed, checkCancelled) == rootArtifacts && closedSourcesCurrent(checkCancelled)
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun closedSourcesCurrent(checkCancelled: () -> Unit): Boolean {
        var remaining = MAX_VERIFY_CHARS
        return closedDigests.all { (path, expected) ->
            checkCancelled()
            val text = readWithin(path, remaining, checkCancelled)
            if (text == null) {
                false
            } else {
                remaining -= text.length
                remaining >= 0 && contentHash(text) == expected
            }
        }
    }

    companion object {
        private const val MAX_INVENTORY_PATHS = 16_384
        private const val MAX_VERIFY_CHARS = 2_000_000L
        private const val MAX_ARTIFACT_BYTES = 16_000_000L
        private const val BUFFER_SIZE = 8192

        /** Runs after selection but before the worker: unsupported or changing inputs disable reuse. */
        fun capture(
            request: ParseRequest,
            closedDigests: Map<Path, String>,
            observedPaths: Set<Path>,
            checkCancelled: () -> Unit,
        ): ScriptSelectionInputs? = proofReader.read(checkCancelled) { check ->
            observe(request, closedDigests, observedPaths, check)
        }

        private fun observe(
            request: ParseRequest,
            closedDigests: Map<Path, String>,
            observedPaths: Set<Path>,
            checkCancelled: () -> Unit,
        ): ScriptSelectionInputs? {
            return try {
                val observed = observedPaths.mapTo(HashSet()) { it.toAbsolutePath().normalize() }
                val roots = request.sourceRoots.toList()
                val classpath = request.classpath.toList()
                val artifacts = inventory(roots, classpath, observed, checkCancelled) ?: return null
                ScriptSelectionInputs(roots, classpath, closedDigests, observed, artifacts)
                    .takeIf { it.closedSourcesCurrent(checkCancelled) }
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }

        private fun inventory(
            roots: List<Path>,
            classpath: List<Path>,
            observed: Set<Path>,
            checkCancelled: () -> Unit,
        ): Map<Path, String>? {
            val visitor = RootInventory(observed, checkCancelled)
            for (root in roots) {
                checkCancelled()
                if (!visitor.complete || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return null
                Files.walkFileTree(root, visitor)
            }
            // Jenkins touches immutable stub directories for eviction. Compare their contents, not the timestamp.
            visitor.includeAllFiles = true
            for (entry in classpath) {
                checkCancelled()
                if (!visitor.complete) return null
                Files.walkFileTree(entry, visitor)
            }
            return visitor.artifacts.takeIf { visitor.complete }
        }

        private class RootInventory(private val observed: Set<Path>, private val checkCancelled: () -> Unit) :
            SimpleFileVisitor<Path>() {
            var includeAllFiles = false
            var complete = true
                private set
            val artifacts = LinkedHashMap<Path, String>()
            private var visited = 0
            private var bytes = 0L

            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult = visit()

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (visit() == FileVisitResult.TERMINATE) return FileVisitResult.TERMINATE
                val path = file.toAbsolutePath().normalize()
                val name = file.fileName.toString().lowercase(Locale.ROOT)
                val unknownSource = !includeAllFiles && name.endsWith(".groovy") && path !in observed
                if (!attrs.isRegularFile || unknownSource) {
                    complete = false
                    return FileVisitResult.TERMINATE
                }
                if (includeAllFiles || name.endsWith(".java") || name.endsWith(".class")) {
                    artifacts[path] = digestFile(file, attrs) ?: return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = throw exc

            private fun visit(): FileVisitResult {
                checkCancelled()
                if (++visited <= MAX_INVENTORY_PATHS) return FileVisitResult.CONTINUE
                complete = false
                return FileVisitResult.TERMINATE
            }

            private fun digestFile(path: Path, attrs: BasicFileAttributes): String? {
                checkCancelled()
                if (attrs.size() > MAX_ARTIFACT_BYTES - bytes) {
                    complete = false
                    return null
                }
                if (!sameRegularFile(path, attrs)) throw IOException("Changed script input")
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(BUFFER_SIZE)
                Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                    while (true) {
                        checkCancelled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        if (bytes > MAX_ARTIFACT_BYTES) {
                            complete = false
                            return null
                        }
                        digest.update(buffer, 0, count)
                    }
                }
                if (!sameRegularFile(path, attrs)) throw IOException("Changed script input")
                return HexFormat.of().formatHex(digest.digest())
            }
        }
    }
}

/** Revalidates the same selection, original capture and observed dependency artifacts before any reuse. */
internal class CanonicalScriptProof(
    private val capture: CapturedCompilation,
    private val inputs: ScriptSelectionInputs,
) {
    fun isCurrent(checkCancelled: () -> Unit): Boolean =
        capture.isCurrent() && inputs.isCurrent(checkCancelled) && capture.isCurrent()

    fun canServe(request: CapturedCompilation, checkCancelled: () -> Unit): Boolean =
        request.canShare(capture) && isCurrent(checkCancelled) && request.isCurrent()
}
