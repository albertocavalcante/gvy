// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.albertocavalcante.gvy.build.gradle.GradleConnectionPool
import com.github.albertocavalcante.gvy.concurrent.Counter
import com.github.albertocavalcante.gvy.gls.GroovyLanguageServer
import com.github.albertocavalcante.gvy.gls.services.DocumentAnalysisLanguageClient
import com.github.albertocavalcante.gvy.gls.transport.lsp4j.registerStatusNotificationAdapter
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.jsonrpc.Launcher
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private val logger = KotlinLogging.logger {}
private const val DEFAULT_PORT = 8080
private const val ACCEPT_BACKLOG = 50
private const val SOCKET_CLIENT_THREADS = 10
private const val SOCKET_WORKER_KEEP_ALIVE_SECONDS = 60L
private const val EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS = 5L
private const val SOCKET_SESSION_SHUTDOWN_TIMEOUT_SECONDS = 15L

/** Logged once per language-server process that was started without `--trust-from-client`. */
internal const val NO_TRUST_SOURCE_NOTICE =
    "No trust source is configured (--trust-from-client was not given): build import is disabled. " +
        "Start the server with --trust-from-client and send authority.execution=\"granted\" to import builds."

private fun logWithoutTrustSource(trustFromClient: Boolean) {
    if (!trustFromClient) logger.info { NO_TRUST_SOURCE_NOTICE }
}

/**
 * Binds the socket-mode listener. Defaults to the loopback interface so the server (which can read
 * workspace files and run build tooling) is not exposed to the network unless explicitly requested.
 *
 * "Loopback" here is the JVM's loopback address, normally IPv4 `127.0.0.1`. A single listener cannot serve
 * both families, so IPv6-only clients must be given an explicit `--host ::1`.
 *
 * @throws java.net.UnknownHostException if [host] cannot be resolved
 */
internal fun bindServerSocket(port: Int, host: String? = null): ServerSocket {
    val address = if (host == null) InetAddress.getLoopbackAddress() else InetAddress.getByName(host)
    if (!address.isLoopbackAddress) {
        logger.warn {
            "Binding to non-loopback address $address exposes the unauthenticated language server to the network"
        }
    }
    return ServerSocket(port, ACCEPT_BACKLOG, address)
}

/**
 * Runs the Groovy Language Server in either stdio or socket mode.
 */
