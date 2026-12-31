// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.bsp

import ch.epfl.scala.bsp4j.BuildClient
import ch.epfl.scala.bsp4j.BuildClientCapabilities
import ch.epfl.scala.bsp4j.BuildServer
import ch.epfl.scala.bsp4j.BuildTargetIdentifier
import ch.epfl.scala.bsp4j.DependencyModulesParams
import ch.epfl.scala.bsp4j.DependencyModulesResult
import ch.epfl.scala.bsp4j.DidChangeBuildTarget
import ch.epfl.scala.bsp4j.InitializeBuildParams
import ch.epfl.scala.bsp4j.LogMessageParams
import ch.epfl.scala.bsp4j.PublishDiagnosticsParams
import ch.epfl.scala.bsp4j.ShowMessageParams
import ch.epfl.scala.bsp4j.SourcesParams
import ch.epfl.scala.bsp4j.SourcesResult
import ch.epfl.scala.bsp4j.TaskFinishParams
import ch.epfl.scala.bsp4j.TaskProgressParams
import ch.epfl.scala.bsp4j.TaskStartParams
import ch.epfl.scala.bsp4j.WorkspaceBuildTargetsResult
import com.github.albertocavalcante.gvy.build.ExecutionPermit
import com.github.albertocavalcante.gvy.build.ProcessStartOptions
import com.github.albertocavalcante.gvy.build.ProcessStarts
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.jsonrpc.Launcher
import java.io.Closeable
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val BSP_VERSION = "2.1.0"
private const val CLIENT_NAME = "groovy-lsp"
private const val CLIENT_VERSION = "1.0.0"
private const val INIT_TIMEOUT_SEC = 60L
private const val REQUEST_TIMEOUT_SEC = 120L
private const val SHUTDOWN_TIMEOUT_SEC = 10L
private const val EXIT_GRACE_MILLIS = 3_000L

/**
 * BSP client for communicating with build servers (bazel-bsp, sbt, Mill).
 */
class BspClient(private val connection: BspConnectionDetails, private val workspaceRoot: Path) : Closeable {

    private val logger = KotlinLogging.logger {}
    private var process: Process? = null
    private var server: BuildServer? = null
    private var launcherExecutor: ExecutorService? = null
    private var initialized = false

    fun connect(permit: ExecutionPermit, onProgress: ((String) -> Unit)? = null): Boolean {
        onProgress?.invoke("Starting ${connection.name}...")
        return runCatching {
            startProcess(permit)
            initialize(onProgress)
            true
        }.onFailure { e ->
            if (e is InterruptedException) Thread.currentThread().interrupt()
            logger.error(e) { "Failed to connect to BSP server: ${e.message}" }
            close()
        }.getOrDefault(false)
    }

    fun workspaceBuildTargets(): WorkspaceBuildTargetsResult? = runCatching {
        requireInitialized()
        server?.workspaceBuildTargets()?.get(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS)
    }.onFailure {
        if (it is InterruptedException) Thread.currentThread().interrupt()
        logger.error(it) { "Failed to get build targets: ${it.message}" }
    }.getOrNull()

    fun buildTargetSources(targetIds: List<BuildTargetIdentifier>): SourcesResult? {
        if (targetIds.isEmpty()) return SourcesResult(emptyList())
        return runCatching {
            requireInitialized()
            server?.buildTargetSources(SourcesParams(targetIds))?.get(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS)
        }.onFailure {
            if (it is InterruptedException) Thread.currentThread().interrupt()
            logger.error(it) { "Failed to get sources: ${it.message}" }
        }.getOrNull()
    }

    fun buildTargetDependencyModules(targetIds: List<BuildTargetIdentifier>): DependencyModulesResult? {
        if (targetIds.isEmpty()) return DependencyModulesResult(emptyList())
        return runCatching {
            requireInitialized()
            server?.buildTargetDependencyModules(DependencyModulesParams(targetIds))
                ?.get(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS)
        }.onFailure {
            if (it is InterruptedException) Thread.currentThread().interrupt()
            logger.error(it) { "Failed to get dependencies: ${it.message}" }
        }.getOrNull()
    }

