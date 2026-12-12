// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * The CLI terminal is only needed by commands that print through it. Language server modes must never construct it,
 * because creating a Mordant [Terminal] initialises its platform backend (JNA on JDK < 22).
 */
class LazyTerminalTest {
    /** Records every terminal construction requested by the root command. */
    private class CountingFactory {
        val requests = mutableListOf<Boolean>()

        fun create(noColor: Boolean): Terminal {
            requests += noColor
            return Terminal(ansiLevel = AnsiLevel.NONE)
        }
    }

    private fun command(factory: CountingFactory) = GlsCommand(FormatCommand(), CheckCommand(), factory::create)

    @Test
    fun `socket mode never constructs the terminal`() {
        val factory = CountingFactory()
        // A bound port makes the socket command fail fast instead of starting a server.
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { busy ->
            assertFailsWith<ProgramResult> {
                command(factory).parse(listOf("socket", busy.localPort.toString()))
            }
        }
        assertEquals(emptyList(), factory.requests)
    }

    @Test
    fun `lsp mode never constructs the terminal`() {
        val factory = CountingFactory()
        // An unknown mode exits before any server starts.
        assertFailsWith<ProgramResult> {
            command(factory).parse(listOf("lsp", "not-a-mode"))
        }
        assertEquals(emptyList(), factory.requests)
    }

    @Test
    fun `version command constructs the terminal once and forwards --no-color`() {
        val factory = CountingFactory()
        command(factory).parse(listOf("--no-color", "version"))
        assertEquals(listOf(true), factory.requests)
    }

    @Test
    fun `version command asks for a colour-aware terminal by default`() {
        val factory = CountingFactory()
        command(factory).parse(listOf("version"))
        assertEquals(listOf(false), factory.requests)
    }

    @Test
    fun `json version output does not need the terminal`() {
        val factory = CountingFactory()
        command(factory).parse(listOf("version", "--json"))
        assertEquals(emptyList(), factory.requests)
    }

    @Test
    fun `root help lists every command and option without ANSI codes`() {
        val factory = CountingFactory()
        val help = command(factory)
            .context { terminal = Terminal(ansiLevel = AnsiLevel.NONE, width = 100) }
            .getFormattedHelp()
            .orEmpty()

        assertContains(help, "Usage: gls")
        assertContains(help, "Groovy Language Server - A modern LSP implementation for Groovy development")
        assertContains(help, "--no-color")
        listOf("lsp", "check", "execute", "format", "version", "stdio", "socket", "jenkins", "index").forEach {
            assertContains(help, it)
        }
        assertFalse(help.contains('\u001B'), "help must not contain ANSI escapes with ANSI disabled")
        assertEquals(emptyList(), factory.requests, "rendering help must not use the command terminal")
    }
}
