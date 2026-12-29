// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Collections
import java.util.HexFormat
import java.util.UUID

/** A fresh observation of a source set, not a promise that its inputs cannot change. */
data class GradleExecutionContext(
    val targetId: URI,
    val buildDirectory: Path,
    val projectDirectory: Path,
    val projectPath: String,
    val sourceSet: String,
    val sourceFiles: Set<Path>,
    val inputFiles: Set<Path>,
    val compileClasspath: List<Path>,
    val runtimeClasspath: List<Path>,
    val outputDirectories: List<Path>,
    val preparationTask: String,
    val complete: Boolean,
    val runtime: GradleExecutionRuntime,
    val generation: String,
    val compilerTask: GradleCompilerTaskEvidence = GradleCompilerTaskEvidence.Unknown,
)

/** Task inputs are observations, not proof of the compiler or JVM that actually executed. */
sealed interface GradleCompilerTaskEvidence {
    data object Unknown : GradleCompilerTaskEvidence
    data object NotApplicable : GradleCompilerTaskEvidence
    class Observed(
        val taskPath: String,
        sourceFiles: Set<Path>,
        classpath: List<Path>,
        artifactStates: List<GradleCompilerArtifactState>,
        val freshness: GradleCompilerFreshness,
        val launcher: GradleCompilerLauncher = GradleCompilerLauncher.Unknown,
    ) : GradleCompilerTaskEvidence {
        val sourceFiles: Set<Path> = Collections.unmodifiableSet(LinkedHashSet(sourceFiles))
        val classpath: List<Path> = Collections.unmodifiableList(ArrayList(classpath))
        val artifactStates: List<GradleCompilerArtifactState> = Collections.unmodifiableList(ArrayList(artifactStates))

        init {
            require(this.classpath.size == this.artifactStates.size)
        }

        override fun equals(other: Any?): Boolean = other is Observed &&
            taskPath == other.taskPath &&
            sourceFiles == other.sourceFiles &&
            classpath == other.classpath &&
            artifactStates == other.artifactStates &&
            freshness == other.freshness &&
            launcher == other.launcher

        override fun hashCode(): Int {
            var result = taskPath.hashCode()
            result = 31 * result + sourceFiles.hashCode()
            result = 31 * result + classpath.hashCode()
            result = 31 * result + artifactStates.hashCode()
            result = 31 * result + freshness.hashCode()
            return 31 * result + launcher.hashCode()
        }
    }
}

/**
 * Metadata is a change hint, not a digest or proof of the bytes loaded by a compiler.
 * File key hashes may collide or be unavailable; their values are only meaningful within the current process.
 */
sealed interface GradleCompilerArtifactState {
    data class Metadata @JvmOverloads constructor(
        val size: Long,
        val lastModifiedMillis: Long,
        val fileKeyHash: Int? = null,
        val creationTime: FileTime? = null,
        val modificationTime: FileTime? = null,
    ) : GradleCompilerArtifactState
    data object NonRegular : GradleCompilerArtifactState
    data object Unavailable : GradleCompilerArtifactState
}

/** Unknown entries force a new generation on each observation; metadata alone does not verify bytes. */
enum class GradleCompilerFreshness { METADATA_ONLY, UNVERIFIABLE }

/** Launcher providers are not realized during observation. */
sealed interface GradleCompilerLauncher {
    data object Unknown : GradleCompilerLauncher
}

sealed interface GradleExecutionRuntime {
    data object Unknown : GradleExecutionRuntime
    data object Conflict : GradleExecutionRuntime
    data class Established(val version: String, val jars: List<Path>) : GradleExecutionRuntime
}

