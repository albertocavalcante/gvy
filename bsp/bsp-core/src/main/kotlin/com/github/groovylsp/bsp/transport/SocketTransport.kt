// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.groovylsp.bsp.transport

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.IllegalBlockingModeException
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.util.Objects
import kotlin.time.Duration

/**
 * Socket-based BSP transport for network or Unix domain socket communication.
 *
 * Supports two connection modes:
 * 1. TCP sockets: [connect] to a BSP server via host:port
 * 2. Unix domain sockets: [connectUnixSocket] to a BSP server via file path
 *
 * The transport provides streams for JSON-RPC communication over the established
 * socket connection. Connection attempts honor the provided timeout.
 */
class SocketTransport private constructor(
    override val inputStream: InputStream,
    override val outputStream: OutputStream,
    private val resource: Closeable,
    private val connectedCheck: () -> Boolean,
) : BspTransport {
    override val isConnected: Boolean
        get() = connectedCheck()

    /**
     * No-op for socket transport - the connection is already established.
     */
    override suspend fun awaitConnection() {
        // Socket is already connected when this transport is created
    }

    /**
     * Closes the underlying socket or channel connection.
     */
    override fun close() {
        if (isConnected) {
            logger.debug { "Closing socket transport" }
        }
        resource.close()
    }

    companion object {
        private val logger = KotlinLogging.logger {}
        private const val MAX_PORT_NUMBER = 65535

        /**
         * Connects to a BSP server via TCP socket.
         *
         * @param host Server hostname or IP address
         * @param port Server port number
         * @param timeout Maximum time to wait for connection
         * @return SocketTransport connected to the server
         * @throws java.io.IOException if connection fails
         * @throws kotlinx.coroutines.TimeoutCancellationException if timeout is exceeded
         */
        suspend fun connect(host: String, port: Int, timeout: Duration): SocketTransport = withContext(Dispatchers.IO) {
            require(port in 1..MAX_PORT_NUMBER) { "Port must be in range 1-$MAX_PORT_NUMBER" }

            logger.info { "Connecting to BSP server at $host:$port (timeout: $timeout)" }

            val timeoutMs = timeout.inWholeMilliseconds.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            val socket = Socket()
            try {
                withTimeout(timeout) {
                    runInterruptible(Dispatchers.IO) {
                        // NOTE: TCP_NODELAY reduces latency for small JSON-RPC messages
                        socket.tcpNoDelay = true
                        socket.connect(InetSocketAddress(host, port), timeoutMs)
                    }
                }
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                runCatching { socket.close() }.let {}
                throw e
            }

            logger.info { "Successfully connected to $host:$port" }
            SocketTransport(
                inputStream = socket.getInputStream(),
                outputStream = socket.getOutputStream(),
                resource = socket,
                connectedCheck = { socket.isConnected && !socket.isClosed },
            )
        }

        /**
         * Connects to a BSP server via Unix domain socket.
         *
         * Unix domain sockets provide local IPC with lower overhead than TCP.
         * Requires Java 16+ for Unix domain socket support.
         *
         * @param path File path to the Unix domain socket
         * @param timeout Maximum time to wait for connection
         * @return SocketTransport connected to the server
         * @throws java.io.IOException if connection fails
         * @throws kotlinx.coroutines.TimeoutCancellationException if timeout is exceeded
         * @throws UnsupportedOperationException if Unix domain sockets are not supported
         */
        suspend fun connectUnixSocket(path: Path, timeout: Duration): SocketTransport = withContext(Dispatchers.IO) {
            logger.info { "Connecting to BSP server at Unix socket: $path (timeout: $timeout)" }

            val channel = try {
                SocketChannel.open(StandardProtocolFamily.UNIX)
            } catch (e: UnsupportedOperationException) {
                throw UnsupportedOperationException("Unix domain sockets require Java 16+", e)
            }

            try {
                withTimeout(timeout) {
                    runInterruptible(Dispatchers.IO) {
                        channel.connect(UnixDomainSocketAddress.of(path))
                    }
                }
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                runCatching { channel.close() }.let {}
                throw e
            }

            channel.configureBlocking(true)
            logger.info { "Successfully connected to Unix socket: $path" }
            // Avoid Channels.newInputStream/newOutputStream: on Java 17 they both lock
            // SelectableChannel.blockingLock(), deadlocking concurrent reader and writer threads.
            SocketTransport(
                inputStream = SocketChannelInputStream(channel),
                outputStream = SocketChannelOutputStream(channel),
                resource = channel,
                connectedCheck = { channel.isConnected && channel.isOpen },
            )
        }
    }
}

private class SocketChannelInputStream(private val channel: SocketChannel) : InputStream() {
    override fun read(): Int {
        val singleByte = ByteArray(1)
        val bytesRead = read(singleByte, 0, 1)
        return if (bytesRead == -1) -1 else singleByte[0].toInt() and BYTE_MASK
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        Objects.checkFromIndexSize(off, len, b.size)
        if (len == 0) return 0
        val buffer = ByteBuffer.wrap(b, off, len)
        while (true) {
            val bytesRead = channel.read(buffer)
            if (bytesRead != 0) return bytesRead
            if (!channel.isBlocking) throw IllegalBlockingModeException()
        }
    }

    override fun close() {
        channel.close()
    }

    private companion object {
        private const val BYTE_MASK = 0xFF
    }
}

private class SocketChannelOutputStream(private val channel: SocketChannel) : OutputStream() {
    override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        Objects.checkFromIndexSize(off, len, b.size)
        if (len == 0) return
        val buffer = ByteBuffer.wrap(b, off, len)
        while (buffer.hasRemaining()) {
            val written = channel.write(buffer)
            if (written == 0 && !channel.isBlocking) {
                throw IllegalBlockingModeException()
            }
        }
    }

    override fun close() {
        channel.close()
    }
}
