// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jupyter.core.zmq

import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.jupyter.core.protocol.ConnectionFile
import com.github.albertocavalcante.gvy.jupyter.core.security.HmacSigner
import io.github.oshai.kotlinlogging.KotlinLogging
import org.zeromq.SocketType
import org.zeromq.ZContext
import org.zeromq.ZMQ
import java.io.Closeable
import java.net.InetAddress

/**
 * Manages the ZMQ sockets for Jupyter communication.
 *
 * A Jupyter kernel communicates through 5 ZMQ sockets:
 * - Shell (ROUTER): Handles execute_request, kernel_info_request, etc.
 * - IOPub (PUB): Publishes stream output, execution results, status
 * - Control (ROUTER): Handles interrupt, shutdown (urgent messages)
 * - Stdin (ROUTER): Input requests (e.g., input() in Python/Groovy)
 * - Heartbeat (REP): Simple echo for liveness checking
 *
 * Inspired by kotlin-jupyter's socket architecture.
 */
class JupyterConnection(private val config: ConnectionFile, val signer: HmacSigner) : Closeable {
    private val logger = KotlinLogging.logger {}
    private val context = ZContext()
    private val socketLock = Any()
    private val createdSockets = mutableListOf<ZMQ.Socket>()
    private val boundFlag = OnceFlag()
    private val closedFlag = OnceFlag()

    // Socket instances (created lazily on first access)
    val shellSocket: ZMQ.Socket by lazy { createSocket(SocketType.ROUTER, "shell") }
    val iopubSocket: ZMQ.Socket by lazy { createSocket(SocketType.PUB, "iopub") }
    val controlSocket: ZMQ.Socket by lazy { createSocket(SocketType.ROUTER, "control") }
    val stdinSocket: ZMQ.Socket by lazy { createSocket(SocketType.ROUTER, "stdin") }
    val heartbeatSocket: ZMQ.Socket by lazy { createSocket(SocketType.REP, "heartbeat") }

    val isBound: Boolean
        get() = boundFlag.isSet

    val isClosed: Boolean
        get() = closedFlag.isSet

    /**
     * Bind all sockets to their configured ports.
     *
     * Uses port 0 in config to let ZMQ choose available ephemeral ports.
     * This is useful for testing. In production, Jupyter provides specific ports.
     */
    fun bind() {
        validateBindPolicy()
        logger.info { "Binding sockets..." }

        bindSocket(shellSocket, config.shellAddress(), "shell")
        bindSocket(iopubSocket, config.iopubAddress(), "iopub")
        bindSocket(controlSocket, config.controlAddress(), "control")
        bindSocket(stdinSocket, config.stdinAddress(), "stdin")
        bindSocket(heartbeatSocket, config.heartbeatAddress(), "heartbeat")

        boundFlag.set()
        logger.info { "All sockets bound successfully" }
    }

    internal fun validateBindPolicy() {
        require(config.transport in SUPPORTED_TRANSPORTS) {
            "Unsupported Jupyter transport '${config.transport}'; expected one of $SUPPORTED_TRANSPORTS"
        }
        if (config.transport == "tcp" && !isLoopbackHost(config.ip)) {
            require(config.isSigningEnabled()) {
                "Refusing to bind unsigned Jupyter kernel on non-loopback address '${config.ip}'"
            }
            logger.warn { "Binding Jupyter kernel on non-loopback address '${config.ip}' with HMAC authentication" }
        }
    }

    override fun close() {
        if (!closedFlag.trySet()) return

        logger.info { "Closing sockets..." }

        // Snapshot and clear under lock so concurrent creation/close cannot race on createdSockets.
        val socketsToClose = synchronized(socketLock) {
            createdSockets.asReversed().toList().also { createdSockets.clear() }
        }
        socketsToClose.forEach { runCatching { it.close() }.let {} }

        context.close()
        logger.info { "All sockets closed" }
    }

    private fun createSocket(type: SocketType, name: String): ZMQ.Socket {
        logger.debug { "Creating $name socket" }
        return synchronized(socketLock) {
            context.createSocket(type).also { socket ->
                socket.setMaxMsgSize(MAX_ZMQ_MESSAGE_BYTES)
                createdSockets.add(socket)
            }
        }
    }

