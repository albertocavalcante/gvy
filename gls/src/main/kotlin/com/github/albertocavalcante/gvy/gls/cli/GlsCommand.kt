// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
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
    /** Starts the language server on stdio, told whether BSP is enabled; a seam for tests. */
    private val startStdio: (bspEnabled: Boolean) -> Unit = { LspCommand().runStdio(it) },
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
        currentContext.findOrSetObject(BuildServerOptions.KEY) { BuildServerOptions(bspEnabled) }

        // If no subcommand is provided, default to LSP stdio mode
        if (currentContext.invokedSubcommand == null) {
            // Note: Do NOT print to stdout here - it would corrupt LSP JSON-RPC protocol
            // in stdio mode since stdout is used for LSP communication.
            // Call runStdio() directly to avoid going through Clikt argument parsing
            // which would create a new context and lose the terminal holder stored above.
            startStdio(bspEnabled)
        }
    }
}
