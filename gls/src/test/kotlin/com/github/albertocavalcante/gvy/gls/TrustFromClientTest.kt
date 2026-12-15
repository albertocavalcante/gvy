// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import com.github.albertocavalcante.gvy.build.ExecutionAuthority
import com.github.albertocavalcante.gvy.build.ExecutionGate
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import com.github.albertocavalcante.gvy.gls.cli.BspOptInTest
import com.github.albertocavalcante.gvy.gls.gradle.WORKSPACE_NOT_TRUSTED
import com.github.albertocavalcante.gvy.gls.services.dependencyLoadNotice
import com.github.albertocavalcante.gvy.gls.services.dependencyProgressText
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.WorkspaceFolder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.stream.Stream
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * With `--trust-from-client` a build is imported only when the client says `granted`; each fixture is a build that
 * writes a marker file when it is executed, so a marker proves that something ran for the workspace.
 */
internal class TrustFromClientTest {
    @TempDir
    lateinit var tempDir: Path

    internal enum class Build { GRADLE, MAVEN, BSP }

    private val untrusted = ResolutionStatus.Warning(WORKSPACE_NOT_TRUSTED, ExecutionGate.DENIED_MESSAGE)

    private fun quoted(path: Path) = path.toString().replace("\\", "\\\\").replace("'", "\\'")

