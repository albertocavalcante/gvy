// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.project

import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import kotlinx.coroutines.Job
import java.net.URI
import java.nio.file.Path

/**
 * Strategy interface for project-type-specific initialization and behavior.
 *
 * Each implementation handles a specific project type (Jenkins, Gradle, Maven, etc.)
 * and provides classpath, source roots, and metadata specific to that project type.
 *
 * Multiple strategies can be active simultaneously (e.g., Jenkins + Gradle in a mixed workspace).
 * Strategies are selected based on [canHandle] returning true for the workspace.
 *
 * @see ProjectStrategyRegistry for strategy management and selection
 * @see JenkinsCapabilities for the Jenkins-specific capability interface
 */
interface ProjectStrategy {
    /** Unique identifier for this strategy (e.g., "jenkins", "gradle", "maven") */
    val id: String

    /** Human-readable name for logging and UI */
    val displayName: String

    /** Priority for strategy selection (higher = checked first). Default is 0. */
    val priority: Int get() = 0

    /**
     * Determines if this strategy can handle the given workspace.
     *
     * @param workspaceRoot The root directory of the workspace
     * @param config Server configuration
     * @return true if this strategy should be active for the workspace
     */
    fun canHandle(workspaceRoot: Path, config: ServerConfiguration): Boolean

    /**
     * Initializes the strategy for the workspace.
     * Called once during workspace initialization after [canHandle] returns true.
     *
     * @param workspaceRoot The root directory of the workspace
     * @param config Server configuration
     * @return A Job for async initialization, or null if initialization is synchronous
     */
    suspend fun initialize(workspaceRoot: Path, config: ServerConfiguration): Job?

    /**
     * Gets additional source roots provided by this strategy.
     * For example, Jenkins shared library source directories.
     *
     * @return List of additional source root paths, empty if none
     */
    fun getSourceRoots(): List<Path> = emptyList()

    /**
     * Gets additional classpath entries for a specific file.
     *
     * @param uri The file URI
     * @param content The file content
     * @param projectDependencies The base project dependencies
     * @return Classpath entries for this file, or null if this strategy doesn't handle this file
     */
    fun getClasspathForFile(uri: URI, content: String, projectDependencies: List<Path>): List<Path>? = null

    /**
     * True when this strategy owns [uri]'s classpath, whatever the content. The workspace selects a
     * strategy classpath (and its cache fingerprint) by this predicate alone, so a strategy whose
     * [getClasspathForFile] returns non-null for a document must return true here for it (#1235).
     */
    fun overridesClasspath(uri: URI): Boolean = false

    /**
     * Packages compiled into [uri] as default star imports (`import <package>.*`), in order. Part of the compile
     * request and its cache key, so it must depend only on the document and configuration, not on its text.
     * Empty (the default) adds nothing.
     *
     * Honoured only together with [overridesClasspath]: the workspace asks the first active strategy that
     * overrides the classpath of [uri], and no other. A strategy that returns imports for a document it does not
     * override has them ignored.
     */
    fun defaultStarImportsFor(uri: URI): List<String> = emptyList()

    /**
     * The classpath and default star imports for [uri] read together, for a document this strategy
     * [overrides][overridesClasspath]. A strategy whose state can change concurrently must override this so both
     * come from one snapshot; the default reads them one after the other.
     */
    fun compileInputsFor(uri: URI, content: String, projectDependencies: List<Path>): StrategyCompileInputs =
        StrategyCompileInputs(getClasspathForFile(uri, content, projectDependencies), defaultStarImportsFor(uri))

    /**
     * Called when configuration changes.
     *
     * @param config The new server configuration
     */
    fun updateConfiguration(config: ServerConfiguration) {}

    /**
     * Called when the workspace is shutting down.
     * Use this to cancel any async jobs and clean up resources.
     */
    fun shutdown() {}
}

/** What a strategy contributes to compiling one document: [classpath] (null: keep the workspace's) and imports. */
data class StrategyCompileInputs(val classpath: List<Path>?, val defaultStarImports: List<String> = emptyList())
