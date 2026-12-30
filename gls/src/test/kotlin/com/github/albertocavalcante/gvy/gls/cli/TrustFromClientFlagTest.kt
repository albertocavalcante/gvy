// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.output.ParameterFormatter
import com.github.ajalt.clikt.parameters.options.OptionWithValues
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `--trust-from-client` is a root flag for the language server only, and nothing a workspace supplies sets it. */
class TrustFromClientFlagTest {
    private val started = mutableListOf<Pair<Boolean, Boolean>>()

    private fun gls() = GlsCommand(FormatCommand(), startStdio = { bsp, trust -> started += bsp to trust })

    private fun assertUsageError(vararg arguments: String) {
        val command = gls()
        val error = assertThrows<CliktError> { command.parse(arguments.toList()) }
        // parse() leaves the error without a context, so format it with the command's own localization.
        val localization = command.currentContext.localization
        val message = (error as? UsageError)?.formatMessage(localization, ParameterFormatter.Plain)
            ?: error.message.orEmpty()
        assertTrue(TRUST_FROM_CLIENT_FLAG in message, "message: $message")
        assertTrue(started.isEmpty(), "the server started for ${arguments.toList()}")
    }

    @Test
    fun `the flag reaches the server on every language server start`() {
        gls().parse(emptyList())
        gls().parse(listOf(TRUST_FROM_CLIENT_FLAG))
        gls().parse(listOf("lsp", "stdio"))
        gls().parse(listOf(TRUST_FROM_CLIENT_FLAG, "lsp", "stdio"))
        gls().parse(listOf(ENABLE_BSP_FLAG, TRUST_FROM_CLIENT_FLAG))
        gls().parse(listOf(TRUST_FROM_CLIENT_FLAG, ENABLE_BSP_FLAG, "lsp", "stdio"))

        assertEquals(
            listOf(
                false to false,
                false to true,
                false to false,
                false to true,
                true to true,
                true to true,
            ),
            started,
        )
    }

    @Test
    fun `other subcommands reject the flag`() {
        assertUsageError(TRUST_FROM_CLIENT_FLAG, "check", "A.groovy")
        assertUsageError(TRUST_FROM_CLIENT_FLAG, "index")
        assertUsageError(TRUST_FROM_CLIENT_FLAG, "version")
        assertUsageError(TRUST_FROM_CLIENT_FLAG, "format", "A.groovy")
        assertUsageError("check", TRUST_FROM_CLIENT_FLAG, "A.groovy")
    }

    @Test
    fun `giving the flag twice is a usage error`() {
        assertUsageError(TRUST_FROM_CLIENT_FLAG, TRUST_FROM_CLIENT_FLAG)
    }

    @Test
    fun `help states the consequence`() {
        val help = gls().getFormattedHelp().orEmpty().replace(Regex("\\s+"), " ")

        assertTrue(TRUST_FROM_CLIENT_FLAG in help, help)
        assertTrue(
            "The client that starts the server decides whether the workspace is trusted; " +
                "without its grant no build is imported" in help.replace("| ", ""),
            help,
        )
    }

    @Test
    fun `no environment variable or prefix can set it`() {
        val command = gls()
        val option = command.registeredOptions().single { TRUST_FROM_CLIENT_FLAG in it.names }

        assertNull((option as OptionWithValues<*, *, *>).envvar, "the option reads an environment variable")
        command.parse(emptyList())
        assertNull(command.currentContext.autoEnvvarPrefix)
    }
}
