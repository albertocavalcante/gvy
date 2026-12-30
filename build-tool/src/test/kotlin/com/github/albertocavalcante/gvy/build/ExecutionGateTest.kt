// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import com.github.albertocavalcante.gvy.build.bsp.BspBuildTool
import com.github.albertocavalcante.gvy.build.gradle.GradleBuildTool
import com.github.albertocavalcante.gvy.build.gradle.GradleConnectionFactory
import com.github.albertocavalcante.gvy.build.gradle.GradleDependencyResolver
import com.github.albertocavalcante.gvy.build.gradle.IsolatedGradleUserHome
import com.github.albertocavalcante.gvy.build.maven.MavenBuildTool
import org.gradle.tooling.ProjectConnection
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** No process starts and no Gradle connection opens without a permit, and only [ExecutionGate] hands one out. */
@Timeout(120)
class ExecutionGateTest {
    @TempDir
    lateinit var tempDir: Path

    private val denied = ExecutionAuthoritySource { ExecutionAuthority.DENIED }
    private val granted = ExecutionAuthoritySource { ExecutionAuthority.GRANTED }

    @Test
    fun `granted authority yields a permit`() {
        assertNotNull(ExecutionGate.permit(ExecutionAuthority.GRANTED))
        assertNotNull(ExecutionGate.require(ExecutionAuthority.GRANTED))
    }

    @Test
    fun `denied authority yields no permit and require throws`() {
        assertNull(ExecutionGate.permit(ExecutionAuthority.DENIED))
        val denial = assertFailsWith<ExecutionDeniedException> { ExecutionGate.require(ExecutionAuthority.DENIED) }
        assertEquals(ExecutionGate.DENIED_MESSAGE, denial.message)
    }

    @Test
    fun `unconfigured authority yields no permit and require throws`() {
        assertNull(ExecutionGate.permit(ExecutionAuthority.UNCONFIGURED))
        val denial = assertFailsWith<ExecutionDeniedException> {
            ExecutionGate.require(ExecutionAuthority.UNCONFIGURED)
        }
        assertEquals(ExecutionGate.DENIED_MESSAGE, denial.message)
        assertEquals(ExecutionAuthority.UNCONFIGURED, ExecutionAuthoritySource.UNCONFIGURED.current())
    }

    @Test
    fun `a denied BSP workspace never starts its server`() {
        val marker = tempDir.resolve("bsp-marker")
        val workspace = bspWorkspace(marker)

        assertFailsWith<ExecutionDeniedException> { BspBuildTool(authority = denied).resolve(workspace) }

        assertTrue(!marker.exists(), "the command named by .bsp/fixture.json ran for a denied workspace")
    }

    @Test
    fun `a BSP workspace denied after the first check never starts its server`() {
        val marker = tempDir.resolve("bsp-marker")
        val workspace = bspWorkspace(marker)
        var reads = 0
        val revokedAfterFirstRead = ExecutionAuthoritySource {
            reads += 1
            if (reads == 1) ExecutionAuthority.GRANTED else ExecutionAuthority.DENIED
        }

        assertFailsWith<ExecutionDeniedException> { BspBuildTool(authority = revokedAfterFirstRead).resolve(workspace) }

        assertEquals(2, reads, "the authority is read on entry and again at the process start")
        assertTrue(!marker.exists(), "the command named by .bsp/fixture.json ran after the authority was revoked")
    }

    @Test
    fun `a granted BSP workspace starts its server`() {
        val marker = tempDir.resolve("bsp-marker")
        val workspace = bspWorkspace(marker)

        BspBuildTool(authority = granted).resolve(workspace)

        assertTrue(marker.exists(), "the fixture server did not run, so the denied test proves nothing")
    }

