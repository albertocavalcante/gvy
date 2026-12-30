// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import com.github.albertocavalcante.gvy.build.BspCompatibleBuildTool
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.gls.analysisBuildTools
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A `.bsp` connection file names a command line, and a workspace can ship one. The server runs it only when it was
 * started with `--enable-bsp`.
 *
 * The connection file of the fixture workspace starts a small program that writes a marker file and then declines
 * the handshake, so that dependency resolution ends at once instead of waiting for a build server.
 */
class BspOptInTest {
    @TempDir
    lateinit var tempDir: Path

    private fun workspace(marker: Path): Path {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))
        val program = tempDir.resolve("FakeBuildServer.java").also { it.writeText(FAKE_BUILD_SERVER) }
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val argv = listOf(java.toString(), program.toString(), marker.toString())
            .joinToString(", ") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }
        Files.createDirectories(workspace.resolve(".bsp")).resolve("fixture.json").writeText(
            """{"name": "fixture", "version": "1", "bspVersion": "2.1.0", "languages": ["groovy"], "argv": [$argv]}""",
        )
        workspace.resolve("A.groovy").writeText("class A {}")
        return workspace
    }

    private fun check(workspace: Path, vararg rootOptions: String): Path {
        val report = tempDir.resolve("report-${rootOptions.size}.sarif")
        val arguments =
            listOf(*rootOptions, "check", "--workspace", workspace.toString(), "--dependency-timeout", "60") +
                listOf("--format", "sarif", "--output", report.toString(), workspace.resolve("A.groovy").toString())
        // The check may report the workspace as incomplete; only what ran matters here.
        runCatching { GlsCommand().parse(arguments) }.onFailure { if (it !is ProgramResult) throw it }
        return report
    }

    @Test
    fun `a workspace's bsp connection file is not run by default`() {
        val marker = tempDir.resolve("marker-default")

        val report = check(workspace(marker))

        assertFalse(marker.exists(), "the command named by .bsp/fixture.json ran without --enable-bsp")
        // The user is told why nothing resolved, and how to turn it on.
        val text = Files.readString(report)
        assertTrue("BSP_NOT_ENABLED" in text && ENABLE_BSP_FLAG in text && "groovy.bsp.enabled" in text, text)
    }

    @Test
    fun `the root flag reaches the language server on every way of starting it`() {
        val started = mutableListOf<Boolean>()
        fun gls() = GlsCommand(FormatCommand(), startStdio = { bsp, _ -> started += bsp })

        // The editor's command line has no subcommand: `java -jar server.jar [--enable-bsp]`.
        gls().parse(emptyList())
        gls().parse(listOf(ENABLE_BSP_FLAG))
        gls().parse(listOf("lsp", "stdio"))
        gls().parse(listOf(ENABLE_BSP_FLAG, "lsp", "stdio"))

        assertEquals(listOf(false, true, false, true), started)
    }

    @Test
    fun `the flag lets the server run the bsp connection file`() {
        val marker = tempDir.resolve("marker-enabled")

        check(workspace(marker), ENABLE_BSP_FLAG)

        assertTrue(marker.exists(), "the command named by .bsp/fixture.json did not run with --enable-bsp")
    }

    @Test
    fun `the build server tool is only registered when enabled`() {
        val authority = ExecutionAuthoritySource.UNCONFIGURED
        assertEquals(
            emptyList(),
            analysisBuildTools(bspEnabled = false, authority).filterIsInstance<BspCompatibleBuildTool>(),
        )
        assertTrue(analysisBuildTools(bspEnabled = true, authority).first() is BspCompatibleBuildTool)
    }

    internal companion object {
        /** Run with `java FakeBuildServer.java <marker>`: writes the marker, then answers one request with an error. */
        val FAKE_BUILD_SERVER = """
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.util.regex.Matcher;
            import java.util.regex.Pattern;

            public class FakeBuildServer {
                public static void main(String[] args) throws Exception {
                    Files.writeString(Path.of(args[0]), "ran");
                    InputStream in = System.in;
                    int length = -1;
                    StringBuilder line = new StringBuilder();
                    while (true) {
                        int next = in.read();
                        if (next < 0) return;
                        if (next == '\r') continue;
                        if (next != '\n') { line.append((char) next); continue; }
                        if (line.length() == 0) break;
                        String header = line.toString().toLowerCase();
                        if (header.startsWith("content-length:")) length = Integer.parseInt(header.substring(15).trim());
                        line.setLength(0);
                    }
                    String body = new String(in.readNBytes(length), StandardCharsets.UTF_8);
                    Matcher id = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)").matcher(body);
                    String reply = "{\"jsonrpc\":\"2.0\",\"id\":" + (id.find() ? id.group(1) : "null")
                        + ",\"error\":{\"code\":-32603,\"message\":\"fixture declines\"}}";
                    byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                    System.out.write(("Content-Length: " + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    System.out.write(bytes);
                    System.out.flush();
                }
            }
        """.trimIndent()
    }
}
