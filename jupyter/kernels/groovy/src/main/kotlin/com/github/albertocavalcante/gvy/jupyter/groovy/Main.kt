// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jupyter.groovy

import com.github.albertocavalcante.gvy.common.home.ProcessHome
import com.github.albertocavalcante.gvy.jupyter.core.handlers.ExecuteHandler
import com.github.albertocavalcante.gvy.jupyter.core.handlers.HeartbeatHandler
import com.github.albertocavalcante.gvy.jupyter.core.handlers.KernelInfoHandler
import com.github.albertocavalcante.gvy.jupyter.core.handlers.ShutdownHandler
import com.github.albertocavalcante.gvy.jupyter.core.kernel.KernelServer
import com.github.albertocavalcante.gvy.jupyter.core.protocol.ConnectionFile
import com.github.albertocavalcante.gvy.jupyter.core.security.HmacSigner
import com.github.albertocavalcante.gvy.jupyter.core.zmq.JupyterConnection
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    ProcessHome.install()
    val logger = KotlinLogging.logger("GroovyKernelMain")

    if (args.isEmpty()) {
        logger.error { "Usage: java -jar groovy-kernel.jar <connection_file>" }
        exitProcess(1)
    }

    val connectionFilePath = args[0]
    logger.info { "Starting Groovy Kernel with connection file: $connectionFilePath" }

    runCatching {
        val connectionFileContent = File(connectionFilePath).readText()
        val connectionFile = ConnectionFile.parse(connectionFileContent)
        connectionFile.requireSupportedSignatureScheme()

        // Initialize Crypto
        val signer = HmacSigner(connectionFile.key)

        // Initialize Connection
        val connection = JupyterConnection(connectionFile, signer)

        // Initialize Executors specific to this kernel
        val executor = GroovyKernelExecutor()

        // Initialize Handlers
        // Heartbeat is handled separately by the server
        val heartbeatHandler = HeartbeatHandler(connection.heartbeatSocket)

        lateinit var server: KernelServer
        val handlers = listOf(
            ExecuteHandler(executor),
            KernelInfoHandler(
                languageName = "groovy",
                languageVersion = groovy.lang.GroovySystem.getVersion(),
            ),
            ShutdownHandler { server.shutdown() },
        )

        // Start Server
        server = KernelServer(connection, handlers, heartbeatHandler)
        server.use {
            it.run()
        }
    }.getOrElse { throwable ->
        if (throwable is Error) throw throwable
        logger.error(throwable) { "Fatal error starting kernel" }
        exitProcess(1)
    }
}
