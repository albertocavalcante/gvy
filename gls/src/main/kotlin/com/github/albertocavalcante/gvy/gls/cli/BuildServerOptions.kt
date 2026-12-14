// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.CliktCommand

/** Name of the root flag that lets the server use Build Server Protocol connection files. */
internal const val ENABLE_BSP_FLAG = "--enable-bsp"

/**
 * What the root command was told about build servers, kept in the Clikt context for its subcommands.
 *
 * A `.bsp` connection file names a command line, and connecting to the build server means running it. A workspace
 * can ship such a file, so the server only does that when the person who started it asked for it with
 * [ENABLE_BSP_FLAG]; no setting a workspace can supply turns it on.
 */
internal class BuildServerOptions(val bspEnabled: Boolean) {
    companion object {
        /** Context key: the context's unnamed object slot already holds the terminal. */
        const val KEY = "gls.buildServerOptions"
    }
}

/** Whether [ENABLE_BSP_FLAG] was given to the root command; false for a command run on its own. */
internal fun CliktCommand.bspEnabled(): Boolean =
    currentContext.findObject<BuildServerOptions>(BuildServerOptions.KEY)?.bspEnabled == true
