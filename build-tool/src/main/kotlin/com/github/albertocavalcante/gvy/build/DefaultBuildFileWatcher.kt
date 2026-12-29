// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.name

internal const val DEFAULT_BUILD_FILE_CHANGE_DELAY_MS = 500L

internal data class BuildFilePatterns(
    val rootFileNames: Set<String>,
    val rootRelativeInputs: Set<String> = emptySet(),
    val nestedRelativeInputs: Set<String> = emptySet(),
)

/**
 * Default build file watcher implementation shared across build tools.
 *
 * Monitors filesystem changes for specified build files and triggers callbacks
 * when changes are detected. Uses debouncing to avoid excessive callback invocations.
 *
 * @param logLabel Label used in log messages to identify the build tool (e.g., "Gradle", "Maven").
 * @param coroutineScope The coroutine scope for launching watch and debounce jobs.
 * @param onBuildFileChanged Callback invoked when a build file changes. Receives the project directory path.
 * @param patterns Exact root and model-known relative inputs to monitor.
 * @param debounceDelayMs Delay in milliseconds before invoking the callback after detecting a change.
 *                        Helps avoid multiple callbacks for rapid successive changes.
 * @param dispatcher The coroutine dispatcher to use for debounce callbacks. Defaults to [Dispatchers.IO].
 *                   Can be injected for testing with [kotlinx.coroutines.test.StandardTestDispatcher].
 *                   Note: The file watch loop always runs on [Dispatchers.IO] as it requires real file system polling.
 */
