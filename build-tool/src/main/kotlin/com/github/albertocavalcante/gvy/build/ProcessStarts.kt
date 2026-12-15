// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import java.io.IOException
import java.util.Locale

/** Thrown by [ProcessStarts.start] instead of starting a command it refuses. */
internal class ProcessStartRefusedException(message: String) : IOException(message)

/**
 * The only place in build-tool that creates or starts a process; a source-scan test keeps it that way.
 *
 * It refuses a Windows batch file (`.bat` or `.cmd`) as the program. Windows runs a batch file through `cmd.exe`, which
 * parses the command line by its own rules rather than by the quoting Java applies, so an argument could change meaning
 * or run another command. The check runs on every system, so a command that would be unsafe on Windows fails the same
 * way everywhere. Only the program is checked: an explicit `cmd.exe /c x.bat` is not refused.
 */
internal object ProcessStarts {
    private val batchFileExtensions = listOf(".bat", ".cmd")

    /**
     * Starts [command] after [configure] has set up the builder (directory, redirects), or throws
     * [ProcessStartRefusedException] when the final command is empty or its program is a batch file.
     */
    fun start(command: List<String>, configure: ProcessBuilder.() -> Unit = {}): Process {
        val builder = ProcessBuilder(command).apply(configure)
        // The check reads the builder's final command, so a configure block cannot swap in a batch file.
        val program = builder.command().firstOrNull()
            ?: throw ProcessStartRefusedException("Refusing to start a process: the command is empty")
        if (isBatchFile(program)) {
            throw ProcessStartRefusedException(
                "Refusing to start the Windows batch file $program: Java cannot pass arguments to a batch file safely",
            )
        }
        return builder.start()
    }

    /**
     * Whether Windows would run [program] as a batch file. Windows ignores trailing spaces and dots in a file name, and
     * a program can arrive wrapped in double quotes, so both are removed before the extension is compared.
     */
    fun isBatchFile(program: String): Boolean {
        val name = program
            .trimStart('"')
            .trimEnd(' ', '.', '"')
            .lowercase(Locale.ROOT)
        return batchFileExtensions.any { extension -> name.endsWith(extension) }
    }
}
