// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.DependencyResolver
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ExecutionDeniedException
import com.github.albertocavalcante.gvy.build.ExecutionGate
import com.github.albertocavalcante.gvy.build.KnownBuildInputs
import com.github.albertocavalcante.gvy.build.ResolutionCancellation
import com.github.albertocavalcante.gvy.build.ResolutionCodes
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import io.github.oshai.kotlinlogging.KotlinLogging
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ModelBuilder
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.model.UnsupportedMethodException
import org.gradle.tooling.model.build.BuildEnvironment
import org.gradle.tooling.model.idea.IdeaModule
import org.gradle.tooling.model.idea.IdeaProject
import org.gradle.tooling.model.idea.IdeaSingleEntryLibraryDependency
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CancellationException
import kotlin.io.path.exists

/**
 * Programmatic Gradle dependency resolver using the Gradle Tooling API.
 *
 * This implements:
 * - In-process dependency resolution (no subprocess)
 * - Automatic retry with isolated Gradle user home on init script failures
 * - Exponential backoff retry for transient failures (e.g., lock timeouts, distribution download blips)
 * - Source directory extraction from IdeaProject model
 */
@Suppress("TooManyFunctions", "LongParameterList") // The execution gate added one parameter and one helper.
class GradleDependencyResolver(
    /** Where connections come from: null means the server's pool; a non-null value is a test seam. */
    private val connectionFactory: GradleConnectionFactory? = null,
    private val compatibilityService: GradleCompatibilityService = GradleCompatibilityService(),
    private val failureAnalyzer: GradleFailureAnalyzer = GradleFailureAnalyzer(),
    private val javaHome: Path? = null,
    private val retryConfig: RetryConfig = RetryConfig(),
    private val daemonSettings: GradleDaemonSettings = GradleDaemonSettings(),
    /** Whether this session may execute anything; consulted before every connection, even a test seam's. */
    private val authority: ExecutionAuthoritySource = ExecutionAuthoritySource.UNCONFIGURED,
) : DependencyResolver {

    /**
     * Configuration for retry behavior on transient failures.
     * Made a data class for injectable testability with zero-delay test configs.
     *
     * Default wait times: 2s + 4s + 8s = 14 seconds total before giving up.
     */
    data class RetryConfig(
        val maxAttempts: Int = 4,
        val initialDelayMs: Long = 2000L,
        val backoffMultiplier: Double = 2.0,
        /** Where the isolated-Gradle-home retry runs; null means no trusted directory, so no such retry. */
        val isolatedUserHome: () -> TrustedGradleUserHome? = IsolatedGradleUserHome::fromSystemProperty,
    )

    private val logger = KotlinLogging.logger {}

    override val name: String = "Gradle Tooling API"

    /**
     * Resolves all binary JAR dependencies from a Gradle project.
     *
     * @param projectFile Path to the project directory (build.gradle location)
     * @return List of paths to dependency JAR files
     */
    override fun resolveDependencies(projectFile: Path): List<Path> =
        resolveWithSourceDirectories(projectFile).dependencies

    /**
     * Resolves both dependencies and source directories from a Gradle project.
     * This extracts source directories from the IdeaProject model, supporting
     * custom source directory layouts.
     *
     * Implements resilient resolution with:
     * - Exponential backoff retry for transient failures (e.g., lock timeouts)
     * - Isolated Gradle user home fallback for init script errors
     *
     * @param projectFile Path to the project directory (build.gradle location)
     * @param cancellation Cancels the in-flight Tooling API operation and any retry backoff
     * @return WorkspaceResolution containing both dependencies and source directories
     * @throws CancellationException once [cancellation] stops the resolution
     */
    fun resolveWithSourceDirectories(
        projectFile: Path,
        cancellation: ResolutionCancellation = ResolutionCancellation(),
    ): WorkspaceResolution {
        val projectDir = if (Files.isDirectory(projectFile)) projectFile else projectFile.parent

        logger.info { "Resolving dependencies using Gradle Tooling API for: $projectDir" }

        // First, try with exponential backoff for transient failures
        val transientRetryResult = runWithTransientRetry(projectDir, cancellation)
        if (transientRetryResult.isSuccess) {
            return transientRetryResult.getOrThrow()
        }

        val lastException = transientRetryResult.exceptionOrNull()
        // A cancelled attempt fails with the Tooling API's cancellation error; report cancellation, not failure.
        if (cancellation.isCancelled) throw cancelledBy(lastException)

        // Log the original failure before attempting fallback
        if (lastException != null) {
            logger.error(lastException) { "Initial Gradle resolution failed: ${lastException.message}" }
        }

        // Fall back to isolated Gradle user home for init script errors
        if (lastException != null && failureAnalyzer.isInitScriptError(lastException)) {
            val isolatedResult = tryWithIsolatedUserHome(projectDir, cancellation)
            if (isolatedResult != null) {
                return isolatedResult
            }
        }

        logger.error(lastException) { "Gradle dependency resolution failed: ${lastException?.message}" }

        // Classify the error and return structured failure status so the client can show actionable messages
        val failedStatus = if (lastException != null) {
            failureAnalyzer.classifyException(lastException)
        } else {
            ResolutionStatus.Failed(
                ResolutionCodes.DEPENDENCY_RESOLUTION_FAILED,
                "Gradle resolution failed with unknown error",
            )
        }
        return WorkspaceResolution(emptyList(), emptyList(), failedStatus)
    }

    /**
     * Attempts resolution with exponential backoff for transient failures.
     * Returns the result of the last attempt (success or failure).
     */
    @Suppress("LoopWithTooManyJumpStatements") // Retry loop with early exit is clearer than alternatives
    private fun runWithTransientRetry(
        projectDir: Path,
        cancellation: ResolutionCancellation,
    ): Result<WorkspaceResolution> {
        var lastResult: Result<WorkspaceResolution> = Result.failure(IllegalStateException("No attempts made"))
        var currentDelay = retryConfig.initialDelayMs

        for (attempt in 1..retryConfig.maxAttempts) {
            cancellation.throwIfCancelled()
            lastResult = runCatching {
                resolveWithGradleUserHome(projectDir, gradleUserHomeDir = null, cancellation)
            }.rethrowDenial()
            if (cancellation.isCancelled) break

            if (lastResult.isSuccess) {
                if (attempt > 1) {
                    logger.info { "Gradle dependency resolution succeeded on attempt $attempt" }
                }
                return lastResult
            }

            val exception = lastResult.exceptionOrNull() ?: break

            // Only retry if this is a transient failure and we have attempts remaining
            if (!failureAnalyzer.isTransient(exception) || attempt >= retryConfig.maxAttempts) {
                break
            }
            val rootCause = failureAnalyzer.causeChain(exception).last()
            logger.warn {
                "Gradle dependency resolution failed with a transient error " +
                    "(attempt $attempt/${retryConfig.maxAttempts}): ${exception.message} " +
                    "[cause: ${rootCause.javaClass.simpleName}: ${rootCause.message}]. " +
                    "Retrying in ${currentDelay}ms..."
            }
            if (!waitBeforeRetry(currentDelay, cancellation)) break
            currentDelay = (currentDelay * retryConfig.backoffMultiplier).toLong()
        }

        return lastResult
    }

    /**
     * Waits [delayMs] before the next attempt. Returns false, without waiting out the delay, when the caller gave
     * up: cancellation was requested, or the thread is interrupted (the flag is kept for the caller).
     */
    private fun waitBeforeRetry(delayMs: Long, cancellation: ResolutionCancellation): Boolean {
        if (Thread.currentThread().isInterrupted) {
            logger.info { "Gradle dependency resolution interrupted; not retrying transient failure" }
            return false
        }
        return try {
            // Wakes as soon as cancellation is requested, so a cancelled resolution never sits out a backoff.
            val cancelled = cancellation.awaitCancellation(delayMs)
            if (cancelled) logger.info { "Gradle dependency resolution cancelled during retry backoff" }
            !cancelled
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.info { "Gradle dependency resolution interrupted during retry backoff" }
            false
        }
    }

    /**
     * Tries resolution with an isolated Gradle user home to avoid init script issues.
     */
    private fun tryWithIsolatedUserHome(projectDir: Path, cancellation: ResolutionCancellation): WorkspaceResolution? {
        // A provider failure keeps the original failure, like "no trusted home"; cancellation still wins.
        val lookup = lookUpIsolatedHome(retryConfig.isolatedUserHome)
        if (cancellation.isCancelled) throw cancelledBy(lookup.exceptionOrNull())
        val isolatedHome = lookup
            .onFailure { logger.error(it) { "Looking up the isolated Gradle user home failed: ${it.message}" } }
            .getOrNull()
        if (isolatedHome == null) {
            logger.warn { "No trusted isolated Gradle user home is available; keeping the original failure" }
            return null
        }
        logger.warn {
            "Gradle dependency resolution failed; retrying with isolated Gradle user home " +
                "to avoid incompatible user init scripts"
        }

        // TODO(#1565): reuse the user's ~/.gradle/wrapper/dists instead of downloading the distribution again.
        //   See: https://github.com/albertocavalcante/gvy/issues/1565
        return runCatching {
            resolveWithGradleUserHome(projectDir, isolatedHome.path.toFile(), cancellation)
        }.rethrowDenial().onFailure { e ->
            if (cancellation.isCancelled) throw cancelledBy(e)
            logger.error(e) { "Isolated Gradle user home retry also failed: ${e.message}" }
        }.getOrNull()
    }

    /**
     * Returns the Gradle user home directory path.
     */
    override fun resolveLocalRepository(): Path? {
        val gradleUserHome = System.getenv("GRADLE_USER_HOME")
        if (!gradleUserHome.isNullOrBlank()) {
            val path = Paths.get(gradleUserHome)
            if (Files.exists(path)) {
                return path
            }
        }

        val userHome = System.getProperty("user.home")
        return Paths.get(userHome, ".gradle")
    }

    /** The one way to a connection: the gate is consulted first, even when a test seam supplies the factory. */
    private fun acquire(projectDir: Path, gradleUserHomeDir: File?): ConnectionLease {
        val permit = ExecutionGate.require(authority.current())
        return (connectionFactory ?: GradleConnectionPool.permitted(permit)).acquire(projectDir, gradleUserHomeDir)
    }

    private fun resolveWithGradleUserHome(
        projectDir: Path,
        gradleUserHomeDir: File?,
        cancellation: ResolutionCancellation,
    ): WorkspaceResolution {
        // The lease keeps the pooled connection open for the whole resolution, which can outlast the idle timeout
        // (for example during a distribution download).
        return acquire(projectDir, gradleUserHomeDir).use { lease ->
            resolveOn(lease.connection, cancellation, projectDir)
        }
    }

    /**
     * Fetches the raw [IdeaProject] model under the same policy as a resolution: the connection is leased for the
     * whole fetch, the daemon arguments and configured Java home are applied (so no second, differently-configured
     * daemon starts), and the fetch is cancellable through [cancellation].
     */
    @Suppress("TooGenericExceptionCaught") // Tooling API failures arrive as arbitrary exceptions.
    internal fun fetchIdeaProject(
        projectDir: Path,
        cancellation: ResolutionCancellation = ResolutionCancellation(),
    ): IdeaProject {
        cancellation.throwIfCancelled()
        val fetch = { gradleUserHomeDir: File? ->
            acquire(projectDir, gradleUserHomeDir).use { lease ->
                val modelBuilder = lease.connection.model(IdeaProject::class.java)
                modelBuilder.applyDaemonArguments()
                if (javaHome != null) modelBuilder.setJavaHome(javaHome.toFile())
                modelBuilder.getCancellable(cancellation)
            }
        }
        val firstFailure = try {
            return fetch(null)
        } catch (e: Exception) {
            e
        }
        // A cancelled operation fails with the Tooling API's cancellation error; report cancellation instead.
        if (cancellation.isCancelled || !failureAnalyzer.isInitScriptError(firstFailure)) {
            throw if (cancellation.isCancelled) cancelledBy(firstFailure) else firstFailure
        }
        logger.warn(firstFailure) {
            "Gradle model fetch failed; retrying with isolated Gradle user home to avoid incompatible user init scripts"
        }
        // Same fallback as resolve(): a broken user init script must not leave the dependency view empty.
        cancellation.throwIfCancelled()
        return fetchWithIsolatedHome(firstFailure, cancellation, fetch)
    }

    /** Retries [fetch] in the trusted isolated home; with none, the first failure stands and no connection opens. */
    @Suppress("TooGenericExceptionCaught") // Same Tooling API catch as fetchIdeaProject, moved here unchanged.
    private fun fetchWithIsolatedHome(
        firstFailure: Exception,
        cancellation: ResolutionCancellation,
        fetch: (File?) -> IdeaProject,
    ): IdeaProject {
        val lookup = lookUpIsolatedHome(retryConfig.isolatedUserHome)
        val isolatedHome = lookup.getOrNull()
        if (isolatedHome == null) {
            logger.warn { "No trusted isolated Gradle user home is available; keeping the original failure" }
            lookup.exceptionOrNull()?.let(firstFailure::addSuppressed)
            // Cancellation requested during the lookup wins over the original failure.
            throw if (cancellation.isCancelled) cancelledBy(firstFailure) else firstFailure
        }
        cancellation.throwIfCancelled()
        return try {
            fetch(isolatedHome.path.toFile())
        } catch (e: Exception) {
            throw if (cancellation.isCancelled) cancelledBy(e) else e
        }
    }

    private fun resolveOn(
        connection: ProjectConnection,
        cancellation: ResolutionCancellation,
        projectDir: Path,
    ): WorkspaceResolution {
        // Pre-flight check: validate JDK/Gradle compatibility before attempting model fetch
        checkJdkGradleCompatibility(connection, cancellation)
        cancellation.throwIfCancelled()

        val modelBuilder = connection.model(IdeaProject::class.java).also { it.applyDaemonArguments() }

        // Inject configured JAVA_HOME if available
        if (javaHome != null) {
            logger.info { "Setting Java home for Gradle Tooling operation: $javaHome" }
            modelBuilder.setJavaHome(javaHome.toFile())
        }

        val ideaProject = modelBuilder.getCancellable(cancellation)

        val dependencies = mutableSetOf<Path>()
        val sourceDirectories = mutableSetOf<Path>()

        ideaProject.modules.forEach { module ->
            processModule(module, dependencies, sourceDirectories)
        }

        val depCount = dependencies.size
        val srcCount = sourceDirectories.size
        logger.info { "Resolved $depCount dependencies and $srcCount source directories via Gradle Tooling API" }
        return WorkspaceResolution(
            dependencies.toList(),
            sourceDirectories.toList(),
            knownBuildInputs = modelBuildInputs(ideaProject, projectDir),
        )
    }

    /**
     * Pre-flight check for JDK/Gradle compatibility.
     *
     * Uses BuildEnvironment model which is safe to fetch - it does NOT trigger
     * build script compilation, so it works even when there's a JDK/Gradle mismatch.
     *
     * If incompatible, throws a descriptive exception instead of proceeding to
     * fail later with a confusing "Unsupported class file major version" error.
     */
    private fun checkJdkGradleCompatibility(connection: ProjectConnection, cancellation: ResolutionCancellation) {
        // Fetching BuildEnvironment installs the distribution on first use, so it must be cancellable too.
        val gradleVersion = runCatching {
            connection.model(BuildEnvironment::class.java).getCancellable(cancellation).gradle.gradleVersion
        }.getOrNull() ?: return // If we can't get version, proceed and let it fail naturally

        // If javaHome is configured, we should check compatibility for THAT JDK.
        // If not, use the current runtime JDK.
        val jdkMajor = javaHome?.let { captureJavaMajorVersion(it) } ?: Runtime.version().feature()

        when (compatibilityService.checkCompatibility(gradleVersion, jdkMajor)) {
            GradleRuntimeSupport.UNSUPPORTED -> {
                val suggestion = compatibilityService.suggestFix(gradleVersion, jdkMajor)
                logger.error { suggestion }
                throw GradleJdkIncompatibleException(
                    suggestion ?: "JDK $jdkMajor is incompatible with Gradle $gradleVersion",
                )
            }
            GradleRuntimeSupport.UNKNOWN -> logger.info {
                "JDK/Gradle compatibility is unknown: Gradle $gradleVersion with JDK $jdkMajor"
            }
            GradleRuntimeSupport.SUPPORTED -> logger.debug {
                "JDK/Gradle compatibility check passed: Gradle $gradleVersion with JDK $jdkMajor"
            }
        }
    }

    /**
     * This is a functional implementation that reads and parses the JDK's {@code release}
     * file, if present, to determine the {@code JAVA_VERSION} and extract its major
     * component. It could be enhanced in the future by also invoking {@code bin/java -version}
     * as an additional fallback when the release file is missing or unreadable.
     */
    private fun captureJavaMajorVersion(javaHome: Path): Int? = javaHome.resolve("release")
        .takeIf { Files.exists(it) }
        ?.let { releaseFile ->
            runCatching { Files.readString(releaseFile) }
                .onFailure { throwable ->
                    if (throwable is Error) throw throwable
                    logger.warn(throwable) { "Failed to read release file in $javaHome" }
                }
                .getOrNull()
        }
        ?.lineSequence()
        ?.firstOrNull { it.startsWith("JAVA_VERSION=") }
        ?.removePrefix("JAVA_VERSION=")
        ?.trim('"')
        ?.let(::parseJavaMajorVersion)

    private fun parseJavaMajorVersion(version: String): Int? {
        // Handle 1.8.0_xxx or 17.0.2 formats
        return if (version.startsWith("1.")) {
            version.substringAfter("1.").substringBefore(".").toIntOrNull()
        } else {
            version.substringBefore(".").toIntOrNull()
        }
    }

    /**
     * Gives the model operation the daemon-affecting arguments: the short idle timeout and the JVM arguments. They
     * are a pure function of [daemonSettings], so repeated resolutions request an identical daemon. The JDK
     * pre-flight needs none: the Tooling API builds the BuildEnvironment in-process, before any daemon client
     * exists, so it never starts a daemon.
     */
    @Suppress("SpreadOperator") // a handful of strings, once per Tooling API operation
    private fun ModelBuilder<*>.applyDaemonArguments() {
        withArguments(*GradleOperationArguments.buildArguments(daemonSettings))
        setJvmArguments(*GradleOperationArguments.JVM_ARGUMENTS)
    }

    /**
     * Runs this Tooling API operation with a cancellation token tied to [cancellation]. Cancelling the token stops
     * the operation cooperatively, including a distribution download, which releases the distribution install lock.
     * The resolution returns at once; a download read already blocked on a stalled connection still ends only when
     * that read times out (the distribution's network timeout, 10 s by default). That thread is the Tooling API's
     * own and holds neither our IO thread nor the install lock meanwhile.
     */
    private fun <T> ModelBuilder<T>.getCancellable(cancellation: ResolutionCancellation): T {
        val source = GradleConnector.newCancellationTokenSource()
        withCancellationToken(source.token())
        return cancellation.onCancel { source.cancel() }.use { get() }
    }

    private fun cancelledBy(cause: Throwable?): CancellationException =
        CancellationException("Gradle dependency resolution cancelled").apply { cause?.let(::initCause) }

    private fun processModule(
        module: IdeaModule,
        dependencies: MutableSet<Path>,
        sourceDirectories: MutableSet<Path>,
    ) {
        logger.debug { "Processing module: ${module.name}" }

        // Extract dependencies
        module.dependencies
            .filterIsInstance<IdeaSingleEntryLibraryDependency>()
            .forEach { dependency ->
                val jarPath = dependency.file.toPath()
                if (jarPath.exists()) {
                    logger.debug { "Found dependency: ${dependency.file.name}" }
                    dependencies.add(jarPath)
                } else {
                    logger.warn { "Dependency JAR not found: $jarPath" }
                }
            }

        // Extract source directories from IdeaProject model
        module.contentRoots?.forEach { root ->
            root.sourceDirectories?.forEach { dir ->
                dir.directory?.toPath()?.takeIf { it.exists() }?.let(sourceDirectories::add)
            }
            root.testDirectories?.forEach { dir ->
                dir.directory?.toPath()?.takeIf { it.exists() }?.let(sourceDirectories::add)
            }
        }
    }
}

