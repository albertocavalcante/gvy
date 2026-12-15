// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.ExecutionPermit
import com.github.albertocavalcante.gvy.concurrent.Counter
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import io.github.oshai.kotlinlogging.KotlinLogging
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import java.io.File
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

private const val SWEEP_INTERVAL_SECONDS = 60L

/**
 * The language server's pool of Gradle project connections, which connects through the Tooling API. Every member
 * forwards to one [ProjectConnectionPool], which documents the contract; tests build pools of their own instead of
 * sharing this one.
 */
object GradleConnectionPool {
    private val pool = ProjectConnectionPool(connect = ::createConnection)
    private val openedConnections = Counter()

    fun configure(newSettings: GradleDaemonSettings) = pool.configure(newSettings)

    /**
     * The only way to the real Tooling API connections. The [permit] is the proof that [ExecutionGate] allowed
     * execution for the session that asks; the pool itself no longer offers connections to anyone else.
     */
    @Suppress("UNUSED_PARAMETER") // The parameter is the proof; nothing is read from it.
    fun permitted(permit: ExecutionPermit): LeasingConnectionFactory = pool

    fun closeConnection(projectDir: Path) = pool.closeConnection(projectDir)

    fun shutdown() = pool.shutdown()

    fun getActiveConnectionCount(): Int = pool.getActiveConnectionCount()

    fun getStats(): String = pool.getStats()

    /**
     * The number of Tooling API connections ever opened, pooled or private. For diagnostics and tests; never reset.
     */
    fun getOpenedConnectionCount(): Long = openedConnections.value

    /**
     * Creates a new optimized Gradle connection for the project directory.
     */
    private fun createConnection(projectDir: Path, gradleUserHomeDir: Path?): ProjectConnection {
        val projectFile = projectDir.toFile()

        require(projectFile.exists() && projectFile.isDirectory) {
            "Project directory does not exist: $projectDir"
        }

        val connector = GradleConnector.newConnector()
            .forProjectDirectory(projectFile)

        if (gradleUserHomeDir != null) {
            connector.useGradleUserHomeDir(gradleUserHomeDir.toFile())
        }

        openedConnections.increment()
        return connector.connect()
    }
}

/**
 * Manages a pool of Gradle project connections for improved performance.
 * Reuses existing connections and provides warm-up capabilities to reduce
 * cold start times when resolving dependencies.
 *
 * Connections unused for [GradleDaemonSettings.connectionIdleTimeout] are closed by a background sweep (and all of
 * them on [shutdown]). Closing a connection drops the client-side Tooling API state only; the daemon's own lifetime
 * is bounded by the idle timeout the resolver passes with each operation.
 *
 * @param connect opens a connection for a project directory and an optional Gradle user home
 */
