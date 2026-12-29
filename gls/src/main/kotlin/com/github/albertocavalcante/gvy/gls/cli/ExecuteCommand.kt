// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.mordant.terminal.Terminal
import com.github.albertocavalcante.gvy.gls.GroovyLanguageServer
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.util.Collections
import java.util.IdentityHashMap

private val logger = KotlinLogging.logger {}

/**
 * Executes a custom LSP command.
 */
class ExecuteCommand : CliktCommand(name = "execute") {
    override fun help(context: Context) = "Execute a custom LSP command"

    private val command by argument()

    private val commandArgs by argument()
        .multiple()

    private val cliTerminal by requireObject<CliTerminal>()
    private val terminal: Terminal get() = cliTerminal.terminal

    override fun run() {
        val server = GroovyLanguageServer(bspEnabled = bspEnabled())
        val params = ExecuteCommandParams(command, commandArgs.map { it as Any })

        try {
            val future = server.workspaceService.executeCommand(params)
            val result = future.get()
            if (result != null) {
                terminal.println(result.toString())
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            logger.error(e) { "Error executing command '$command'" }
            // Surface the server's message (e.g. the supported command list) to CLI users, guarding cause cycles.
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            val reason = generateSequence<Throwable>(e) { it.cause }
                .takeWhile { visited.add(it) }
                .firstOrNull { it is ResponseErrorException }?.message ?: e.message
            echo("Error executing command '$command': $reason", err = true)
            // Re-throw as ProgramResult to ensure finally block runs for cleanup
            throw ProgramResult(1)
        } finally {
            server.shutdown().get()
        }
    }
}