/** Old Tooling providers may not expose either property; retain any information they do provide. */
internal fun modelBuildInputs(project: IdeaProject, workspaceRoot: Path): KnownBuildInputs {
    val root = workspaceRoot.toAbsolutePath().normalize()
    val realRoot = canonicalPath(root)
    val directories = mutableSetOf<Path>()
    val scripts = mutableSetOf<Path>()
    project.modules.forEach { module ->
        val gradleProject = unlessUnsupported { module.gradleProject } ?: return@forEach
        // Read independently: an older provider may expose either property without the other.
        unlessUnsupported { gradleProject.projectDirectory }?.toPath()
            ?.let { inputUnderRoot(root, realRoot, it) }?.let(directories::add)
        unlessUnsupported { gradleProject.buildScript?.sourceFile }?.toPath()
            ?.let { inputUnderRoot(root, realRoot, it) }?.let(scripts::add)
    }
    return KnownBuildInputs(directories, scripts)
}

/** [read]'s value, or null when the Tooling API provider does not support the property. */
private fun <T> unlessUnsupported(read: () -> T?): T? = try {
    read()
} catch (_: UnsupportedMethodException) {
    null
}

/**
 * Maps a path reported by Gradle onto the workspace root as the client spells it, or null when it is outside.
 *
 * Gradle canonicalizes the root but only normalizes subproject paths, so the checks run from the most to the least
 * literal: a path under [clientRoot] as written is kept unchanged (a symlinked subproject keeps the spelling client
 * events use); a path under the canonical root as written is moved onto [clientRoot] (a symlinked, `/var` or 8.3
 * root); and only then is the path itself resolved to its real form.
 */
