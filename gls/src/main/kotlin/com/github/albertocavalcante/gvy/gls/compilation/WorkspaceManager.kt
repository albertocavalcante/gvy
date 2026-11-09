package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.project.JenkinsCapabilities
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory

/**
 * Manages the workspace environment for the compilation service.
 *
 * Responsibilities include:
 * - Tracking the workspace root directory.
 * - Managing the dependency classpath for compilation.
 * - Indexing and maintaining source root directories.
 * - Collecting and indexing Groovy source files within the workspace.
 *
 * This class serves as a central point for workspace state, allowing other components
 * of the compilation service to query and update workspace-related information.
 */
@Suppress("TooManyFunctions")
class WorkspaceManager(
    private val fingerprintComputer: (dependencies: List<Path>, sourceRoots: List<Path>) -> String =
        ConfigurationFingerprint::compute,
) {
    private val logger = KotlinLogging.logger {}

    private data class WorkspaceState(
        val dependencies: List<Path> = emptyList(),
        val root: Path? = null,
        val sourceRoots: List<Path> = emptyList(),
        val sources: List<Path> = emptyList(),
        val strategies: ProjectStrategyRegistry? = null,
        val revision: Long = 0,
    )

    private val stateLock = Any()

    @Volatile
    private var state = WorkspaceState()

    // Computation may finish after a mutation; its captured revision prevents reuse by newer state.
    private class CachedFingerprint(val version: Long, val value: String)

    @Volatile
    private var cachedFingerprint: CachedFingerprint? = null

    /**
     * Sets the project strategy registry.
     * The registry manages project-type-specific strategies (Jenkins, Gradle, etc.).
     */
    fun setStrategyRegistry(registry: ProjectStrategyRegistry) {
        synchronized(stateLock) {
            state = state.copy(strategies = registry, revision = state.revision + 1)
        }
        logger.info { "Strategy registry set with ${registry.activeStrategies.size} strategies" }
    }

    /**
     * Gets the project strategy registry.
     */
    fun getStrategyRegistry(): ProjectStrategyRegistry? = state.strategies

    /**
     * Gets Jenkins capabilities from the strategy registry.
     * This is the preferred way to access Jenkins-specific functionality.
     *
     * @return JenkinsCapabilities if a Jenkins strategy is active, null otherwise
     */
    fun getJenkinsCapabilities(): JenkinsCapabilities? = state.strategies?.findCapability<JenkinsCapabilities>()

    fun initializeWorkspace(workspaceRoot: Path) {
        logger.info { "Initializing workspace (non-blocking): $workspaceRoot" }
        updateScannedState { previous ->
            val roots = previous.sourceRoots.ifEmpty { discoverSourceRoots(workspaceRoot, previous.strategies) }
            previous.copy(root = workspaceRoot, sourceRoots = roots, sources = discoverWorkspaceSources(roots))
        }
    }

    fun updateDependencies(newDependencies: List<Path>): Boolean {
        val dependencies = newDependencies.toList()
        val changed = synchronized(stateLock) {
            if (sameDependencies(dependencies, state.dependencies)) {
                false
            } else {
                state = state.copy(dependencies = dependencies, revision = state.revision + 1)
                true
            }
        }
        if (changed) logger.info { "Updated dependency classpath with ${dependencies.size} dependencies" }
        return changed
    }

    fun updateWorkspaceModel(
        workspaceRoot: Path,
        dependencies: List<Path>,
        sourceDirectories: List<Path>,
    ): Boolean {
        val requestedDependencies = dependencies.toList()
        val requestedRoots = sourceDirectories.distinct()
        return updateScannedState { previous ->
            val roots = requestedRoots.ifEmpty {
                previous.sourceRoots.ifEmpty { discoverSourceRoots(workspaceRoot, previous.strategies) }
            }
            previous.copy(
                root = workspaceRoot,
                dependencies = requestedDependencies,
                sourceRoots = roots,
                sources = discoverWorkspaceSources(roots),
            )
        }
    }

    /** Builds with IO outside the monitor, then atomically installs one coherent configuration. */
    private fun updateScannedState(build: (WorkspaceState) -> WorkspaceState): Boolean {
        while (true) {
            val previous = state
            val prepared = build(previous)
            val installed = synchronized(stateLock) {
                if (state !== previous) {
                    false
                } else {
                    state = prepared.copy(revision = previous.revision + 1)
                    true
                }
            }
            if (installed) {
                return previous.dependencies != prepared.dependencies ||
                    previous.sourceRoots != prepared.sourceRoots
            }
        }
    }

    private fun sameDependencies(first: List<Path>, second: List<Path>): Boolean =
        first.size == second.size && first.toSet() == second.toSet()

    private fun discoverSourceRoots(rootPath: Path, strategies: ProjectStrategyRegistry?): List<Path> {
        val sourceRoots = linkedSetOf<Path>()

        // Standard Maven/Gradle source directories
        val standardSourceDirs = listOf(
            rootPath.resolve("src/main/groovy"),
            rootPath.resolve("src/main/java"),
            rootPath.resolve("src/main/kotlin"),
            rootPath.resolve("src/test/groovy"),
        )

        val existingStandardDirs = standardSourceDirs.filter { Files.exists(it) && Files.isDirectory(it) }

        if (existingStandardDirs.isNotEmpty()) {
            existingStandardDirs.forEach(sourceRoots::add)
        }

        // Jenkins shared libraries and other layouts often use test/groovy directly.
        val extraSourceDirs = listOf(
            rootPath.resolve("test/groovy"),
        ).filter { Files.exists(it) && Files.isDirectory(it) }

        extraSourceDirs.forEach(sourceRoots::add)

        if (existingStandardDirs.isEmpty()) {
            // Jenkins Shared Library structure: bare src/ directory
            // TODO(#701): Improve heuristics for detecting source roots in Light Mode
            //   See: https://github.com/albertocavalcante/gvy/issues/701
            val bareSrcDir = rootPath.resolve("src")
            if (Files.exists(bareSrcDir) && Files.isDirectory(bareSrcDir)) {
                sourceRoots.add(bareSrcDir)
            }
        }

        // Add source roots from active strategies
        strategies?.activeStrategies?.forEach { strategy ->
            strategy.getSourceRoots().forEach { sourceRoot ->
                if (Files.exists(sourceRoot) && Files.isDirectory(sourceRoot)) {
                    sourceRoots.add(sourceRoot)
                    logger.debug { "Added source root from strategy '${strategy.id}': $sourceRoot" }
                }
            }
        }

        logger.info { "Indexed ${sourceRoots.size} source roots: ${sourceRoots.joinToString { it.toString() }}" }
        return sourceRoots.toList()
    }

    private fun discoverWorkspaceSources(sourceRoots: List<Path>): List<Path> {
        val workspaceSources = sourceRoots.flatMap { sourceRoot ->
            if (!Files.exists(sourceRoot)) return@flatMap emptyList<Path>()
            Files.walk(sourceRoot).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.extension.equals("groovy", ignoreCase = true) }
                    .sorted()
                    .toList()
            }
        }

        logger.info { "Indexed ${workspaceSources.size} Groovy sources from workspace roots" }
        workspaceSources.forEach { logger.info { "Indexed source: $it" } }
        return workspaceSources
    }

    fun getDependencyClasspath(): List<Path> = state.dependencies.toList()
    fun getWorkspaceRoot(): Path? = state.root
    fun getSourceRoots(): List<Path> = state.sourceRoots.toList()
    fun getWorkspaceSources(): List<Path> = state.sources.toList()

    /**
     * Computes a fingerprint of the current workspace configuration.
     * Used for cache coherency - when this changes, cached compilations may be stale.
     * Issue #743: Normalize parse modes and cache authority for cross-file resolution
     */
    fun getConfigurationFingerprint(): String = fingerprint(state)

    private fun fingerprint(captured: WorkspaceState): String {
        cachedFingerprint?.let { if (it.version == captured.revision) return it.value }
        val value = fingerprintComputer(captured.dependencies.toList(), captured.sourceRoots.toList())
        cachedFingerprint = CachedFingerprint(captured.revision, value)
        return value
    }

    // TODO(#117): Propagate in-place strategy selection/configuration changes into the workspace revision.
    //   See: https://github.com/albertocavalcante/gvy/issues/117
    internal fun captureCompilerInputs(uri: URI, content: String): WorkspaceCompilerInputs {
        val captured = state
        // Strategy and fingerprint implementations are foreign code and may perform IO or mutate state.
        // Such a mutation retires these inputs; it cannot relabel their original vectors as current.
        val classpath = classpathFor(captured, uri, content)
        return WorkspaceCompilerInputs(
            fingerprint(captured),
            classpath.toList(),
            captured.sourceRoots.toList(),
            captured.sources.toList(),
            captured.revision,
        )
    }

    internal fun isCurrent(inputs: WorkspaceCompilerInputs): Boolean = state.revision == inputs.revision

    /** Runs only prepared storage mutations, after document and artifact locks, without resolving strategies or IO. */
    internal fun withCurrent(inputs: WorkspaceCompilerInputs, action: () -> Unit): Boolean = synchronized(stateLock) {
        if (state.revision != inputs.revision) return@synchronized false
        action()
        true
    }

    /** Validates a compact stored receipt without resolving strategies or retaining compiler vectors. */
    internal fun withCurrentRevision(revision: Long, action: () -> Unit): Boolean = synchronized(stateLock) {
        if (state.revision != revision) return@synchronized false
        action()
        true
    }

    /**
     * Gets bounded workspace sources filtered by the given URIs.
     *
     * This enables O(k) compilation instead of O(n) by only including relevant files
     * based on dependency information from the DependencyGraph.
     *
     * Issue #743: Normalize parse modes and cache authority for cross-file resolution
     *
     * @param boundedUris Set of URIs to filter workspace sources by
     * @return List of paths that match the bounded URIs
     */
    fun getBoundedWorkspaceSources(boundedUris: Set<URI>): List<Path> {
        if (boundedUris.isEmpty()) return emptyList()

        val boundedPaths = boundedUris.mapNotNull { uri ->
            runCatching { Path.of(uri) }
                .getOrElse { throwable ->
                    rethrowIfCancellationOrError(throwable)
                    logger.debug(throwable) { "Failed to convert bounded URI to Path: $uri" }
                    null
                }
        }.toSet()

        return state.sources.filter { it in boundedPaths }
    }

    /**
     * Gets workspace source URIs for indexing.
     * Converts Path objects to URI objects for use in compilation service.
     */
    fun getWorkspaceSourceUris(): List<URI> = state.sources.mapNotNull { path ->
        runCatching { path.toUri() }
            .getOrElse { throwable ->
                rethrowIfCancellationOrError(throwable)
                logger.warn(throwable) { "Failed to convert path to URI: $path" }
                null
            }
    }

    /**
     * Gets the classpath for a file, including strategy-specific classpath if applicable.
     *
     * First queries active strategies for file-specific classpath. If a strategy returns
     * a non-null classpath, that is used. Otherwise falls back to the standard dependency
     * classpath.
     */
    fun getClasspathForFile(uri: URI, content: String): List<Path> = classpathFor(state, uri, content)

    private fun classpathFor(captured: WorkspaceState, uri: URI, content: String): List<Path> {
        // Try strategies first
        captured.strategies?.activeStrategies?.forEach { strategy ->
            val classpath = strategy.getClasspathForFile(uri, content, captured.dependencies.toList())
            if (classpath != null) {
                return classpath.toList()
            }
        }

        // Return standard dependency classpath for non-handled files
        return captured.dependencies.toList()
    }
}
