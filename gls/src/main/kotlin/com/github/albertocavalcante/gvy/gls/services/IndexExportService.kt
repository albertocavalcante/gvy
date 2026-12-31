// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.groovylsp.indexing.IndexFormat
import com.github.albertocavalcante.groovylsp.indexing.IndexWriter
import com.github.albertocavalcante.groovylsp.indexing.SymbolGenerator
import com.github.albertocavalcante.groovylsp.indexing.UnifiedIndexer
import com.github.albertocavalcante.groovylsp.indexing.lsif.LsifWriter
import com.github.albertocavalcante.groovylsp.indexing.scip.ScipWriter
import com.github.albertocavalcante.gvy.build.BuildToolManager
import com.github.albertocavalcante.gvy.common.FileExtensions
import com.github.albertocavalcante.gvy.gls.providers.indexing.ExportIndexParams
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.readText

class IndexExportService(private val buildToolManagerProvider: () -> BuildToolManager?) {
    private val logger = KotlinLogging.logger {}

    fun exportIndex(
        params: ExportIndexParams,
        workspaceRoot: Path,
        confineOutputToWorkspace: Boolean = false,
    ): String {
        val outputPath = resolveOutputPath(params.outputPath, workspaceRoot, confineOutputToWorkspace)
        val traversalRoot = runCatching { workspaceRoot.toRealPath() }.getOrDefault(workspaceRoot)
        logger.info { "Exporting index format=${params.format} to=$outputPath" }

        writeOutputAtomically(outputPath) { outputStream ->
            val writers = createWriters(params.format, outputStream, workspaceRoot)

            val buildToolManager = buildToolManagerProvider()
            val buildTool = buildToolManager?.detectBuildTool(traversalRoot)
            val manager = buildTool?.name?.lowercase() ?: "manual"
            val symbolGenerator = SymbolGenerator(scheme = "scip-groovy", manager = manager)
            val indexer = UnifiedIndexer(writers, symbolGenerator)

            try {
                indexFiles(traversalRoot, indexer)
            } finally {
                closeAllWriters(writers)
            }
        }

        return "Successfully exported ${params.format} index to ${params.outputPath}"
    }

    private fun resolveOutputPath(rawOutputPath: String, workspaceRoot: Path, confineToWorkspace: Boolean): Path {
        require(rawOutputPath.isNotBlank()) { "Output path must not be blank" }
        val parsed = Path.of(rawOutputPath)
        if (!confineToWorkspace) {
            val normalized = parsed.toAbsolutePath().normalize()
            // Preserve existing CLI output symlinks by writing to their resolved target.
            return if (Files.isSymbolicLink(normalized)) {
                runCatching { normalized.toRealPath() }.getOrDefault(normalized)
            } else {
                normalized
            }
        }
        val realRoot = workspaceRoot.toRealPath()
        val candidate = if (parsed.isAbsolute) {
            parsed.normalize()
        } else {
            realRoot.resolve(parsed).normalize()
        }
        val resolvedTarget = resolveTargetViaRealParent(candidate, rawOutputPath)
        require(resolvedTarget.startsWith(realRoot) && resolvedTarget != realRoot) {
            "Index export output path must stay inside workspace root: $rawOutputPath"
        }
        require(!Files.isSymbolicLink(resolvedTarget)) {
            "Index export output path must not be a symbolic link: $rawOutputPath"
        }
        require(!Files.isDirectory(resolvedTarget, LinkOption.NOFOLLOW_LINKS)) {
            "Index export output path must not be a directory: $rawOutputPath"
        }
        return resolvedTarget
    }

