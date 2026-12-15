// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.types.int

/**
 * Backward compatibility command for `gls stdio`.
 * Aliases to `gls lsp stdio`.
 */
class StdioCommand internal constructor(
    private val startStdio: (bspEnabled: Boolean, trustFromClient: Boolean) -> Unit,
) : CliktCommand(name = "stdio") {
    constructor() : this({ bsp, trust -> LspCommand().runStdio(bsp, trust) })

    override fun help(context: Context) = "Legacy alias for 'lsp stdio'"

    override fun run() {
        // Delegate directly to LspCommand's internal method
        startStdio(bspEnabled(), trustFromClient())
    }
}

/**
 * Backward compatibility command for `gls socket <port>`.
 * Aliases to `gls lsp socket --port <port>`.
 */
class SocketCommand : CliktCommand(name = "socket") {
    override fun help(context: Context) = "Legacy alias for 'lsp socket'"

    private val port by argument()
        .int()
        .default(DEFAULT_PORT)

    override fun run() {
        // Delegate directly to LspCommand's internal method
        LspCommand().runSocket(port, bspEnabled = bspEnabled(), trustFromClient = trustFromClient())
    }

    companion object {
        private const val DEFAULT_PORT = 8080
    }
}