internal class DefaultBuildFileWatcher(
    private val logLabel: String,
    private val coroutineScope: CoroutineScope,
    private val onBuildFileChanged: (Path) -> Unit,
    private val patterns: BuildFilePatterns,
    private val debounceDelayMs: Long = DEFAULT_BUILD_FILE_CHANGE_DELAY_MS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BuildToolFileWatcher {
    constructor(
        logLabel: String,
        coroutineScope: CoroutineScope,
        onBuildFileChanged: (Path) -> Unit,
        buildFileNames: Set<String>,
        debounceDelayMs: Long = DEFAULT_BUILD_FILE_CHANGE_DELAY_MS,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        logLabel,
        coroutineScope,
        onBuildFileChanged,
        BuildFilePatterns(buildFileNames),
        debounceDelayMs,
        dispatcher,
    )

    private val logger = KotlinLogging.logger {}

    // Replaced under this object's lock; isWatching() reads it without the lock.
    internal val session = SharedValue<WatchSession?>(null)

    private data class ChangeSession(val root: Path, val scope: CoroutineScope, val changes: BuildFileChangeDebouncer)

    private var changeSession: ChangeSession? = null

    // Replaced under this object's lock; read without it by the watch loop.
    private val inputFence = SharedValue<BuildInputFence?>(null)

    internal class WatchSession(
        val service: WatchService,
        val scope: CoroutineScope,
        val changes: BuildFileChangeDebouncer,
        val keys: ConcurrentHashMap<WatchKey, Path>,
        val root: Path? = null,
    ) : Closeable {
        private val cleanupStarted = OnceFlag()
        val aliases = ConcurrentHashMap<WatchKey, Set<Path>>()

        /** The watch loop, set once it is launched; null until then. */
        val job = SharedValue<Job?>(null)

        /** Whether the watch loop is running; distinct from [scope], which outlives a finished loop until close. */
        val isLoopActive: Boolean
            get() = job.value?.isActive == true

        /**
         * Whether some key already watches [directory]. This and the registration helpers below run under the owning
         * watcher's lock, which serializes every change to [keys] and [aliases].
         */
        fun watches(directory: Path): Boolean = keys.entries.any { (key, path) ->
            (aliases[key] ?: setOf(path)).any { it.toAbsolutePath().normalize() == directory }
        }

        /** Drops keys whose directory is gone, so a directory recreated under the same path is registered again. */
        fun dropInvalidKeys() {
            keys.keys.toList().filterNot { it.isValid }.forEach { key ->
                keys.remove(key)
                aliases.remove(key)
            }
        }

        /** Keeps only the paths each key watches that satisfy [keep]; a key left with none is cancelled. */
        fun retainPaths(keep: (Path) -> Boolean) {
            keys.entries.toList().forEach { (key, path) ->
                val retained = (aliases[key] ?: setOf(path)).filterTo(mutableSetOf()) {
                    keep(it.toAbsolutePath().normalize())
                }
                if (retained.isEmpty()) {
                    keys.remove(key)
                    aliases.remove(key)
                    key.cancel()
                } else {
                    keys[key] = retained.first()
                    aliases[key] = retained
                }
            }
        }

        /** Registers [directory], recording it as an alias when the service returns a key it already issued. */
        fun register(directory: Path) {
            val key = directory.register(
                service,
                StandardWatchEventKinds.ENTRY_MODIFY,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_DELETE,
            )
            val existing = aliases[key] ?: keys[key]?.let(::setOf).orEmpty()
            // setOf: a Path is Iterable<Path>, so `existing + directory` would add the path's name segments.
            aliases[key] = existing + setOf(directory)
            keys.putIfAbsent(key, directory)
        }

        override fun close() {
            // Claim cleanup before cancellation can reenter close() through job completion.
            val ownsCleanup = cleanupStarted.trySet()

            // The parent owns callbacks even before launch() returns their Job to the coordinator.
            scope.cancel()
            if (!ownsCleanup) return

            keys.keys.forEach { it.cancel() }
            keys.clear()
            aliases.clear()
            service.close()
        }
    }

    private sealed class PollResult {
        object Timeout : PollResult()
        object Interrupted : PollResult()
        data class Success(val watchKey: WatchKey) : PollResult()
    }

    @Synchronized
    override fun startWatching(projectDir: Path) {
        if (session.value?.isLoopActive == true) {
            logger.debug { "$logLabel build file watcher already active for project" }
            return
        }

        stopWatching()
        if (!coroutineScope.isActive) return
        val parentContext = coroutineScope.coroutineContext
        val changeScope = CoroutineScope(parentContext + SupervisorJob(parentContext[Job]))
        val changes = BuildFileChangeDebouncer(changeScope, dispatcher, debounceDelayMs, ::notifyBuildFileChanged)
        changeSession = ChangeSession(projectDir, changeScope, changes)
        var created: WatchSession? = null
        var started = false
        try {
            created = createSession(projectDir, changeScope, changes)
            session.set(created)
            reconcileDirectories(created)
            val job = created.scope.launch(Dispatchers.IO) { watchLoop(created) }
            created.job.set(job)
            job.invokeOnCompletion { closeSession(created) }
            started = true
            logger.info { "Started watching $logLabel build files in: $projectDir" }
        } catch (e: IOException) {
            logger.error(e) { "IO error starting $logLabel build file watcher" }
        } catch (e: UnsupportedOperationException) {
            logger.error(e) { "File watching not supported on this platform" }
        } finally {
            if (!started) {
                // Keep changeSession active so client didChangeWatchedFiles events still work
                // when native WatchService registration fails; only close a partially created WatchSession.
                created?.let { failed ->
                    session.update { if (it === failed) null else it }
                    closeSession(failed)
                }
            }
        }
    }

    @Synchronized
    override fun stopWatching() {
        val stopping = session.exchange(null)
        changeSession?.scope?.cancel()
        changeSession = null
        inputFence.set(null)
        if (stopping != null) closeSession(stopping)
        logger.info { "Stopped $logLabel build file watcher" }
    }

    private fun createSession(
        projectDir: Path,
        changeScope: CoroutineScope,
        changes: BuildFileChangeDebouncer,
    ): WatchSession {
        val service = FileSystems.getDefault().newWatchService()
        var handedOff = false
        try {
            val key = projectDir.register(
                service,
                StandardWatchEventKinds.ENTRY_MODIFY,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_DELETE,
            )
            val parentContext = changeScope.coroutineContext
            val scope = CoroutineScope(parentContext + SupervisorJob(parentContext[Job]))
            return WatchSession(service, scope, changes, ConcurrentHashMap(mapOf(key to projectDir)), projectDir)
                .also { handedOff = true }
        } finally {
            if (!handedOff) closeService(service)
        }
    }

    private fun closeSession(stopping: WatchSession) {
        closeService(stopping)
    }

    private fun closeService(service: Closeable) {
        try {
            service.close()
        } catch (e: IOException) {
            logger.warn(e) { "IO error closing $logLabel build file watcher" }
        }
    }

    @Suppress("TooGenericExceptionCaught", "LoopWithTooManyJumpStatements")
    private fun watchLoop(session: WatchSession) {
        try {
            while (session.scope.isActive) {
                val result = pollWatchKey(session.service)
                val shouldContinue = handlePollResult(result, session)
                if (!shouldContinue) {
                    break
                }
            }
        } catch (e: ClosedWatchServiceException) {
            if (session.scope.isActive) {
                logger.warn(e) { "Watch service closed unexpectedly" }
                throw e
            } else {
                logger.debug { "Watch service closed, terminating watch loop." }
            }
        } catch (e: IOException) {
            logger.error(e) { "IO error in $logLabel build file watch loop" }
        } catch (e: Exception) {
            logger.error(e) { "Unexpected error in $logLabel build file watch loop" }
        }
    }

    private fun pollWatchKey(watchService: WatchService): PollResult = try {
        val watchKey = watchService.poll(1, TimeUnit.SECONDS)
        if (watchKey == null) {
            PollResult.Timeout
        } else {
            PollResult.Success(watchKey)
        }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        logger.debug { "Watch service interrupted" }
        PollResult.Interrupted
    }

    private fun handlePollResult(result: PollResult, session: WatchSession): Boolean = when (result) {
        PollResult.Interrupted -> false
        PollResult.Timeout -> true
        is PollResult.Success -> handleWatchKey(result.watchKey, session)
    }

    private fun handleWatchKey(watchKey: WatchKey, session: WatchSession): Boolean {
        val directories = synchronized(this) {
            session.aliases[watchKey] ?: session.keys[watchKey]?.let(::setOf)
        }
        if (directories.isNullOrEmpty()) {
            // Expected after reconcile dropped a dead key that still had queued events; the parent's event refreshes.
            logger.debug { "Unknown watch key, skipping events" }
            watchKey.reset()
            return true
        }
        watchKey.pollEvents().forEach { event ->
            directories.forEach { directory -> processWatchEvent(event, directory, session) }
        }
        val stillValid = watchKey.reset()
        if (!stillValid) {
            logger.warn { "Watch key no longer valid for: $directories" }
            // Same monitor as reconcileDirectories so a recreated directory is never lost between the two.
            synchronized(this) {
                session.keys.remove(watchKey)
                session.aliases.remove(watchKey)
            }
            // The directory may already exist again (e.g. a branch switch); watch it again if still desired.
            reconcileDirectories(session)
        }
        return stillValid || session.keys.isNotEmpty()
    }

    internal fun processWatchEvent(event: WatchEvent<*>, projectDir: Path, session: WatchSession) {
        val root = session.root ?: projectDir
        val kind = event.kind()
        if (kind == StandardWatchEventKinds.OVERFLOW) {
            if (session.root == null || projectDir.toAbsolutePath().normalize() in desiredDirectories(root)) {
                session.changes.submit(root, "watch overflow")
            }
            return
        }
        val filename = event.context() as? Path ?: return
        val fullPath = projectDir.resolve(filename).toAbsolutePath().normalize()
        val expected = expectedInputs(root)
        if (fullPath in expected) {
            if (kind == StandardWatchEventKinds.ENTRY_DELETE || fullPath.exists()) {
                session.changes.submit(root, filename.name)
            }
        } else if (kind in setOf(StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE) &&
            fullPath in desiredDirectories(root)
        ) {
            // A key follows its directory's inode: after `mv dir dir.bak && mkdir dir` the old key stays valid yet
            // watches the moved directory, so forget whatever claimed this path before registering it again.
            synchronized(this) { session.retainPaths { it != fullPath } }
            reconcileDirectories(session)
            session.changes.submit(root, filename.name)
        }
    }

    private fun expectedInputs(root: Path): Set<Path> {
        val normalizedRoot = root.toAbsolutePath().normalize()
        val result = (patterns.rootFileNames + patterns.rootRelativeInputs).mapTo(mutableSetOf()) {
            normalizedRoot.resolve(it).normalize()
        }
        val model = inputFence.value?.snapshot() ?: return result
        model.projectDirectories.forEach { directory ->
            val normalized = directory.toAbsolutePath().normalize()
            patterns.nestedRelativeInputs.forEach { relative -> result.add(normalized.resolve(relative).normalize()) }
        }
        model.buildScripts.forEach { result.add(it.toAbsolutePath().normalize()) }
        return result
    }

    private fun desiredDirectories(root: Path): Set<Path> {
        val normalizedRoot = root.toAbsolutePath().normalize()
        val result = mutableSetOf(normalizedRoot)
        expectedInputs(root).forEach { file ->
            var directory = file.parent
            while (directory != null && directory.startsWith(normalizedRoot)) {
                result.add(directory)
                if (directory == normalizedRoot) break
                directory = directory.parent
            }
            if (!file.startsWith(normalizedRoot)) file.parent?.let(result::add)
        }
        return result
    }

    /**
     * Recompute from the newest input snapshot while serialized with all other reconciliations.
     *
     * TODO(#2554): Bound the work per debounced batch; each create/delete event currently reconciles everything.
     */
    @Synchronized
    private fun reconcileDirectories(active: WatchSession) {
        val root = active.root ?: return
        if (session.value !== active) return
        val desired = desiredDirectories(root)
        active.dropInvalidKeys()
        active.retainPaths { it in desired }
        desired.forEach { directory ->
            if (java.nio.file.Files.isDirectory(directory) && !active.watches(directory)) {
                try {
                    active.register(directory)
                } catch (failure: IOException) {
                    logger.warn(failure) { "Could not watch build input directory: $directory" }
                } catch (failure: ClosedWatchServiceException) {
                    logger.debug(failure) { "Build input watcher closed during registration" }
                } catch (failure: UnsupportedOperationException) {
                    logger.warn(failure) { "Build input watching is unavailable: $directory" }
                }
            }
        }
    }

    override fun updateKnownInputs(inputs: KnownBuildInputs, fence: BuildInputFence, generation: Long) {
        if (!fence.install(generation, inputs)) return
        synchronized(this) {
            if (changeSession == null) return
            inputFence.set(fence)
            session.value?.let(::reconcileDirectories)
        }
    }

    /**
     * Runs the consumer callback at the IO boundary while preserving cancellation.
     *
     * @param projectDir The project directory path to pass to the callback.
     * @param filenameStr The filename string for error logging.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun notifyBuildFileChanged(projectDir: Path, filenameStr: String) {
        try {
            onBuildFileChanged(projectDir)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "$logLabel build file change handling failed for $filenameStr" }
        }
    }

    override fun isWatching(): Boolean = session.value?.isLoopActive == true

    @Synchronized
    override fun onFileChanged(path: Path) {
        val active = changeSession ?: return
        val normalized = path.toAbsolutePath().normalize()
        if (normalized in expectedInputs(active.root)) {
            active.changes.submit(active.root, path.fileName?.toString() ?: return)
        }
    }
}
