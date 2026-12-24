// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest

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
    val compilerTask: GradleCompilerTaskEvidence = GradleCompilerTaskEvidence.Unavailable("NOT_OBSERVED"),
)

/** Task configuration observed at import time; it does not identify a loaded compiler. */
sealed interface GradleCompilerTaskEvidence {
    data class Unavailable(val reason: String) : GradleCompilerTaskEvidence

    data class Observed(
        val taskPath: String,
        val sourceFiles: GradleCompilerFiles,
        val classpath: GradleCompilerFiles,
    ) : GradleCompilerTaskEvidence
}

/** Source files are existing observed inputs, not complete or future membership. */
sealed interface GradleCompilerFiles {
    data class Unavailable(val reason: String) : GradleCompilerFiles
    data class Observed(val paths: List<Path>) : GradleCompilerFiles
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
            val compilerTask = compilerTask(target)
            val components = listOf(buildDirectory.toString(), projectPath, sourceSet)
            val id = URI("gvy-gradle", components.joinToString("") { "${it.length}:$it" }, null)
            val facts = field("identity", listOf(id.toString(), projectDirectory.toString(), task, complete.toString())) +
                field("sourceFiles", sourceFiles.map(Path::toString).sorted()) +
                field("inputFiles", inputFiles.map(Path::toString).sorted()) +
                field("compileClasspath", compile.map(Path::toString)) +
                field("runtimeClasspath", runtimeClasspath.map(Path::toString)) +
                field("outputDirectories", outputs.map(Path::toString)) +
                field("runtime", runtimeFacts(runtime)) + field("compilerTask", compilerFacts(compilerTask))
            val digest = MessageDigest.getInstance("SHA-256")
            facts.forEach { fact ->
                val bytes = fact.toByteArray(Charsets.UTF_8)
                digest.update("${bytes.size}:".toByteArray(Charsets.UTF_8))
                digest.update(bytes)
            }
            val generation = digest.digest().joinToString("") { "%02x".format(it) }
            GradleExecutionContext(
                id, buildDirectory, projectDirectory, projectPath, sourceSet, sourceFiles, inputFiles, compile,
                runtimeClasspath, outputs, task, complete, runtime, generation, compilerTask,
            )
        }.also { contexts -> require(contexts.map { it.targetId }.distinct().size == contexts.size) }
    }

    private fun field(name: String, values: List<String>): List<String> =
        listOf(name, values.size.toString()) + values

    private fun runtimeFacts(runtime: GradleExecutionRuntime): List<String> = when (runtime) {
        GradleExecutionRuntime.Unknown -> listOf("unknown")
        GradleExecutionRuntime.Conflict -> listOf("conflict")
        is GradleExecutionRuntime.Established -> listOf("established", runtime.version) +
            field("jars", runtime.jars.map(Path::toString))
    }

    private fun compilerFacts(compiler: GradleCompilerTaskEvidence): List<String> {
        fun files(value: GradleCompilerFiles): List<String> = when (value) {
            is GradleCompilerFiles.Unavailable -> listOf("unavailable", value.reason)
            is GradleCompilerFiles.Observed -> listOf("observed", value.paths.size.toString()) +
                value.paths.map(Path::toString)
        }
        return when (compiler) {
            is GradleCompilerTaskEvidence.Unavailable -> listOf("unavailable", compiler.reason)
            is GradleCompilerTaskEvidence.Observed -> listOf("observed", compiler.taskPath) +
                files(compiler.sourceFiles) + files(compiler.classpath)
        }
    }

    private fun compilerTask(target: GradleSourceSetModel): GradleCompilerTaskEvidence {
        val state = target.compilerTaskState
        if (state == null || state in setOf("NO_MODELED_GROOVY_TASK", "TASK_LOOKUP_FAILED")) {
            require(target.compilerTaskPath == null && target.compilerSourceState == null &&
                target.compilerSourceFiles == null && target.compilerClasspathState == null &&
                target.compilerClasspath == null)
            return GradleCompilerTaskEvidence.Unavailable(state ?: "NOT_OBSERVED")
        }
        require(state == "OBSERVED")
        val taskPath = requireNotNull(target.compilerTaskPath)
        require(taskPath.startsWith(':'))
        fun files(state: String?, values: List<String?>?): GradleCompilerFiles = when (state) {
            "OBSERVED" -> GradleCompilerFiles.Observed(paths(values))
            "READ_FAILED", "UNSUPPORTED", "UNAVAILABLE" -> {
                require(values == null)
                GradleCompilerFiles.Unavailable(state)
            }
            else -> throw IllegalArgumentException("Unknown compiler file observation state: $state")
        }
        return GradleCompilerTaskEvidence.Observed(
            taskPath,
            files(target.compilerSourceState, target.compilerSourceFiles),
            files(target.compilerClasspathState, target.compilerClasspath),
        )
    }

    private fun paths(values: List<String?>?): List<Path> = requireNotNull(values).map(::path)

    private fun path(value: String?): Path = Path.of(requireNotNull(value)).also { require(it.isAbsolute) }
}
