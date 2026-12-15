// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import java.io.IOException
import java.util.Locale

/** Thrown by [ProcessStarts.start] instead of starting a command it refuses. */
internal class ProcessStartRefusedException(message: String) : IOException(message)

/**
 * The only place in build-tool that starts a process.
 *
 * It refuses a Windows batch file (`.bat` or `.cmd`) as the program. Windows runs a batch file through `cmd.exe`, which
 * parses the command line by its own rules rather than by the quoting Java applies, so an argument could change meaning
 * or run another command. The check runs on every system, so a command that would be unsafe on Windows fails the same
 * way everywhere.
 */
internal object ProcessStarts {
    private val batchFileExtensions = listOf(".bat", ".cmd")

    /** Starts [builder]'s command, or throws [ProcessStartRefusedException] for an empty command or a batch file. */
    fun start(builder: ProcessBuilder): Process {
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
