// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import com.github.ajalt.clikt.core.main
import com.github.albertocavalcante.gvy.common.home.ProcessHome
import com.github.albertocavalcante.gvy.gls.cli.GlsCommand
import org.slf4j.bridge.SLF4JBridgeHandler

/**
 * Entry point for the Groovy Language Server CLI.
 *
 * Uses Clikt for declarative command structure with Mordant for ANSI color support.
 * Supports the following subcommands:
 * - lsp: Run the language server (default)
 * - format: Format Groovy files
 * - check: Run diagnostics
 * - execute: Execute custom LSP commands
 * - version: Print version
 */
fun main(args: Array<String>) {
    // Must stay first: no library may read `user.home` before it is validated.
    ProcessHome.install()
    // LSP4J uses JUL. Replace its default console handler so Logback owns stderr levels and formatting.
    SLF4JBridgeHandler.removeHandlersForRootLogger()
    SLF4JBridgeHandler.install()
    GlsCommand().main(args)
}
