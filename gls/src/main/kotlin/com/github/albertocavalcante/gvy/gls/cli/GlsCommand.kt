// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.counted
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.mordant.terminal.Terminal
import com.github.albertocavalcante.gvy.gls.cli.jenkins.JenkinsCommand

/**
 * Root command for the Groovy Language Server CLI.
 *
 * This command serves as the entry point and delegates to subcommands.
 * When invoked without a subcommand, defaults to running the LSP in stdio mode.
 *
 * Supports NO_COLOR environment variable (https://no-color.org/) and --no-color flag.
 */
class GlsCommand internal constructor(
    formatCommand: FormatCommand,
    checkCommand: CheckCommand = CheckCommand(),
    private val terminalFactory: (noColor: Boolean) -> Terminal = ::createTerminal,
    /**
     * Starts the language server on stdio, told whether BSP is enabled and whether the client speaks the trust
     * protocol; a seam for tests.
     */
    private val startStdio: (bspEnabled: Boolean, trustFromClient: Boolean) -> Unit = { bsp, trust ->
        LspCommand().runStdio(bsp, trust)
    },
) : CliktCommand(name = "gls") {
    constructor() : this(FormatCommand())

    /**
     * Disable colored output. Respects NO_COLOR environment variable by default.
     * See: https://no-color.org/
     */
    private val noColor by option("--no-color", help = "Disable colored output")
        .flag()

    /**
     * Lets the server use `.bsp` connection files. Off by default, because using one runs the command it names;
     * see [BuildServerOptions].
     */
    private val enableBsp by option(
        ENABLE_BSP_FLAG,
        help = "Use Build Server Protocol connection files (.bsp/*.json); this runs the command they name",
    ).flag()

    /** Counted so that giving it twice is detectable; deliberately without an environment variable. */
    private val trustFromClientCount by option(
        TRUST_FROM_CLIENT_FLAG,
        help = "The client that starts the server decides whether the workspace is trusted; " +
            "without its grant no build is imported",
    ).counted()

    override fun help(context: Context) = "Groovy Language Server - A modern LSP implementation for Groovy development"

    override val invokeWithoutSubcommand = true

    init {
        context {
            helpFormatter = { ctx ->
                GlsHelpFormatter(ctx)
            }
        }
        subcommands(
            LspCommand(),
            checkCommand,
            ExecuteCommand(),
            formatCommand,
            VersionCommand(),
            StdioCommand(startStdio),
            SocketCommand(),
            JenkinsCommand(),
            IndexCommand(),
        )
    }

    override fun run() {
        // Store a lazy terminal holder in the context for subcommands to access. The terminal itself is only built
        // when a subcommand reads it, so the language server modes never load Mordant's platform backend.
        // Mordant already respects the NO_COLOR env var; --no-color additionally forces ANSI off.
        val forceNoColor = noColor
        currentContext.findOrSetObject { CliTerminal { terminalFactory(forceNoColor) } }
        val bspEnabled = enableBsp
        if (trustFromClientCount > 1) throw UsageError("$TRUST_FROM_CLIENT_FLAG was given more than once")
        val trustFromClient = trustFromClientCount == 1
        val invoked = currentContext.invokedSubcommand
        if (trustFromClient && invoked != null && invoked.commandName !in LANGUAGE_SERVER_COMMANDS) {
            throw UsageError("$TRUST_FROM_CLIENT_FLAG is only accepted when gls runs as a language server")
        }
        currentContext.findOrSetObject(BuildServerOptions.KEY) { BuildServerOptions(bspEnabled, trustFromClient) }

        // If no subcommand is provided, default to LSP stdio mode
        if (currentContext.invokedSubcommand == null) {
            // Note: Do NOT print to stdout here - it would corrupt LSP JSON-RPC protocol
            // in stdio mode since stdout is used for LSP communication.
            // Call runStdio() directly to avoid going through Clikt argument parsing
            // which would create a new context and lose the terminal holder stored above.
            startStdio(bspEnabled, trustFromClient)
        }
    }

    private companion object {
        /** Subcommands that run the language server. */
        val LANGUAGE_SERVER_COMMANDS = setOf("lsp", "stdio", "socket")
    }
}