    /**
     * Create a ZMQ poller for monitoring sockets.
     */
    fun createPoller(size: Int): ZMQ.Poller = context.createPoller(size)

    internal fun resolveBindAddress(address: String): String = if (address.endsWith(":0")) {
        address.removeSuffix(":0") + ":*"
    } else {
        address
    }

    private fun bindSocket(socket: ZMQ.Socket, address: String, name: String) {
        // Port 0 means use ephemeral port - replace only the trailing port with wildcard for ZMQ
        val bindAddress = resolveBindAddress(address)

        logger.debug { "Binding $name socket to $bindAddress" }
        socket.bind(bindAddress)
        logger.info { "Bound $name socket to ${socket.lastEndpoint}" }
    }

    /**
     * Send a Jupyter message.
     *
     * Signing is handled automatically.
     */

    /**
     * Send a Jupyter message.
     *
     * Signing is handled automatically.
     * Defaults to SHELL socket.
     */
    fun sendMessage(
        message: com.github.albertocavalcante.gvy.jupyter.core.protocol.JupyterMessage,
        socket: ZMQ.Socket = shellSocket,
    ) {
        val wireMessage = com.github.albertocavalcante.gvy.jupyter.core.zmq.WireMessage(
            identities = message.identities,
            signature = "", // Will be computed by toSignedFrames
            header = message.header.toJson(),
            parentHeader = message.parentHeader?.toJson() ?: "{}",
            metadata = message.metadataToJson(),
            content = message.contentToJson(),
        )

        val frames = wireMessage.toSignedFrames(signer)

        frames.forEachIndexed { index, frame ->
            if (index < frames.size - 1) {
                socket.sendMore(frame)
            } else {
                socket.send(frame)
            }
        }
    }

    /**
     * Send a message specifically to the IOPub socket.
     *
     * IOPub messages (like stream, status, execute_result) are PUBLISHED to all subscribers.
     * They do not have identities (Router/Dealer) prefixed when sending from PUB socket?
     * Wait, ZMQ PUB sockets just send content. Subscribers filter by topic if they want.
     * Jupyter Protocol says:
     * IOPub messages are:
     * [topic, "<IDS|MSG>", signature, header, parent_header, metadata, content]
     *
     * The topic is usually "kernel_id" or a uuid.
     * BUT, standard Jupyter kernels often just publish the message.
     * Let's check `WireMessage` handling.
     * If we use `sendMessage` with `iopubSocket`, it sends:
     * [identities..., <IDS|MSG>, signature, ...]
     *
     * For PUB/SUB:
     * The "identities" part acts as the TOPIC if it's the first frame.
     * Jupyter expects the topic to be `kernel_id` or related.
     *
     * However, WireMessage structure puts identities BEFORE delimiter.
     * For IOPub, we should construct it such that the first frame is the topic.
     */
    fun sendIOPubMessage(message: com.github.albertocavalcante.gvy.jupyter.core.protocol.JupyterMessage) {
        // Topic usually: "kernel._uuid_.msg_type"
        // Or just "kernel_id"
        // Let's use the message type as topic or just empty?
        // Actually, many kernels use "kernel.<uuid>"
        val topic = "kernel.${message.header.session}" // Session is often used roughly as ID context

        // WireMessage expects a list of identities. We can abuse this to send the topic.
        // If we set identities = ["topic".bytes], it will be sent as:
        // topic, <IDS|MSG>, ...
        // Which is exactly what we want for IOPub!

        val iopubMessage = message.copy(
            identities = mutableListOf(topic.toByteArray(Charsets.UTF_8)),
        )

        sendMessage(iopubMessage, iopubSocket)
    }

    private companion object {
        val SUPPORTED_TRANSPORTS = setOf("tcp", "ipc")
        val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")
        val WILDCARD_HOSTS = setOf("*", "0.0.0.0", "::")
        const val MAX_ZMQ_MESSAGE_BYTES = 16L * 1024 * 1024

        fun isLoopbackHost(host: String): Boolean {
            if (host in LOOPBACK_HOSTS) return true
            if (host in WILDCARD_HOSTS) return false
            val bare = host.removePrefix("[").removeSuffix("]")
            return runCatching { InetAddress.getByName(bare).isLoopbackAddress }.getOrDefault(false)
        }
    }
}
