// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal

/**
 * Holds the Mordant [Terminal] shared by CLI subcommands, created on first use.
 *
 * Constructing a [Terminal] initialises Mordant's platform backend (JNA on JDK < 22), which is wasted work for the
 * language server modes (`lsp`, `stdio`, `socket` and the default no-subcommand mode) that never print through it.
 * The root command stores this holder in the Clikt context instead of a built terminal, and only commands that read
 * [terminal] pay for the construction.
 */
internal class CliTerminal(create: () -> Terminal) {
    val terminal: Terminal by lazy(create)
}

/** Builds the default terminal. Mordant already honours the `NO_COLOR` environment variable. */
internal fun createTerminal(noColor: Boolean): Terminal =
    if (noColor) Terminal(ansiLevel = AnsiLevel.NONE) else Terminal()