    private fun workspace(build: Build, marker: Path): Path {
        val workspace = Files.createDirectories(tempDir.resolve("workspace-$build"))
        workspace.resolve("A.groovy").writeText("class A {}")
        when (build) {
            Build.GRADLE -> {
                workspace.resolve("settings.gradle").writeText("rootProject.name = 'trust-fixture'")
                workspace.resolve("build.gradle").writeText("new File('${quoted(marker)}').text = 'ran'")
            }
            Build.MAVEN -> {
                workspace.resolve("pom.xml").writeText(
                    """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
                    |<groupId>t</groupId><artifactId>t</artifactId><version>1</version></project>
                    """.trimMargin(),
                )
                val wrapper = workspace.resolve("mvnw")
                wrapper.writeText("#!/bin/sh\necho ran > '${quoted(marker)}'\nexit 1\n")
                assertTrue(wrapper.toFile().setExecutable(true))
            }
            Build.BSP -> {
                val program = tempDir.resolve("FakeBuildServer.java")
                program.writeText(BspOptInTest.FAKE_BUILD_SERVER)
                val java = Path.of(System.getProperty("java.home"), "bin", "java")
                val argv = listOf(java.toString(), program.toString(), marker.toString())
                    .joinToString(", ") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }
                Files.createDirectories(workspace.resolve(".bsp")).resolve("fixture.json").writeText(
                    """{"name": "f", "version": "1", "bspVersion": "2.1.0", """ +
                        """"languages": ["groovy"], "argv": [$argv]}""",
                )
            }
        }
        return workspace
    }

    private fun <T> session(
        build: Build,
        marker: Path,
        trustFromClient: Boolean,
        options: Any?,
        block: (GroovyLanguageServer) -> T,
    ): T {
        val workspace = workspace(build, marker)
        val server = GroovyLanguageServer(bspEnabled = build == Build.BSP, trustFromClient = trustFromClient)
        try {
            val params = InitializeParams().apply {
                workspaceFolders = listOf(WorkspaceFolder(workspace.toUri().toString(), "workspace"))
                capabilities = ClientCapabilities()
                initializationOptions = options
            }
            server.initialize(params).get()
            server.initialized(InitializedParams())
            return block(server)
        } finally {
            server.shutdown().get()
        }
    }

    private fun change(value: JsonElement?) = JsonObject().apply { if (value != null) add("execution", value) }

    private fun awaitMarker(marker: Path) {
        val deadline = System.nanoTime() + 60_000_000_000L
        while (!marker.exists() && System.nanoTime() < deadline) Thread.sleep(100)
        assertTrue(marker.exists(), "the build was not executed within 60 s")
    }

    @ParameterizedTest
    @EnumSource(Build::class)
    fun `the denied authority field keeps every build from running`(build: Build) {
        val marker = tempDir.resolve("marker")
        session(build, marker, true, execution(text("denied"))) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60))
        }
        assertFalse(marker.exists(), "$build ran for a denied workspace")
    }

    @ParameterizedTest
    @EnumSource(Build::class)
    fun `a client that sends no initialization options keeps every build from running`(build: Build) {
        val marker = tempDir.resolve("marker")
        session(build, marker, true, null) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60))
        }
        assertFalse(marker.exists(), "$build ran without a grant")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("notGrantedOptions")
    fun `anything but the exact granted string denies gradle`(description: String, options: Any?) {
        val marker = tempDir.resolve("marker")
        session(Build.GRADLE, marker, true, options) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60), description)
        }
        assertFalse(marker.exists(), "Gradle ran for: $description")
    }

    @Test
    fun `enable-bsp with the trust flag and a denied client still does not run the bsp connection file`() {
        val marker = tempDir.resolve("marker")
        session(Build.BSP, marker, true, execution(text("denied"))) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60))
        }
        assertFalse(marker.exists(), "--enable-bsp alone let the connection file run")
    }

    @ParameterizedTest
    @EnumSource(value = Build::class, names = ["MAVEN", "BSP"])
    fun `a granted client lets the build be imported`(build: Build) {
        val marker = tempDir.resolve("marker")
        session(build, marker, true, execution(text("granted"))) { server ->
            val status = server.waitForDependencyStatus(60)
            assertNotEquals(untrusted, status)
        }
        assertTrue(marker.exists(), "$build was not imported for a granted workspace")
    }

    @Test
    fun `a grant sent later starts the import without a restart and a later denial turns it off`() {
        val marker = tempDir.resolve("marker")
        session(Build.BSP, marker, true, execution(text("denied"))) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60))
            assertFalse(marker.exists())

            server.authorityChanged(change(text("granted")))
            awaitMarker(marker)
            assertNotEquals(untrusted, server.waitForDependencyStatus(60))

            server.authorityChanged(change(text("denied")))
            assertEquals(untrusted, server.waitForDependencyStatus(60))
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedChanges")
    fun `a malformed change after a grant denies the workspace`(description: String, params: JsonElement?) {
        val marker = tempDir.resolve("marker")
        session(Build.BSP, marker, true, execution(text("granted"))) { server ->
            assertNotEquals(untrusted, server.waitForDependencyStatus(60))
            assertTrue(marker.exists())

            server.authorityChanged(params)
            assertEquals(untrusted, server.waitForDependencyStatus(60), description)
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("anyAuthorityOptions")
    fun `without the flag the authority field is ignored and builds are imported as before`(
        description: String,
        options: Any?,
    ) {
        val marker = tempDir.resolve("marker")
        session(Build.BSP, marker, false, options) { server ->
            assertNotEquals(untrusted, server.waitForDependencyStatus(60), description)
        }
        assertTrue(marker.exists(), "the build did not run without the flag: $description")
    }

    @Test
    fun `without the flag the change notification is ignored`() {
        val marker = tempDir.resolve("marker")
        session(Build.BSP, marker, false, execution(text("granted"))) { server ->
            val before = server.waitForDependencyStatus(60)

            server.authorityChanged(change(text("denied")))

            assertEquals(before, server.waitForDependencyStatus(60))
            assertNotEquals(untrusted, server.waitForDependencyStatus(60))
        }
    }

    @Test
    fun `the status helpers call an untrusted workspace off, never failed or partial`() {
        val resolution = WorkspaceResolution(emptyList(), emptyList(), untrusted)

        assertEquals(ExecutionGate.DENIED_MESSAGE, dependencyProgressText(resolution))
        val notice = dependencyLoadNotice(resolution, "Gradle")
        assertEquals(MessageType.Info, notice.type)
        assertEquals(ExecutionGate.DENIED_MESSAGE, notice.message)

        val partial = resolution.copy(status = ResolutionStatus.Warning("OTHER", "some missing"))
        assertTrue("partial" in dependencyProgressText(partial))
        assertEquals(MessageType.Warning, dependencyLoadNotice(partial, "Gradle").type)
    }

    @Test
    fun `only the exact string granted grants`() {
        val granted = listOf("granted", text("granted"))
        val denied = listOf(
            "Granted", "GRANTED", " granted", "granted ", "denied", "", "true", null, true, 1, 1.0,
            JsonPrimitive(true), JsonPrimitive(1), JsonPrimitive("Granted"), JsonObject(), listOf("granted"),
            mapOf("execution" to "granted"),
        )

        granted.forEach { assertEquals(ExecutionAuthority.GRANTED, clientExecution(it), "$it") }
        denied.forEach { assertEquals(ExecutionAuthority.DENIED, clientExecution(it), "$it") }
    }

    @Test
    fun `with the flag the session starts denied and reads the wire and in-process shapes`() {
        val authority = SessionAuthority(trustFromClient = true)
        assertEquals(ExecutionAuthority.DENIED, authority.current())

        authority.readInitializationOptions(execution(text("granted")))
        assertEquals(ExecutionAuthority.GRANTED, authority.current())
        authority.readInitializationOptions(mapOf("authority" to mapOf("execution" to "denied")))
        assertEquals(ExecutionAuthority.DENIED, authority.current())
        authority.readInitializationOptions(mapOf("authority" to mapOf("execution" to "granted")))
        assertEquals(ExecutionAuthority.GRANTED, authority.current())
        authority.readInitializationOptions("granted")
        assertEquals(ExecutionAuthority.DENIED, authority.current())

        assertFalse(authority.readChange(change(text("Granted"))), "a denial after a denial is no change")
        assertTrue(authority.readChange(mapOf("execution" to "granted")))
        assertFalse(authority.readChange(change(text("granted"))))
        assertTrue(authority.readChange(null))
        assertEquals(ExecutionAuthority.DENIED, authority.current())
    }

    @Test
    fun `without the flag the authority never leaves unconfigured`() {
        val authority = SessionAuthority(trustFromClient = false)

        authority.readInitializationOptions(execution(text("denied")))
        assertFalse(authority.readChange(change(text("denied"))))
        authority.readInitializationOptions(execution(text("granted")))

        assertEquals(ExecutionAuthority.UNCONFIGURED, authority.current())
    }

    companion object {
        private fun text(value: String) = JsonPrimitive(value)

        private fun execution(value: JsonElement?) = JsonObject().apply {
            add("authority", JsonObject().apply { if (value != null) add("execution", value) })
        }

        @JvmStatic
        fun notGrantedOptions(): Stream<Arguments> = Stream.of(
            Arguments.of("authority without execution", execution(null)),
            Arguments.of("no authority at all", JsonObject()),
            Arguments.of("boolean execution", execution(JsonPrimitive(true))),
            Arguments.of("number execution", execution(JsonPrimitive(1))),
            Arguments.of("object execution", execution(JsonObject())),
            Arguments.of("Granted", execution(text("Granted"))),
            Arguments.of("GRANTED", execution(text("GRANTED"))),
            Arguments.of("authority is a string", JsonObject().apply { add("authority", text("granted")) }),
        )

        @JvmStatic
        fun malformedChanges(): Stream<Arguments> = Stream.of(
            Arguments.of("empty object", JsonObject()),
            Arguments.of("Granted", JsonObject().apply { add("execution", text("Granted")) }),
            Arguments.of("null", null),
        )

        @JvmStatic
        fun anyAuthorityOptions(): Stream<Arguments> = Stream.of(
            Arguments.of("granted", execution(text("granted"))),
            Arguments.of("denied", execution(text("denied"))),
            Arguments.of("missing", null),
        )
    }
}