    @Test
    fun `a denied Maven workspace runs nothing`() {
        assumeFalse(System.getProperty("os.name", "").lowercase().contains("windows"), "needs a POSIX mvnw")
        val workspace = Files.createDirectories(tempDir.resolve("maven"))
        val marker = tempDir.resolve("maven-marker")
        workspace.resolve("pom.xml").writeText(
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>g</groupId><artifactId>a</artifactId><version>1</version>
            </project>
            """.trimIndent(),
        )
        workspace.resolve("mvnw").also {
            it.writeText("#!/bin/sh\necho ran > '$marker'\n")
            assertTrue(it.toFile().setExecutable(true))
        }

        val tool = MavenBuildTool(authority = denied)
        assertFailsWith<ExecutionDeniedException> { tool.resolve(workspace) }
        assertFailsWith<ExecutionDeniedException> { tool.getDependencyMetadata(workspace) }

        assertTrue(!marker.exists(), "the Maven wrapper ran for a denied workspace")
    }

    @Test
    fun `a denied Gradle workspace never asks for a connection`() {
        val workspace = gradleWorkspace()
        val factory = RecordingFactory()

        assertFailsWith<ExecutionDeniedException> {
            GradleBuildTool(connectionFactory = factory, authority = denied).resolve(workspace)
        }
        assertFailsWith<ExecutionDeniedException> {
            GradleBuildTool(connectionFactory = factory, authority = denied).getDependencyMetadata(workspace)
        }

        assertEquals(0, factory.requests.get(), "a connection was requested for a denied workspace")
    }

    @Test
    fun `a denied Gradle resolver throws once without retrying`() {
        val workspace = gradleWorkspace()
        val factory = RecordingFactory()
        val authorityReads = AtomicInteger()
        val resolver = GradleDependencyResolver(
            connectionFactory = factory,
            retryConfig = GradleDependencyResolver.RetryConfig(
                maxAttempts = 4,
                initialDelayMs = 0,
                isolatedUserHome = { null },
            ),
            authority = {
                authorityReads.incrementAndGet()
                ExecutionAuthority.DENIED
            },
        )

        assertFailsWith<ExecutionDeniedException> { resolver.resolveWithSourceDirectories(workspace) }

        assertEquals(0, factory.requests.get(), "a connection was requested for a denied workspace")
        assertEquals(1, authorityReads.get(), "the denial was retried")
    }

    @Test
    fun `a denial during the isolated user home retry propagates instead of the original failure`() {
        val workspace = gradleWorkspace()
        val requests = AtomicInteger()
        val factory = GradleConnectionFactory { _, _ ->
            requests.incrementAndGet()
            error("Could not open cp_init generic class cache for initialization script 'init.gradle'")
        }
        val resolver = GradleDependencyResolver(
            connectionFactory = factory,
            retryConfig = GradleDependencyResolver.RetryConfig(
                maxAttempts = 1,
                initialDelayMs = 0,
                isolatedUserHome = { IsolatedGradleUserHome.under(tempDir.resolve("home").toString()) },
            ),
            // Granted for the first connection only, then revoked while the fallback starts.
            authority = { if (requests.get() == 0) ExecutionAuthority.GRANTED else ExecutionAuthority.DENIED },
        )

        assertFailsWith<ExecutionDeniedException> { resolver.resolveWithSourceDirectories(workspace) }

        assertEquals(1, requests.get(), "the fallback opened a connection after the denial")
    }

    @Test
    fun `permits are only constructed by the gate and the Tooling API only connects in the pool`() {
        val sources = mainSources()
        assertEquals(
            listOf("ExecutionAuthority.kt"),
            sources.filter { "ExecutionPermit(" in it.readText() }.map { it.fileName.toString() }
                // The class declaration itself is `ExecutionPermit internal constructor()`, never a call.
                .sorted(),
        )
        assertEquals(
            listOf("GradleConnectionPool.kt"),
            sources.filter { "GradleConnector.newConnector" in it.readText() }.map { it.fileName.toString() },
        )
    }

    private fun gradleWorkspace(): Path {
        val workspace = Files.createDirectories(tempDir.resolve("gradle"))
        workspace.resolve("build.gradle").writeText("plugins { id 'java' }")
        return workspace
    }

    private class RecordingFactory : GradleConnectionFactory {
        val requests = AtomicInteger()

        override fun getConnection(projectDir: Path, gradleUserHomeDir: File?): ProjectConnection {
            requests.incrementAndGet()
            error("a connection must not be requested for a denied workspace")
        }
    }

    /** A workspace whose `.bsp` connection file runs [FAKE_BUILD_SERVER], which writes [marker] and declines. */
    private fun bspWorkspace(marker: Path): Path {
        val workspace = Files.createDirectories(tempDir.resolve("bsp"))
        val program = tempDir.resolve("FakeBuildServer.java").also { it.writeText(FAKE_BUILD_SERVER) }
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val argv = listOf(java.toString(), program.toString(), marker.toString())
            .joinToString(", ") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }
        Files.createDirectories(workspace.resolve(".bsp")).resolve("fixture.json").writeText(
            """{"name": "fixture", "version": "1", "bspVersion": "2.1.0", "languages": ["groovy"], "argv": [$argv]}""",
        )
        return workspace
    }

    /** build-tool's main Kotlin sources, found from Gradle's module or root directory, or from Bazel's runfiles. */
    private fun mainSources(): List<Path> {
        val runfiles = listOfNotNull(System.getenv("RUNFILES_DIR"), System.getenv("TEST_SRCDIR"))
        val candidates = listOf(Path.of("src/main/kotlin"), Path.of("build-tool/src/main/kotlin")) +
            runfiles.map { Path.of(it, "_main/build-tool/src/main/kotlin") }
        val marker = "com/github/albertocavalcante/gvy/build/ExecutionAuthority.kt"
        val root = candidates.firstOrNull { it.resolve(marker).exists() }
            ?: error("build-tool main sources not found; searched ${candidates.joinToString()}")
        return Files.walk(root).use { paths -> paths.filter { it.fileName.toString().endsWith(".kt") }.toList() }
    }

    private companion object {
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