internal object GradleExecutionProjection {
    fun project(model: GradleExecutionModel): List<GradleExecutionContext> {
        require(model.enumerationComplete == true) { "Gradle compiler task enumeration is incomplete" }
        val buildDirectory = path(model.buildDirectory)
        return requireNotNull(model.targets).map { value ->
            val target = requireNotNull(value)
            require(target.state in setOf("COMPLETE", "UNRESOLVED"))
            require(target.executionState in setOf("COMPLETE", "UNRESOLVED"))
            val complete = target.state == "COMPLETE" && target.executionState == "COMPLETE"
            val projectPath = requireNotNull(target.projectPath).also { require(it.startsWith(':')) }
            val projectDirectory = path(target.projectDirectory)
            val sourceSet = requireNotNull(target.sourceSet).also { require(it.isNotBlank()) }
            val sourceFiles = paths(target.sourceFiles).toSet()
            val inputFiles = paths(target.inputFiles).toSet() + sourceFiles
            val compile = if (complete) {
                requireNotNull(target.artifacts).map { path(requireNotNull(it).path) }
            } else {
                emptyList()
            }
            val runtimeClasspath = if (complete) paths(target.runtimeClasspath) else emptyList()
            val outputs = target.outputDirectories?.let(::paths) ?: emptyList()
            val task = requireNotNull(target.preparationTask).also { require(it.startsWith(':')) }
            val runtime = if (complete) {
                GradleExecutionRuntimeInspector.inspect(runtimeClasspath, target.runtimeArtifacts, compile)
            } else {
                GradleExecutionRuntime.Unknown
            }
            val compilerTask = compilerObservation(target)
            val compilerFacts = compilerFacts(compilerTask)
            val components = listOf(buildDirectory.toString(), projectPath, sourceSet)
            val id = URI("gvy-gradle", components.joinToString("") { "${it.length}:$it" }, null)
            val digest = MessageDigest.getInstance("SHA-256")
            updateSection(
                digest,
                "header",
                listOf(id.toString(), projectDirectory.toString(), task, complete.toString()),
            )
            updateSection(digest, "sources", sourceFiles.map(Path::toString).sorted())
            updateSection(digest, "inputs", inputFiles.map(Path::toString).sorted())
            updateSection(digest, "compile", compile.map(Path::toString))
            updateSection(digest, "runtimeClasspath", runtimeClasspath.map(Path::toString))
            updateSection(digest, "outputs", outputs.map(Path::toString))
            updateSection(digest, "runtime", listOf(runtime.toString()))
            updateSection(digest, "compilerFacts", compilerFacts)
            val generation = HexFormat.of().formatHex(digest.digest())
            GradleExecutionContext(
                id, buildDirectory, projectDirectory, projectPath, sourceSet, sourceFiles, inputFiles, compile,
                runtimeClasspath, outputs, task, complete, runtime, generation, compilerTask,
            )
        }.also { contexts -> require(contexts.map { it.targetId }.distinct().size == contexts.size) }
    }

    private fun compilerObservation(target: GradleSourceSetModel): GradleCompilerTaskEvidence =
        when (target.compilerTaskState) {
            "NOT_APPLICABLE" -> GradleCompilerTaskEvidence.NotApplicable
            "OBSERVED" -> {
                val classpath = paths(target.compilerClasspath)
                val states = classpath.map(::compilerArtifactState)
                GradleCompilerTaskEvidence.Observed(
                    requireNotNull(target.compilerTaskPath).also { require(it.startsWith(':')) },
                    paths(target.compilerSourceFiles).toSet(),
                    classpath,
                    states,
                    if (states.all { it is GradleCompilerArtifactState.Metadata }) {
                        GradleCompilerFreshness.METADATA_ONLY
                    } else {
                        GradleCompilerFreshness.UNVERIFIABLE
                    },
                )
            }
            else -> GradleCompilerTaskEvidence.Unknown
        }

    private fun compilerFacts(compilerTask: GradleCompilerTaskEvidence): List<String> = when (compilerTask) {
        is GradleCompilerTaskEvidence.Observed -> listOf(compilerTask.taskPath) +
            compilerTask.sourceFiles.map(Path::toString).sorted() +
            compilerTask.classpath.zip(compilerTask.artifactStates).map { (path, state) -> "$path:$state" } +
            if (compilerTask.freshness == GradleCompilerFreshness.UNVERIFIABLE) {
                listOf(UUID.randomUUID().toString())
            } else {
                emptyList()
            }
        GradleCompilerTaskEvidence.Unknown -> listOf("unknown")
        GradleCompilerTaskEvidence.NotApplicable -> listOf("not-applicable")
    }

    private fun compilerArtifactState(path: Path): GradleCompilerArtifactState = try {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        when {
            !attributes.isRegularFile -> GradleCompilerArtifactState.NonRegular
            !Files.isReadable(path) -> GradleCompilerArtifactState.Unavailable
            else -> GradleCompilerArtifactState.Metadata(
                attributes.size(),
                attributes.lastModifiedTime().toMillis(),
                attributes.fileKey()?.hashCode(),
                attributes.creationTime(),
                attributes.lastModifiedTime(),
            )
        }
    } catch (_: IOException) {
        GradleCompilerArtifactState.Unavailable
    } catch (_: SecurityException) {
        GradleCompilerArtifactState.Unavailable
    }

    private fun updateSection(digest: MessageDigest, section: String, values: List<String>) {
        val header = "$section:${values.size}:".toByteArray(Charsets.UTF_8)
        digest.update(header)
        values.forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update("${bytes.size}:".toByteArray(Charsets.UTF_8))
            digest.update(bytes)
        }
    }

    private fun paths(values: List<String?>?): List<Path> = requireNotNull(values).map(::path)

    private fun path(value: String?): Path = Path.of(requireNotNull(value)).also { require(it.isAbsolute) }
}
