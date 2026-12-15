// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import java.io.IOException
import java.nio.file.Path
import java.util.Locale

/** Thrown by [ProcessStarts.start] instead of starting a command it refuses. */
internal class ProcessStartRefusedException(message: String) : IOException(message)

/**
 * How [ProcessStarts.start] sets up a process: the [workingDirectory] (this process's own when null), and whether
 * standard error is merged into standard output ([redirectErrorStream]).
 */
internal data class ProcessStartOptions(val workingDirectory: Path? = null, val redirectErrorStream: Boolean = false)

/**
 * The only place in build-tool that creates or starts a process; a source-scan test keeps it that way. Callers pass a
 * command and [ProcessStartOptions] and never hold the underlying builder, so nothing can start it unchecked.
 *
 * It refuses a Windows batch file (`.bat` or `.cmd`) as the program. Windows runs a batch file through `cmd.exe`, which
 * parses the command line by its own rules rather than by the quoting Java applies, so an argument could change meaning
 * or run another command. The check runs on every system, so a command that would be unsafe on Windows fails the same
 * way everywhere. Only the program is checked: an explicit `cmd.exe /c x.bat` is not refused.
 */
internal object ProcessStarts {
    private val batchFileExtensions = listOf(".bat", ".cmd")

    /**
     * Starts [command] with [options], which the [permit] from [ExecutionGate] authorizes (nothing is read from it:
     * holding one is the proof), or throws [ProcessStartRefusedException] when the command is empty or its
     * program is a batch file.
     */
    fun start(
        @Suppress("UNUSED_PARAMETER") permit: ExecutionPermit,
        command: List<String>,
        options: ProcessStartOptions = ProcessStartOptions(),
    ): Process {
        // A copy, so the command that is checked is the command that starts.
        val argv = command.toList()
        val program = argv.firstOrNull()
            ?: throw ProcessStartRefusedException("Refusing to start a process: the command is empty")
        if (isBatchFile(program)) {
            throw ProcessStartRefusedException(
                "Refusing to start the Windows batch file $program: Java cannot pass arguments to a batch file safely",
            )
        }
        val builder = ProcessBuilder(argv).redirectErrorStream(options.redirectErrorStream)
        options.workingDirectory?.let { directory -> builder.directory(directory.toFile()) }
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