    private fun resolveTargetViaRealParent(candidate: Path, rawOutputPath: String): Path {
        val fileName = requireNotNull(candidate.fileName) {
            "Index export output path has no file name: $rawOutputPath"
        }
        val parent = requireNotNull(candidate.parent) {
            "Index export output path has no parent: $rawOutputPath"
        }
        val missingSegments = ArrayDeque<Path>()
        var existing: Path? = parent
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing.fileName?.let(missingSegments::addFirst)
            existing = existing.parent
        }
        val nearestExisting = requireNotNull(existing) {
            "Index export output path parent does not exist: $rawOutputPath"
        }
        var resolved = try {
            nearestExisting.toRealPath()
        } catch (e: IOException) {
            throw IllegalArgumentException("Index export output path parent cannot be resolved: $rawOutputPath", e)
        }
        for (segment in missingSegments) {
            resolved = resolved.resolve(segment)
        }
        return resolved.resolve(fileName).normalize()
    }

    private fun writeOutputAtomically(target: Path, write: (OutputStream) -> Unit) {
        val parent = target.toAbsolutePath().parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        val tempFile = if (parent != null) {
            Files.createTempFile(parent, ".gvy-index-", ".tmp")
        } else {
            Files.createTempFile(".gvy-index-", ".tmp")
        }
        runCatching {
            Files.newOutputStream(tempFile).use(write)
            try {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING)
            }
            Unit
        }.onFailure {
            runCatching { Files.deleteIfExists(tempFile) }.let {}
        }.getOrThrow()
    }

    internal fun closeAllWriters(writers: List<IndexWriter>) {
        var firstFailure: Throwable? = null
        for (writer in writers) {
            runCatching { writer.close() }
                .onFailure { failure ->
                    if (firstFailure == null) {
                        firstFailure = failure
                    } else {
                        firstFailure.addSuppressed(failure)
                    }
                }
        }
        firstFailure?.let { throw it }
    }

    private fun createWriters(format: IndexFormat, outputStream: OutputStream, root: Path): List<IndexWriter> =
        runCatching {
            when (format) {
                IndexFormat.SCIP -> listOf(ScipWriter(outputStream, root.toString()))
                IndexFormat.LSIF -> listOf(LsifWriter(outputStream, root.toString()))
            }
        }
            .onFailure { throwable ->
                rethrowIfCancellationOrError(throwable)
                runCatching { outputStream.close() }.let {}
                throw throwable
            }
            .getOrThrow()

    private fun indexFiles(root: Path, indexer: UnifiedIndexer) {
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                    if (dir != root && isExcludedDirectory(root, dir)) {
                        FileVisitResult.SKIP_SUBTREE
                    } else {
                        FileVisitResult.CONTINUE
                    }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isDirectory &&
                        (file.extension in FileExtensions.EXTENSIONS || file.name in FileExtensions.FILENAMES)
                    ) {
                        indexFile(root, file, indexer)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (file == root) throw exc
                    logger.warn(exc) { "Skipping unreadable path $file" }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun indexFile(root: Path, path: Path, indexer: UnifiedIndexer) {
        runCatching {
            val relativePath = root.relativize(path).toString()
            val content = path.readText()
            indexer.indexDocument(relativePath, content)
        }
            .onFailure { throwable ->
                rethrowIfCancellationOrError(throwable)
                // Keep indexing other files; log for debugging.
                logger.warn(throwable) { "Failed to index file $path" }
            }
    }

    private companion object {
        /** Build output directory names; only excluded where they are real build outputs (see below). */
        val BUILD_OUTPUT_DIRECTORIES = setOf("build", "out", "target", "node_modules")

        /** Source layout segments under which a directory named build/out/target is a package, not an output. */
        val SOURCE_SEGMENTS = setOf("src", "vars")

        val BUILD_FILES =
            listOf("build.gradle", "build.gradle.kts", "pom.xml", "settings.gradle", "settings.gradle.kts")

        /**
         * Hidden directories (.git, .gradle, .idea, .jenkins-stubs, ...) are skipped at any depth. Build output
         * names are skipped only as a direct child of the workspace root or of a project directory (one holding a
         * build file), and never under src/ or vars/, where they are legitimate package names.
         */
        fun isExcludedDirectory(root: Path, dir: Path): Boolean {
            val name = dir.name
            return name.startsWith(".") || (name in BUILD_OUTPUT_DIRECTORIES && isBuildOutput(root, dir))
        }

        private fun isBuildOutput(root: Path, dir: Path): Boolean {
            val parent = dir.parent ?: return false
            val underSources = root.relativize(parent).any { it.toString() in SOURCE_SEGMENTS }
            return !underSources && (parent == root || BUILD_FILES.any { Files.exists(parent.resolve(it)) })
        }
    }
}