private fun inputUnderRoot(clientRoot: Path, realRoot: Path, input: Path): Path? {
    val lexical = input.toAbsolutePath().normalize()
    val underRealRoot = { path: Path -> clientRoot.resolve(realRoot.relativize(path)).normalize() }
    return when {
        lexical.startsWith(clientRoot) -> lexical
        lexical.startsWith(realRoot) -> underRealRoot(lexical)
        else -> canonicalPath(lexical).takeIf { it.startsWith(realRoot) }?.let(underRealRoot)
    }
}

/** Real path of [path]; for a missing tail, the real path of its deepest existing ancestor plus the remainder. */
private fun canonicalPath(path: Path): Path {
    val absolute = path.toAbsolutePath().normalize()
    var existing: Path? = absolute
    while (existing != null) {
        try {
            return existing.toRealPath().resolve(existing.relativize(absolute)).normalize()
        } catch (_: IOException) {
            existing = existing.parent
        }
    }
    return absolute
}

/**
 * Runs the isolated-home [provider]. An [Error] or [CancellationException] propagates untouched; an
 * [InterruptedException] restores the interrupt flag (as the retry backoff does); any other [Exception] is returned
 * as a failed result so the caller keeps the original failure.
 */
private fun lookUpIsolatedHome(provider: () -> TrustedGradleUserHome?): Result<TrustedGradleUserHome?> {
    val lookup = runCatching(provider)
    val failure = lookup.exceptionOrNull() ?: return lookup
    if (failure !is Exception || failure is CancellationException) throw failure
    if (failure is InterruptedException) Thread.currentThread().interrupt()
    return lookup
}

/** A denied workspace is final: no retry, no backoff and no failed resolution to report. */
private fun <T> Result<T>.rethrowDenial(): Result<T> = onFailure { failure ->
    if (failure is ExecutionDeniedException) throw failure
}
