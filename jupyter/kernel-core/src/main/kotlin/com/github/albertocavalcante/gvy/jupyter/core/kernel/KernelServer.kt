// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jupyter.core.kernel

import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.jupyter.core.handlers.ExecuteHandler
import com.github.albertocavalcante.gvy.jupyter.core.handlers.HeartbeatHandler
import com.github.albertocavalcante.gvy.jupyter.core.handlers.KernelInfoHandler
import com.github.albertocavalcante.gvy.jupyter.core.handlers.MessageHandler
import com.github.albertocavalcante.gvy.jupyter.core.handlers.ShutdownHandler
import com.github.albertocavalcante.gvy.jupyter.core.protocol.ConnectionFile
import com.github.albertocavalcante.gvy.jupyter.core.protocol.MessageType
import com.github.albertocavalcante.gvy.jupyter.core.security.HmacSigner
import com.github.albertocavalcante.gvy.jupyter.core.zmq.JupyterConnection
import com.github.albertocavalcante.gvy.jupyter.core.zmq.WireMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import org.zeromq.ZMQ
import java.io.Closeable

/**
 * Main kernel server that polls sockets and dispatches messages.
 *
 * Uses ZMQ.Poller to monitor Shell, Control, and Heartbeat sockets,
 * dispatching incoming messages to appropriate handlers.
 */
class KernelServer(
    private val connection: JupyterConnection,
    val handlers: List<MessageHandler>,
    private val heartbeatHandler: HeartbeatHandler,
) : Closeable {
    private val logger = KotlinLogging.logger {}

    private val stopRequested = OnceFlag()

    /** True until [shutdown] is called; the polling loop stops at its next check. */
    val isRunning: Boolean
        get() = !stopRequested.isSet

    /**
     * Find a handler that can process the given message type.
     */
    fun findHandler(msgType: MessageType): MessageHandler? = handlers.find { it.canHandle(msgType) }

    /**
     * Run the main polling loop.
     *
     * Polls Shell, Control, and Heartbeat sockets and dispatches messages.
     */
    fun run() {
        logger.info { "Starting kernel server main loop" }

        connection.bind()

        val poller = connection.createPoller(SOCKET_COUNT)
        try {
            poller.register(connection.shellSocket, ZMQ.Poller.POLLIN)
            poller.register(connection.controlSocket, ZMQ.Poller.POLLIN)
            poller.register(connection.heartbeatSocket, ZMQ.Poller.POLLIN)

            while (isRunning) {
                if (!pollOnce(poller)) break
            }
        } finally {
            poller.close()
            logger.info { "Kernel server stopped" }
        }
    }

    private fun pollOnce(poller: ZMQ.Poller): Boolean {
        val pollResult = poller.poll(POLL_TIMEOUT_MS)
        if (pollResult == -1) {
            return isRunning
        }

        // Handle heartbeat (highest priority for liveness)
        if (poller.pollin(HEARTBEAT_INDEX)) {
            heartbeatHandler.handleOnce()
        }

        // Handle control messages (shutdown, interrupt)
        if (poller.pollin(CONTROL_INDEX)) {
            handleSocketMessage(connection.controlSocket, "control")
        }

        // Handle shell messages (execute, kernel_info)
        if (poller.pollin(SHELL_INDEX)) {
            handleSocketMessage(connection.shellSocket, "shell")
        }
        return true
    }

    /**
     * Stop the server gracefully.
     */
    fun shutdown() {
        logger.info { "Shutdown requested" }
        stopRequested.set()
    }

    override fun close() {
        shutdown()
        connection.close()
    }

    private fun handleSocketMessage(socket: ZMQ.Socket, socketName: String) {
        logger.debug { "Received message on $socketName socket" }

        // Receive frames with strict count and total-byte caps so pre-auth multipart floods cannot OOM the kernel.
        val frames = mutableListOf<ByteArray>()
        var totalBytes = 0L
        var oversized = false
        var more = true
        while (more) {
            val frame = socket.recv(ZMQ.DONTWAIT) ?: break
            more = socket.hasReceiveMore()
            if (!oversized) {
                totalBytes += frame.size
                if (frames.size >= MAX_FRAMES_PER_MESSAGE || totalBytes > MAX_TOTAL_MESSAGE_BYTES) {
                    oversized = true
                    frames.clear()
                } else {
                    frames.add(frame)
                }
            }
        }

        if (oversized) {
            logger.warn { "Dropping oversized multipart message on $socketName (bytes=$totalBytes)" }
            return
        }

        if (frames.isEmpty()) {
            logger.debug { "No frames received on $socketName" }
            return
        }

        logger.debug { "Received ${frames.size} frames on $socketName" }
        dispatchFrames(frames, socketName)
    }

    /**
     * Parse, authenticate and dispatch one multipart message.
     *
     * Messages whose HMAC signature does not match are dropped before any handler runs.
     * Authentication is skipped only when the connection file carries an empty key.
     */
    internal fun dispatchFrames(frames: List<ByteArray>, socketName: String) {
        try {
            // Parse wire message
            val wireMessage = WireMessage.fromFrames(frames)

            if (!wireMessage.hasValidSignature(connection.signer)) {
                logger.warn { "Dropping message on $socketName: invalid HMAC signature" }
                return
            }

            // Convert to JupyterMessage
            val jupyterMessage = wireMessage.toJupyterMessage()

            val msgType = jupyterMessage.header.msgType
            logger.info { "Received message type: $msgType on $socketName" }

            // Find handler
            val messageType = MessageType.fromValue(msgType)
            if (messageType == null) {
                logger.warn { "Unknown message type: $msgType" }
                return
            }

            val handler = findHandler(messageType)
            if (handler == null) {
                logger.warn { "No handler for message type: $messageType" }
                return
            }

            // Dispatch to handler
            logger.debug { "Dispatching $messageType to ${handler::class.simpleName}" }
            handler.handle(jupyterMessage, connection)
            logger.debug { "Handler completed for $messageType" }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            logger.error(e) { "Error processing message on $socketName: ${e.message}" }
        }
    }

    companion object {
        private const val SOCKET_COUNT = 3
        private const val POLL_TIMEOUT_MS = 100L
        private const val SHELL_INDEX = 0
        private const val CONTROL_INDEX = 1
        private const val HEARTBEAT_INDEX = 2
        private const val MAX_FRAMES_PER_MESSAGE = 64
        private const val MAX_TOTAL_MESSAGE_BYTES = 32L * 1024 * 1024

        /**
         * Create a KernelServer with default handlers.
         */
        fun create(
            config: ConnectionFile,
            signer: HmacSigner,
            executor: com.github.albertocavalcante.gvy.jupyter.core.kernel.core.KernelExecutor,
        ): KernelServer {
            val connection = JupyterConnection(config, signer)
            val heartbeatHandler = HeartbeatHandler(connection.heartbeatSocket)
            val onShutdown = SharedValue<(() -> Unit)?>(null)

            val handlers = listOf(
                KernelInfoHandler(),
                ExecuteHandler(executor),
                ShutdownHandler { onShutdown.value?.invoke() },
            )

            return KernelServer(connection, handlers, heartbeatHandler).also { server ->
                onShutdown.set { server.shutdown() }
            }
        }
    }
}