class LspCommand internal constructor(
    private val startStdio: ((bspEnabled: Boolean, trustFromClient: Boolean) -> Unit)?,
) : CliktCommand(name = "lsp") {
    constructor() : this(null)

    override fun help(context: Context) = "Run the language server"

    private val mode by argument()
        .default("stdio")

    private val port by option("-p", "--port")
        .int()
        .default(DEFAULT_PORT)

    private val host by option("--host", help = "Address to bind in socket mode (default: loopback only)")

    /** Set by the entry points below; the root command's flag, see [BuildServerOptions]. */
    private var useBsp = false

    /** Set by the entry points below; whether the client speaks the trust protocol (`--trust-from-client`). */
    private var useTrustFromClient = false

    override fun run() {
        when (mode) {
            "stdio" -> {
                val bsp = bspEnabled()
                val trust = trustFromClient()
                startStdio?.invoke(bsp, trust) ?: runStdio(bsp, trust)
            }
            "socket" -> runSocket(port, host, bspEnabled(), trustFromClient())
            else -> {
                echo("Unknown mode: $mode. Use 'stdio' or 'socket'.", err = true)
                throw ProgramResult(1)
            }
        }
    }

    /**
     * Runs the LSP server in stdio mode.
     * Made internal so GlsCommand can call it directly without going through Clikt parsing.
     */
    internal fun runStdio(bspEnabled: Boolean = false, trustFromClient: Boolean = false) {
        useBsp = bspEnabled
        useTrustFromClient = trustFromClient
        val input = System.`in`
        val output = System.out

        // Redirect System.out to System.err IMMEDIATELY to prevent pollution of LSP messages
        System.setOut(System.err)
        logWithoutTrustSource(trustFromClient)

        logger.info { "Starting Groovy Language Server in stdio mode" }
        startServer(input, output)
    }

    internal fun runSocket(
        port: Int,
        host: String? = null,
        bspEnabled: Boolean = false,
        trustFromClient: Boolean = false,
    ) {
        useBsp = bspEnabled
        useTrustFromClient = trustFromClient
        logWithoutTrustSource(trustFromClient)
        try {
            bindServerSocket(port, host).use { serverSocket ->
                try {
                    serveSocket(serverSocket)
                } finally {
                    GradleConnectionPool.shutdown()
                }
            }
        } catch (e: IOException) {
            logger.error(e) {
                when (e) {
                    is UnknownHostException -> "Invalid --host '$host': cannot resolve address"
                    is BindException -> "Failed to bind to port $port (port may be in use)"
                    else -> "IO error starting server"
                }
            }
            throw ProgramResult(1)
        }
    }

    internal fun serveSocket(serverSocket: ServerSocket) {
        val clientExecutor = createSocketClientExecutor()
        val shutdownHook = addShutdownHook(serverSocket)
        try {
            logger.info { "Listening on ${serverSocket.inetAddress}:${serverSocket.localPort}..." }
            acceptConnections(serverSocket, clientExecutor)
        } finally {
            removeShutdownHookQuietly(shutdownHook)
            shutdownExecutor(clientExecutor)
        }
    }

    private fun createSocketClientExecutor(): ExecutorService {
        val threadId = Counter()
        return ThreadPoolExecutor(
            0,
            SOCKET_CLIENT_THREADS,
            SOCKET_WORKER_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { task ->
                Thread(task, "gls-socket-worker-${threadId.increment()}").apply { isDaemon = true }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )
    }

    private fun shutdownExecutor(executor: ExecutorService) {
        try {
            logger.info { "Shutting down client executor" }
            executor.shutdown()
            if (!executor.awaitTermination(EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                logger.warn { "Executor did not terminate in time, forcing shutdown" }
                executor.shutdownNow()
            }
        } catch (e: InterruptedException) {
            logger.error(e) { "Interrupted while shutting down executor" }
            executor.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }

    private fun addShutdownHook(serverSocket: ServerSocket): Thread {
        val hook = Thread {
            try {
                serverSocket.close()
                logger.info { "Server socket closed" }
            } catch (e: IOException) {
                logger.error(e) { "Error closing server socket" }
            }
        }
        Runtime.getRuntime().addShutdownHook(hook)
        return hook
    }

    private fun removeShutdownHookQuietly(hook: Thread) {
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }.let {}
    }

    private fun acceptConnections(serverSocket: ServerSocket, clientExecutor: ExecutorService) {
        while (!serverSocket.isClosed) {
            try {
                val socket = serverSocket.accept()
                logger.info { "Client connected from ${socket.inetAddress}" }
                handleClientConnection(socket, clientExecutor)
            } catch (e: IOException) {
                if (!serverSocket.isClosed) {
                    logger.error(e) { "Error accepting connection" }
                }
            }
        }
    }

    private fun handleClientConnection(socket: Socket, clientExecutor: ExecutorService) {
        try {
            clientExecutor.submit {
                val originalName = Thread.currentThread().name
                Thread.currentThread().name = "gls-client-${socket.inetAddress}"
                try {
                    socket.use {
                        try {
                            startServer(
                                it.getInputStream(),
                                it.getOutputStream(),
                                exitJvmOnExit = false,
                                onExit = { runCatching { it.close() }.let {} },
                            )
                        } catch (e: IOException) {
                            logger.error(e) { "Error handling client connection" }
                        }
                    }
                } finally {
                    Thread.currentThread().name = originalName
                }
            }
        } catch (e: RejectedExecutionException) {
            logger.warn(e) { "Rejected client connection (at capacity or shutting down); closing socket" }
            runCatching { socket.close() }.let {}
        }
    }

    internal fun startServer(
        input: InputStream,
        output: OutputStream,
        exitJvmOnExit: Boolean = true,
        onExit: () -> Unit = {},
    ) {
        // In socket mode one JVM serves many clients, so a client's `exit` or `shutdown` must not end the
        // process or tear down process-global pools shared by other sessions.
        val server = if (exitJvmOnExit) {
            GroovyLanguageServer(
                bspEnabled = useBsp,
                trustFromClient = useTrustFromClient,
                shutdownSharedPools = true,
            )
        } else {
            GroovyLanguageServer(
                exitProcess = { onExit() },
                bspEnabled = useBsp,
                trustFromClient = useTrustFromClient,
                shutdownSharedPools = false,
            )
        }
        runServerSession(server, input, output, exitJvmOnExit)
    }

    internal fun runServerSession(
        server: GroovyLanguageServer,
        input: InputStream,
        output: OutputStream,
        exitJvmOnExit: Boolean,
    ) {
        val launcher = Launcher.Builder<DocumentAnalysisLanguageClient>()
            .setLocalService(server)
            .setRemoteInterface(DocumentAnalysisLanguageClient::class.java)
            .setInput(input)
            .setOutput(output)
            .configureGson(::registerStatusNotificationAdapter)
            .create()

        val client = launcher.remoteProxy
        server.connect(client)

        logger.info { "Language Server initialized and listening" }
        try {
            launcher.startListening().get()
        } catch (e: ExecutionException) {
            logger.warn(e.cause ?: e) { "Reading client input failed" }
        } catch (e: InterruptedException) {
            logger.debug(e) { "Client listener interrupted" }
            Thread.currentThread().interrupt()
        } finally {
            // In socket mode each client owns its own GroovyLanguageServer instance; always tear down its
            // session resources when the socket closes, even if the client disconnected without `shutdown`.
            if (!exitJvmOnExit) {
                shutdownSocketSession(server)
            }
        }

        // The input ended without `exit`, so the client is gone. In stdio mode this process exists only for that
        // client, so leave now. Returning instead kept the JVM alive until lsp4j's default cached thread pool retired
        // its idle non-daemon threads, 60 seconds later (gvy#2701).
        if (exitJvmOnExit) {
            server.onClientInputClosed()
        }
    }

    private fun shutdownSocketSession(server: GroovyLanguageServer) {
        try {
            server.shutdown().get(SOCKET_SESSION_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            logger.warn(e) { "Socket client session shutdown timed out" }
        } catch (e: ExecutionException) {
            logger.warn(e.cause ?: e) { "Socket client session shutdown failed" }
        } catch (e: InterruptedException) {
            logger.warn(e) { "Interrupted while shutting down socket client session" }
            Thread.currentThread().interrupt()
        }
    }
}
