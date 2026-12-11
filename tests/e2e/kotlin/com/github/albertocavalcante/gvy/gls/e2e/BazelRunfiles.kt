// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Utility for resolving paths in both Gradle and Bazel environments.
 *
 * Bazel tests run in a sandbox with runfiles at a specific location indicated
 * by RUNFILES_DIR or TEST_SRCDIR environment variables. Gradle tests run from
 * the project directory with paths resolved relative to the working directory.
 */
object BazelRunfiles {
    private val resolver: RunfilesResolver by lazy {
        RunfilesResolver(
            environment = System.getenv(),
            workingDirectory = Paths.get("").toAbsolutePath(),
            exists = { Files.exists(it) },
        )
    }

    /**
     * Checks if running in a Bazel test environment.
     */
    val isRunningUnderBazel: Boolean
        get() = resolver.isRunningUnderBazel

    /**
     * Resolves a path that works in both Gradle and Bazel environments.
     *
     * @param relativePath Path relative to the workspace root (e.g., "gls/gls_deploy_deploy.jar")
     * @return The candidate path if it exists, or null if not found
     */
    fun resolve(relativePath: String): Path? = resolver.resolve(relativePath)

    /**
     * Resolves a path, throwing if not found.
     *
     * @param relativePath Path relative to the workspace root
     * @param description Human-readable description for error message
     * @return The existing candidate path
     * @throws IllegalStateException if the file doesn't exist
     */
    fun resolveOrThrow(relativePath: String, description: String = relativePath): Path =
        resolver.resolveOrThrow(relativePath, description)

    /** Returns the candidate path without checking existence, preserving subprocess error reporting. */
    fun resolveForSubprocess(relativePath: String): String = resolver.resolveForSubprocess(relativePath)
}

/** Captures lookup configuration separately from the filesystem observation made by each checked lookup. */
internal class RunfilesResolver(
    environment: Map<String, String>,
    private val workingDirectory: Path,
    private val exists: (Path) -> Boolean,
) {
    private val runfilesDir = (environment["RUNFILES_DIR"] ?: environment["TEST_SRCDIR"])?.let { Paths.get(it) }
    private val workspaceName = environment["TEST_WORKSPACE"] ?: "_main"

    val isRunningUnderBazel: Boolean
        get() = runfilesDir != null

    fun resolve(relativePath: String): Path? = candidate(relativePath).takeIf(exists)

    fun resolveOrThrow(relativePath: String, description: String = relativePath): Path {
        val path = candidate(relativePath)
        return path.takeIf(exists) ?: error(
            buildString {
                append("Unable to locate $description at path: $relativePath")
                runfilesDir?.let { directory ->
                    append("\n  Bazel runfiles dir: $directory")
                    append("\n  Workspace name: $workspaceName")
                } ?: append("\n  Working directory: $workingDirectory")
                append("\n  Resolved path: $path")
            },
        )
    }

    fun resolveForSubprocess(relativePath: String): String = candidate(relativePath).toString()

    private fun candidate(relativePath: String): Path = runfilesDir?.resolve(workspaceName)?.resolve(relativePath)
        ?: workingDirectory.resolve(relativePath).toAbsolutePath()
}
