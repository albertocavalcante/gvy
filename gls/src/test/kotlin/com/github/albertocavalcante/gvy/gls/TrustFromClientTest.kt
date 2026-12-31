// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import com.github.albertocavalcante.gvy.build.BuildTool
import com.github.albertocavalcante.gvy.build.BuildToolFileWatcher
import com.github.albertocavalcante.gvy.build.BuildToolManager
import com.github.albertocavalcante.gvy.build.ExecutionAuthority
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ExecutionGate
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import com.github.albertocavalcante.gvy.build.gradle.GradleConnectionPool
import com.github.albertocavalcante.gvy.concurrent.Counter
import com.github.albertocavalcante.gvy.gls.cli.BspOptInTest
import com.github.albertocavalcante.gvy.gls.execution.PrepareFileExecutionParams
import com.github.albertocavalcante.gvy.gls.gradle.DependencyManager
import com.github.albertocavalcante.gvy.gls.gradle.ResolutionCallbacks
import com.github.albertocavalcante.gvy.gls.gradle.WORKSPACE_NOT_TRUSTED
import com.github.albertocavalcante.gvy.gls.gradle.awaitState
import com.github.albertocavalcante.gvy.gls.providers.dependencies.GetDependenciesParams
import com.github.albertocavalcante.gvy.gls.services.GroovyLanguageClient
import com.github.albertocavalcante.gvy.gls.services.Health
import com.github.albertocavalcante.gvy.gls.services.StatusNotification
import com.github.albertocavalcante.gvy.gls.services.dependencyLoadNotice
import com.github.albertocavalcante.gvy.gls.services.dependencyProgressText
import com.github.albertocavalcante.gvy.gls.services.untrustedStatus
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkDoneProgressCreateParams
import org.eclipse.lsp4j.WorkspaceFolder
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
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

    @Suppress("LongParameterList") // build, flag, options and client are independent aspects of the session under test
    private fun <T> session(
        build: Build,
        marker: Path,
        trustFromClient: Boolean,
        options: Any?,
        client: GroovyLanguageClient? = null,
        block: (GroovyLanguageServer) -> T,
    ): T {
        val workspace = workspace(build, marker)
        val server = GroovyLanguageServer(bspEnabled = build == Build.BSP, trustFromClient = trustFromClient)
        client?.let(server::connect)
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
    @MethodSource("notGrantedByBuild")
    fun `anything but the exact granted string denies every build`(description: String, build: Build, options: Any?) {
        assumeNativeMavenWrapper(build)
        val marker = tempDir.resolve("marker")
        val openedBefore = GradleConnectionPool.getOpenedConnectionCount()
        session(build, marker, true, options) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60), description)
        }
        assertFalse(marker.exists(), "$build ran for: $description")
        // The Gradle marker alone proves nothing offline: a connection is opened before any script runs.
        assertEquals(
            openedBefore,
            GradleConnectionPool.getOpenedConnectionCount(),
            "a Gradle connection was opened for: $description",
        )
    }

    private fun assumeNativeMavenWrapper(build: Build) = assumeFalse(
        build == Build.MAVEN && System.getProperty("os.name", "").lowercase().contains("windows"),
        "needs a POSIX mvnw",
    )

    private fun recordingClient(statuses: MutableList<StatusNotification>): GroovyLanguageClient {
        val client = mockk<GroovyLanguageClient>(relaxed = true)
        every { client.groovyStatus(any()) } answers { statuses.add(firstArg()) }
        every { client.createProgress(any<WorkDoneProgressCreateParams>()) } returns
            CompletableFuture.completedFuture(null)
        return client
    }

    private fun awaitQuiescent(statuses: List<StatusNotification>): List<StatusNotification> {
        val deadline = System.nanoTime() + 60_000_000_000L
        while (statuses.none { it.quiescent } && System.nanoTime() < deadline) Thread.sleep(50)
        val quiescent = statuses.filter { it.quiescent }
        assertTrue(quiescent.isNotEmpty(), "no quiescent groovy/status arrived within 60 s")
        return quiescent
    }

    @Test
    fun `a denied session ends with a quiescent status that says the workspace is not trusted`() {
        val statuses = CopyOnWriteArrayList<StatusNotification>()
        session(Build.BSP, tempDir.resolve("marker"), true, execution(text("denied")), recordingClient(statuses)) {
            assertEquals(untrusted, it.waitForDependencyStatus(60))
            val quiescent = awaitQuiescent(statuses)
            quiescent.forEach { status ->
                assertEquals(ExecutionGate.DENIED_MESSAGE, status.message)
                assertEquals(WORKSPACE_NOT_TRUSTED, status.errorCode)
                assertEquals(Health.Ok, status.health)
                assertNull(status.errorDetails)
            }
        }
    }

    @Test
    fun `a granted session ends with a quiescent status that does not say untrusted`() {
        val statuses = CopyOnWriteArrayList<StatusNotification>()
        val marker = tempDir.resolve("marker")
        session(Build.BSP, marker, true, execution(text("granted")), recordingClient(statuses)) {
            assertNotEquals(untrusted, it.waitForDependencyStatus(60))
            awaitQuiescent(statuses).forEach { status ->
                assertNotEquals(ExecutionGate.DENIED_MESSAGE, status.message)
                assertNotEquals(WORKSPACE_NOT_TRUSTED, status.errorCode)
            }
        }
    }

    @Test
    fun `the dependencies and file execution requests start nothing for a denied workspace`() {
        val marker = tempDir.resolve("marker")
        val client = recordingClient(CopyOnWriteArrayList())
        session(Build.GRADLE, marker, true, execution(text("denied")), client) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60))
            val openedBefore = GradleConnectionPool.getOpenedConnectionCount()
            val workspace = tempDir.resolve("workspace-GRADLE")
            val script = workspace.resolve("hello.groovy")
            script.writeText("println 'hello'")
            val uri = script.toUri().toString()
            server.textDocumentService.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(uri, "groovy", 1, "println 'hello'")),
            )

            val dependencies = server.getDependencies(GetDependenciesParams(workspace.toUri().toString()))
                .get(30, TimeUnit.SECONDS)
            assertEquals(emptyList(), dependencies.dependencies)

            // A denied session rejects both project and standalone execution even if params.trusted is true.
            val response = server.prepareFileExecution(
                PrepareFileExecutionParams(
                    uri = uri,
                    version = 1,
                    action = "run",
                    trusted = true,
                    forceProject = true,
                    savedScopeDirectory = workspace.toRealPath().toString(),
                ),
            ).get(30, TimeUnit.SECONDS)
            assertEquals("unavailable", response.kind)
            assertTrue(
                response.reason.orEmpty().contains("Trust the workspace"),
                "unexpected response: $response",
            )

            val standaloneResponse = server.prepareFileExecution(
                PrepareFileExecutionParams(
                    uri = uri,
                    version = 1,
                    action = "run",
                    trusted = true,
                    contextId = "standalone",
                ),
            ).get(30, TimeUnit.SECONDS)
            assertEquals("unavailable", standaloneResponse.kind)
            assertTrue(
                standaloneResponse.reason.orEmpty().contains("Trust the workspace"),
                "unexpected standalone response: $standaloneResponse",
            )

            assertEquals(
                openedBefore,
                GradleConnectionPool.getOpenedConnectionCount(),
                "a request opened a Gradle connection for a denied workspace",
            )
        }
        assertFalse(marker.exists(), "a request ran the Gradle build of a denied workspace")
    }

    @Test
    fun `the dependency manager stops at the gate before it asks its tool for anything`() {
        val calls = Counter()
        val tool = object : BuildTool {
            override val name = "Fake"
            override fun canHandle(workspaceRoot: Path) = true
            override fun resolve(workspaceRoot: Path, onProgress: ((String) -> Unit)?): WorkspaceResolution {
                calls.increment()
                return WorkspaceResolution(emptyList(), emptyList())
            }

            override fun createWatcher(
                coroutineScope: CoroutineScope,
                onChange: (Path) -> Unit,
            ): BuildToolFileWatcher? {
                calls.increment()
                return null
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = DependencyManager(
            BuildToolManager(listOf(tool)),
            scope,
            ExecutionAuthoritySource { ExecutionAuthority.DENIED },
        )
        try {
            manager.startAsyncResolution(tempDir, ResolutionCallbacks(onComplete = {}), enableFileWatching = true)
            runBlocking { manager.awaitState(DependencyManager.State.COMPLETED) }

            assertEquals(0L, calls.value, "the tool was used for a denied workspace")
            assertEquals(untrusted, manager.publication.status)
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun `a grant that arrives after shutdown is ignored`() {
        val marker = tempDir.resolve("marker")
        val statuses = CopyOnWriteArrayList<StatusNotification>()
        lateinit var server: GroovyLanguageServer
        session(Build.BSP, marker, true, execution(text("denied")), recordingClient(statuses)) {
            server = it
            assertEquals(untrusted, it.waitForDependencyStatus(60))
            awaitQuiescent(statuses)
        }
        statuses.clear()

        // Without the shutdown guard, a reimport would synchronously announce that it resolves the build again.
        server.authorityChanged(change(text("granted")))

        assertEquals(emptyList<StatusNotification>(), statuses.toList(), "a grant after shutdown restarted the import")
        assertFalse(marker.exists(), "a grant after shutdown started a build")
    }

    @Test
    fun `only the healthy final update of an untrusted session is rewritten`() {
        val seen = mutableListOf<List<Any?>>()
        val wrapped = untrustedStatus { health, quiescent, message, indexed, total, errorCode, details ->
            seen.add(listOf(health, quiescent, message, indexed, total, errorCode, details))
        }

        wrapped(Health.Ok, true, "Ready", 3, 3, null, null)
        wrapped(Health.Warning, true, "Indexing failed: boom", 1, 3, null, null)
        wrapped(Health.Ok, false, "Indexing", 1, 3, null, null)

        assertEquals<List<List<Any?>>>(
            listOf(
                listOf(Health.Ok, true, ExecutionGate.DENIED_MESSAGE, 3, 3, WORKSPACE_NOT_TRUSTED, null),
                listOf(Health.Warning, true, "Indexing failed: boom", 1, 3, null, null),
                listOf(Health.Ok, false, "Indexing", 1, 3, null, null),
            ),
            seen,
        )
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
    fun `without the flag the authority field is ignored and builds are never imported`(
        description: String,
        options: Any?,
    ) {
        val marker = tempDir.resolve("marker")
        val openedBefore = GradleConnectionPool.getOpenedConnectionCount()
        session(Build.BSP, marker, false, options) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60), description)
        }
        assertFalse(marker.exists(), "the build ran without the flag: $description")
        assertEquals(
            openedBefore,
            GradleConnectionPool.getOpenedConnectionCount(),
            "a Gradle connection was opened without the flag: $description",
        )
    }

    @Test
    fun `without the flag the change notification is ignored and builds stay off`() {
        val marker = tempDir.resolve("marker")
        session(Build.BSP, marker, false, execution(text("denied"))) { server ->
            assertEquals(untrusted, server.waitForDependencyStatus(60))

            server.authorityChanged(change(text("granted")))

            assertEquals(untrusted, server.waitForDependencyStatus(60))
        }
        assertFalse(marker.exists(), "gvy/authorityChanged started a build without --trust-from-client")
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
    fun `without the flag the authority stays unconfigured and denied by the gate`() {
        val authority = SessionAuthority(trustFromClient = false)

        authority.readInitializationOptions(execution(text("denied")))
        assertFalse(authority.readChange(change(text("denied"))))
        authority.readInitializationOptions(execution(text("granted")))

        assertEquals(ExecutionAuthority.UNCONFIGURED, authority.current())
        assertNull(ExecutionGate.permit(authority.current()))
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
        fun notGrantedByBuild(): Stream<Arguments> = Build.entries.stream().flatMap { build ->
            notGrantedOptions().map { Arguments.of("$build: ${it.get()[0]}", build, it.get()[1]) }
        }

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
