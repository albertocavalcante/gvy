// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import com.github.albertocavalcante.gvy.build.DependencyMetadata
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ExecutionDeniedException
import com.github.albertocavalcante.gvy.build.NativeGradleBuildTool
import com.github.albertocavalcante.gvy.build.ResolutionCancellation
import com.github.albertocavalcante.gvy.build.TestCommand
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import io.github.oshai.kotlinlogging.KotlinLogging
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.model.UnsupportedMethodException
import org.gradle.tooling.model.idea.IdeaProject
import org.gradle.tooling.model.idea.IdeaSingleEntryLibraryDependency
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlin.io.path.exists

/**
 * Gradle build tool that uses the Gradle Tooling API to extract
 * binary JAR dependencies from a project.
 *
 * This is Phase 1 implementation - focuses on getting dependencies
 * on the classpath for compilation. Future phases will add source
 * JAR support and on-demand downloading.
 */
@Suppress("LongParameterList") // The execution gate added one parameter.
class GradleBuildTool(
    /** Where connections come from: null means the server's pool; a non-null value is a test seam. */
    private val connectionFactory: GradleConnectionFactory? = null,
    private val compatibilityService: GradleCompatibilityService = GradleCompatibilityService(),
    private val failureAnalyzer: GradleFailureAnalyzer = GradleFailureAnalyzer(),
    private val javaHome: Path? = null,
    retryConfig: GradleDependencyResolver.RetryConfig = GradleDependencyResolver.RetryConfig(),
    daemonSettings: GradleDaemonSettings = GradleDaemonSettings(),
    /** Whether this session may execute anything; read again at every connection. */
    authority: ExecutionAuthoritySource = ExecutionAuthoritySource.UNCONFIGURED,
) : NativeGradleBuildTool {

    private val logger = KotlinLogging.logger {}
    private val dependencyResolver = GradleDependencyResolver(
        connectionFactory = connectionFactory,
        compatibilityService = compatibilityService,
        failureAnalyzer = failureAnalyzer,
        javaHome = javaHome,
        retryConfig = retryConfig,
        daemonSettings = daemonSettings,
        authority = authority,
    )

    private val executionProducer = GradleScopedDependencyProducer(
        connectionFactory = connectionFactory,
        javaHome = javaHome,
        daemonSettings = daemonSettings,
        authority = authority,
    )

    suspend fun executionContexts(workspaceRoot: Path, javaHome: Path? = null): List<GradleExecutionContext>? =
        executionProducer.resolveExecutionContexts(workspaceRoot, javaHome = javaHome)

    override val name: String = "Gradle"

    /**
     * Checks if the given directory is a Gradle project.
     */
    override fun canHandle(workspaceRoot: Path): Boolean = GradleBuildFiles.fileNames.any { fileName ->
        val candidate = workspaceRoot.resolve(fileName)
        val present = candidate.exists()
        logger.debug { "Gradle probe: $candidate present=$present" }
        present
    }

    /**
     * Resolves all binary JAR dependencies and source directories from a Gradle project.
     * Source directories are extracted from the IdeaProject model, supporting custom layouts.
     *
     * @param workspaceRoot The root directory of the Gradle project
     * @param onProgress Optional callback for progress updates (e.g., Gradle distribution download)
     * @return WorkspaceResolution containing dependency JAR files and source directories
     */
    override fun resolve(workspaceRoot: Path, onProgress: ((String) -> Unit)?): WorkspaceResolution =
        resolve(workspaceRoot, onProgress, ResolutionCancellation())

    /**
     * Resolves like [resolve]; [cancellation] cancels the in-flight Tooling API operation (including a
     * distribution download) and ends retry backoff, then this throws [java.util.concurrent.CancellationException].
     */
    override fun resolve(
        workspaceRoot: Path,
        onProgress: ((String) -> Unit)?,
        cancellation: ResolutionCancellation,
    ): WorkspaceResolution {
        if (!canHandle(workspaceRoot)) {
            logger.info { "Not a Gradle project: $workspaceRoot" }
            return WorkspaceResolution(emptyList(), emptyList())
        }

        logger.info { "Resolving Gradle dependencies for: $workspaceRoot" }

        // Delegate to resolver which extracts both dependencies and source directories
        // from the IdeaProject model (supports custom source directory layouts)
        val resolution = dependencyResolver.resolveWithSourceDirectories(workspaceRoot, cancellation)

        val depCount = resolution.dependencies.size
        val srcCount = resolution.sourceDirectories.size
        logger.info { "Resolved $depCount dependencies and $srcCount source directories" }
        return resolution
    }

    override fun createWatcher(
        coroutineScope: kotlinx.coroutines.CoroutineScope,
        onChange: (java.nio.file.Path) -> Unit,
    ): com.github.albertocavalcante.gvy.build.BuildToolFileWatcher = GradleBuildFileWatcher(coroutineScope, onChange)

    override fun getTestCommand(workspaceRoot: Path, suite: String, test: String?, debug: Boolean): TestCommand {
        val testFilter = if (test != null) "$suite.$test" else suite
        val args = mutableListOf("test", "--tests", testFilter)

        if (debug) {
            args.add("--debug-jvm")
        }

        return TestCommand(
            executable = BuildExecutableResolver.resolveGradle(workspaceRoot),
            args = args,
            cwd = workspaceRoot.toString(),
        )
    }

    override fun getCoverageCommand(workspaceRoot: Path, suite: String, test: String?): TestCommand {
        val testFilter = if (test != null) "$suite.$test" else suite
        // The report is a separate, optional step (see getCoverageReportCommand): a project without the jacoco
        // plugin rejects the unknown task name and would run no tests at all.
        val args = listOf("test", "--tests", testFilter)

        return TestCommand(
            executable = BuildExecutableResolver.resolveGradle(workspaceRoot),
            args = args,
            cwd = workspaceRoot.toString(),
        )
    }

    override fun getCoverageReportCommand(workspaceRoot: Path): TestCommand = TestCommand(
        executable = BuildExecutableResolver.resolveGradle(workspaceRoot),
        // "-x test": the report task usually depends on test; do not re-run the suite and replace this run's data.
        args = listOf("jacocoTestReport", "-x", "test"),
        cwd = workspaceRoot.toString(),
    )

    /**
     * Retrieves rich dependency metadata for all dependencies in the workspace.
     * This provides Maven coordinates, scope, and path information suitable for
     * UI display (e.g., VS Code dependency tree view).
     *
     * @param workspaceRoot The root directory of the Gradle project
     * @return List of dependency metadata, or empty list on failure
     */
    override fun getDependencyMetadata(workspaceRoot: Path): List<DependencyMetadata> =
        getDependencyMetadata(workspaceRoot, ResolutionCancellation())

    /**
     * Like [getDependencyMetadata]; [cancellation] cancels the in-flight Tooling API operation and releases the
     * connection lease, then this throws [java.util.concurrent.CancellationException].
     */
    override fun getDependencyMetadata(
        workspaceRoot: Path,
        cancellation: ResolutionCancellation,
    ): List<DependencyMetadata> {
        logger.info { "Extracting dependency metadata from Gradle project: $workspaceRoot" }

        return try {
            // Same lease, daemon arguments, Java home and cancellation as resolve(): a bare connection.model(...)
            // would start a second, differently configured daemon.
            val ideaProject = dependencyResolver.fetchIdeaProject(workspaceRoot, cancellation)

            val dependencies = extractDependenciesFromModules(ideaProject)
            logger.info { "Extracted ${dependencies.size} dependencies from Gradle project" }

            deduplicateDependencies(dependencies)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExecutionDeniedException) {
            throw e
        } catch (e: GradleConnectionException) {
            logger.error(e) { "Failed to extract Gradle dependency metadata: ${e.message}" }
            emptyList()
        } catch (e: UnsupportedMethodException) {
            logger.error(e) { "Failed to extract Gradle dependency metadata: ${e.message}" }
            emptyList()
        } catch (e: IllegalStateException) {
            logger.error(e) { "Failed to extract Gradle dependency metadata: ${e.message}" }
            emptyList()
        } catch (e: IllegalArgumentException) {
            logger.error(e) { "Failed to extract Gradle dependency metadata: ${e.message}" }
            emptyList()
        } catch (e: IOException) {
            logger.error(e) { "Failed to extract Gradle dependency metadata: ${e.message}" }
            emptyList()
        } catch (e: SecurityException) {
            logger.error(e) { "Failed to extract Gradle dependency metadata: ${e.message}" }
            emptyList()
        }
    }

    private fun extractDependenciesFromModules(ideaProject: IdeaProject): List<DependencyMetadata> {
        val dependencies = mutableListOf<DependencyMetadata>()

        ideaProject.modules.forEach { module ->
            logger.debug { "Processing module: ${module.name}" }

            module.dependencies
                .filterIsInstance<IdeaSingleEntryLibraryDependency>()
                .forEach { dependency ->
                    val jarPath = dependency.file.toPath()
                    if (jarPath.exists()) {
                        val depMetadata = extractDependencyMetadata(dependency, jarPath)
                        dependencies.add(depMetadata)
                        logger.debug { "Found dependency: ${depMetadata.name}" }
                    } else {
                        logger.warn { "Dependency JAR not found: $jarPath" }
                    }
                }
        }

        return dependencies
    }

    private fun deduplicateDependencies(dependencies: List<DependencyMetadata>): List<DependencyMetadata> {
        // Remove duplicates across modules, using scope precedence when same dependency appears with different scopes
        // Precedence: compile > runtime > provided > test
        return dependencies
            .groupBy { it.path }
            .map { (_, depsWithSamePath) -> mergeDuplicateDependencies(depsWithSamePath) }
    }

    private fun mergeDuplicateDependencies(depsWithSamePath: List<DependencyMetadata>): DependencyMetadata {
        val first = depsWithSamePath.first()
        if (depsWithSamePath.size == 1) {
            return first
        }

        val distinctScopes = depsWithSamePath.map { it.scope }.distinct()
        val selectedScope = selectHighestPriorityScope(distinctScopes, first.scope)

        // Merge isTransitive: if any is direct (false), the dependency is considered direct
        val isTransitive = depsWithSamePath.all { it.isTransitive }

        return if (selectedScope == first.scope && isTransitive == first.isTransitive) {
            first
        } else {
            DependencyMetadata(
                name = first.name,
                version = first.version,
                scope = selectedScope,
                path = first.path,
                isTransitive = isTransitive,
            )
        }
    }

    private fun selectHighestPriorityScope(distinctScopes: List<String>, fallback: String): String = when {
        DependencyMetadata.SCOPE_COMPILE in distinctScopes -> DependencyMetadata.SCOPE_COMPILE
        DependencyMetadata.SCOPE_RUNTIME in distinctScopes -> DependencyMetadata.SCOPE_RUNTIME
        DependencyMetadata.SCOPE_PROVIDED in distinctScopes -> DependencyMetadata.SCOPE_PROVIDED
        DependencyMetadata.SCOPE_TEST in distinctScopes -> DependencyMetadata.SCOPE_TEST
        else -> fallback
    }

    /**
     * Extracts dependency metadata from an IdeaSingleEntryLibraryDependency.
     */
    private fun extractDependencyMetadata(
        dependency: IdeaSingleEntryLibraryDependency,
        jarPath: Path,
    ): DependencyMetadata {
        val (name, version) = resolveCoordinates(dependency, jarPath)
        val normalizedScope = DependencyMetadata.normalizeScope(resolveScope(dependency))

        // For now, we cannot reliably determine if a dependency is transitive from the Gradle model
        // This would require additional resolution data. Setting to false as a conservative default.
        val isTransitive = false

        return DependencyMetadata(
            name = name,
            version = version,
            scope = normalizedScope,
            path = jarPath.toUri().toString(),
            isTransitive = isTransitive,
        )
    }

    private fun resolveCoordinates(dependency: IdeaSingleEntryLibraryDependency, jarPath: Path): Pair<String, String> {
        // Try to extract name and version from the JAR file name
        // Format is typically: name-version.jar (e.g., commons-lang3-3.12.0.jar)
        val (parsedName, parsedVersion) = DependencyMetadata.parseJarFileName(jarPath.fileName.toString())

        // Prefer Gradle's module coordinates when available
        val gradleModuleVersion = try {
            dependency.gradleModuleVersion
        } catch (e: UnsupportedMethodException) {
            logger.debug { "Could not extract Gradle module version from dependency: ${e.message}" }
            null
        } catch (e: GradleConnectionException) {
            logger.debug { "Could not extract Gradle module version from dependency: ${e.message}" }
            null
        }

        if (gradleModuleVersion != null &&
            !gradleModuleVersion.group.isNullOrBlank() &&
            !gradleModuleVersion.name.isNullOrBlank()
        ) {
            // Use Maven-style coordinates: group:artifact
            val name = "${gradleModuleVersion.group}:${gradleModuleVersion.name}"
            // Prefer the version from the Gradle model, fall back to the parsed one if necessary
            val version = gradleModuleVersion.version?.takeIf { it.isNotBlank() } ?: parsedVersion
            return name to version
        }

        return parsedName to parsedVersion
    }

    private fun resolveScope(dependency: IdeaSingleEntryLibraryDependency): String = try {
        dependency.scope?.scope?.lowercase() ?: "compile"
    } catch (e: UnsupportedMethodException) {
        logger.debug { "Could not extract scope from dependency: ${e.message}" }
        "compile"
    } catch (e: GradleConnectionException) {
        logger.debug { "Could not extract scope from dependency: ${e.message}" }
        "compile"
    }
}