internal class ProjectConnectionPool(
    private val connect: (projectDir: Path, gradleUserHomeDir: Path?) -> ProjectConnection,
) : LeasingConnectionFactory {
    private data class ConnectionKey(val projectDir: Path, val gradleUserHomeDir: Path?)

    private val settings = SharedValue(GradleDaemonSettings())

    // Thread-safe cache of project directories (and optional user home) to their connections
    private val connections = IdleReleasingCache<ConnectionKey, ProjectConnection>(
        create = { key ->
            logger.debug {
                "Creating new Gradle connection for: ${key.projectDir} " +
                    "(userHome=${key.gradleUserHomeDir?.fileName ?: "default"})"
            }
            connect(key.projectDir, key.gradleUserHomeDir)
        },
        closeValue = ::closeQuietly,
        clockNanos = System::nanoTime,
        idleTimeout = { settings.value.connectionIdleTimeout },
    )

    private var sweeper: ScheduledExecutorService? = null

    /** Whether the idle sweep is scheduled. */
    @get:Synchronized
    val isSweeping: Boolean get() = sweeper != null

    /** Applies [newSettings]; only the connection idle timeout is used here, and it applies from the next sweep. */
    fun configure(newSettings: GradleDaemonSettings) {
        settings.set(newSettings)
        logger.info { "Gradle daemon settings: $newSettings" }
    }

    /**
     * Gets or creates a Gradle project connection for the given directory.
     * Reuses existing connections for better performance.
     *
     * The connection may be closed by the idle sweep once unused; callers that run long operations should prefer
     * [acquire], which keeps it open for the duration.
     *
     * @param projectDir The project directory to connect to
     * @param gradleUserHomeDir Optional Gradle user home directory to isolate from user init scripts
     * @return A connected ProjectConnection
     * @throws IllegalStateException after [shutdown]
     */
    override fun getConnection(projectDir: Path, gradleUserHomeDir: File?): ProjectConnection {
        ensureSweeper()
        val connection = connections.get(keyOf(projectDir, gradleUserHomeDir))
        return checkNotNull(connection) { "Gradle connection pool is shut down" }
    }

    /**
     * Borrows a pooled connection until the lease is closed. After [shutdown] the pool no longer retains anything:
     * the lease wraps a private connection that is closed with the lease, and the sweeper is not restarted.
     *
     * The cache makes that choice under the lock that [shutdown] takes to close it. So an acquire that races a
     * shutdown either pools its connection before shutdown closes it, or gets a private one; nothing stays pooled.
     */
    override fun acquire(projectDir: Path, gradleUserHomeDir: File?): ConnectionLease {
        ensureSweeper()
        val lease = connections.acquire(keyOf(projectDir, gradleUserHomeDir))
        return ConnectionLease(lease.value) { lease.close() }
    }

    private fun keyOf(projectDir: Path, gradleUserHomeDir: File?) = ConnectionKey(
        projectDir = projectDir.toAbsolutePath().normalize(),
        gradleUserHomeDir = gradleUserHomeDir?.toPath()?.toAbsolutePath()?.normalize(),
    )

    /**
     * Starts the sweeper unless it runs or the cache is closed. [shutdown] closes the cache and then takes this
     * monitor to stop the sweeper again, so a call that starts one does so before that stop, and any later call finds
     * the cache closed.
     */
    @Synchronized
    private fun ensureSweeper() {
        if (sweeper != null || connections.isClosed) return
        sweeper = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "gradle-connection-idle-sweep").apply { isDaemon = true }
        }.also { executor ->
            executor.scheduleWithFixedDelay(
                {
                    runCatching { connections.releaseIdle() }
                        .onFailure { logger.warn(it) { "Idle Gradle connection sweep failed" } }
                },
                SWEEP_INTERVAL_SECONDS,
                SWEEP_INTERVAL_SECONDS,
                TimeUnit.SECONDS,
            )
        }
    }

    @Synchronized
    private fun stopSweeper() {
        sweeper?.shutdownNow()
        sweeper = null
    }

    /**
     * Closes a specific connection and removes it from the pool.
     *
     * @param projectDir The project directory whose connection to close
     */
    fun closeConnection(projectDir: Path) {
        val normalizedProjectDir = projectDir.toAbsolutePath().normalize()
        connections.remove { it.projectDir == normalizedProjectDir }
    }

    @Suppress("TooGenericExceptionCaught") // closing must never throw: a failure may not strand other entries
    private fun closeQuietly(key: ConnectionKey, connection: ProjectConnection) {
        try {
            connection.close()
            logger.debug { "Closed Gradle connection for: ${key.projectDir}" }
        } catch (e: GradleConnectionException) {
            logger.warn { "Gradle connection error while closing for ${key.projectDir}: ${e.message}" }
        } catch (e: IllegalStateException) {
            logger.warn { "Illegal state while closing connection for ${key.projectDir}: ${e.message}" }
        } catch (e: RuntimeException) {
            // For example an UncheckedException from a Tooling API executor interrupted during shutdown.
            logger.warn(e) { "Failed to close Gradle connection for ${key.projectDir}" }
        }
    }

    /**
     * Closes all connections and clears the pool, and stops the sweeper. Should be called during shutdown. Afterwards
     * [getConnection] throws and [acquire] hands out connections that are closed with their lease.
     */
    fun shutdown() {
        logger.info { "Shutting down Gradle connection pool (${connections.size} connections)" }

        // Stop the sweep first, so a close that blocks on a leased connection does not keep it running. Stop it again
        // after the close: a call that found the cache open may have started one meanwhile, and now none can start.
        stopSweeper()
        connections.close()
        stopSweeper()
        logger.info { "Gradle connection pool shutdown complete" }
    }

    /**
     * Gets the number of active connections in the pool.
     */
    fun getActiveConnectionCount(): Int = connections.size

    /**
     * Gets connection statistics for debugging.
     */
    fun getStats(): String {
        val projects = connections.keys.map { it.projectDir.fileName }
        return "GradleConnectionPool[connections=${connections.size}, projects=$projects]"
    }
}