    override fun close() {
        // Snapshot descendants first: a wrapper script may fork the real server.
        val descendants = process?.descendants()?.toList().orEmpty()
        val sentExit = initialized
        runCatching {
            if (initialized) {
                server?.buildShutdown()?.get(SHUTDOWN_TIMEOUT_SEC, TimeUnit.SECONDS)
                server?.onBuildExit()
            }
        }.onFailure {
            if (it is InterruptedException) Thread.currentThread().interrupt()
            logger.warn { "Error during BSP shutdown: ${it.message}" }
        }
        // No build/exit was sent when initialization never completed, so waiting for a voluntary exit is pointless.
        process?.let { terminateProcessTree(it, descendants, if (sentExit) EXIT_GRACE_MILLIS else 0L) }
        launcherExecutor?.shutdownNow()
        launcherExecutor = null
        process = null
        server = null
        initialized = false
    }

    private fun startProcess(permit: ExecutionPermit) {
        logger.info { "Starting BSP server: ${connection.argv.joinToString(" ")}" }

        // ProcessStarts refuses a connection whose program is a Windows batch file.
        val newProcess = ProcessStarts.start(
            permit,
            connection.argv,
            ProcessStartOptions(workingDirectory = workspaceRoot),
        )
        this.process = newProcess

        // Drain stderr on a dedicated daemon thread instead of pinning ForkJoinPool.commonPool().
        Thread(
            {
                runCatching {
                    newProcess.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { logger.warn { "[BSP stderr] $it" } }
                    }
                }.let {}
            },
            "bsp-client-${connection.name}-stderr",
        ).apply { isDaemon = true }.start()

        val executor = Executors.newCachedThreadPool { task ->
            Thread(task, "bsp-client-${connection.name}-rpc").apply { isDaemon = true }
        }
        this.launcherExecutor = executor

        val launcher = Launcher.Builder<BuildServer>()
            .setRemoteInterface(BuildServer::class.java)
            .setInput(newProcess.inputStream)
            .setOutput(newProcess.outputStream)
            .setLocalService(ClientHandler())
            .setExecutorService(executor)
            .create()

        server = launcher.remoteProxy
        launcher.startListening()
        logger.info { "BSP server process started" }
    }

    private fun initialize(onProgress: ((String) -> Unit)?) {
        onProgress?.invoke("Initializing ${connection.name}...")

        val params = InitializeBuildParams(
            CLIENT_NAME,
            CLIENT_VERSION,
            BSP_VERSION,
            workspaceRoot.toUri().toString(),
            BuildClientCapabilities(listOf("groovy", "java")),
        )

        val result = server?.buildInitialize(params)?.get(INIT_TIMEOUT_SEC, TimeUnit.SECONDS)
            ?: error("BSP server returned null for initialize")

        logger.info { "BSP initialized: ${result.displayName ?: connection.name} v${result.version ?: "?"}" }
        server?.onBuildInitialized()
        initialized = true
        onProgress?.invoke("${connection.name} ready")
    }

    private fun requireInitialized() {
        check(initialized) { "BSP client not initialized. Call connect() first." }
    }

    private inner class ClientHandler : BuildClient {
        override fun onBuildShowMessage(params: ShowMessageParams) {
            logger.info { "[BSP] ${params.message}" }
        }

        override fun onBuildLogMessage(params: LogMessageParams) {
            logger.debug { "[BSP] ${params.message}" }
        }

        override fun onBuildPublishDiagnostics(params: PublishDiagnosticsParams) = Unit

        override fun onBuildTargetDidChange(params: DidChangeBuildTarget) {
            logger.info { "[BSP] Build targets changed" }
        }

        override fun onBuildTaskStart(params: TaskStartParams) {
            logger.debug { "[BSP] Task started: ${params.message ?: params.taskId.id}" }
        }

        override fun onBuildTaskProgress(params: TaskProgressParams) {
            logger.debug { "[BSP] Progress: ${params.message ?: ""}" }
        }

        override fun onBuildTaskFinish(params: TaskFinishParams) {
            logger.debug { "[BSP] Task finished: ${params.message ?: params.taskId.id}" }
        }
    }
}

/**
 * Gives [process] up to [graceMillis] to exit on its own after `build/exit`, then force-kills it and
 * every still-alive process in [descendants].
 */
internal fun terminateProcessTree(process: Process, descendants: List<ProcessHandle>, graceMillis: Long) {
    val exited = try {
        process.waitFor(graceMillis, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
    // Union with a fresh snapshot: a wrapper may have forked after the early one (empty once the parent is gone).
    val tree = (descendants + process.descendants().toList()).distinct()
    if (!exited) process.destroyForcibly()
    tree.filter { it.isAlive }.forEach { it.destroyForcibly() }
}
