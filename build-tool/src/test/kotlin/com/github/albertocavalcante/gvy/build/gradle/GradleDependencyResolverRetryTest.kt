// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ResolutionCancellation
import com.github.albertocavalcante.gvy.build.ResolutionCodes
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.concurrent.Counter
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.gradle.tooling.BuildCancelledException
import org.gradle.tooling.CancellationToken
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.ModelBuilder
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.model.DomainObjectSet
import org.gradle.tooling.model.build.BuildEnvironment
import org.gradle.tooling.model.idea.IdeaModule
import org.gradle.tooling.model.idea.IdeaProject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class GradleDependencyResolverRetryTest {

    private class EmptyIdeaModules :
        AbstractMutableSet<IdeaModule>(),
        DomainObjectSet<IdeaModule> {
        override val size: Int = 0
        override fun iterator(): MutableIterator<IdeaModule> = mutableSetOf<IdeaModule>().iterator()
        override fun add(element: IdeaModule): Boolean = throw UnsupportedOperationException("empty fixture")
        override fun getAll(): List<IdeaModule> = emptyList()
        override fun getAt(index: Int): IdeaModule = throw IndexOutOfBoundsException("empty fixture")
    }

    @Test
    fun `empty tooling module fixture has genuine empty set behavior`() {
        val modules = EmptyIdeaModules()
        assertTrue(modules.isEmpty())
        assertFalse(modules.iterator().hasNext())
        assertTrue(modules.getAll().isEmpty())
        assertThrows<IndexOutOfBoundsException> { modules.getAt(0) }
    }

    @Test
    fun `retries with isolated Gradle user home when init scripts break model fetch`(
        @TempDir projectDir: Path,
        @TempDir fakeHome: Path,
    ) {
        projectDir.resolve("build.gradle").toFile().writeText(
            """
            plugins { id 'java' }
            """.trimIndent(),
        )

        val connectionFactory = mockk<GradleConnectionFactory>()

        val firstConnection = mockk<ProjectConnection>()
        val secondConnection = mockk<ProjectConnection>()

        val modelBuilder = mockk<ModelBuilder<IdeaProject>>()

        every { modelBuilder.withCancellationToken(any()) } returns modelBuilder
        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJvmArguments(any(), any()) } returns modelBuilder

        val error = RuntimeException(
            "Could not open cp_init generic class cache for initialization script '~/.gradle/init.d/foo.gradle'",
        )
        // Fail both attempts; this test only asserts we try an isolated user home fallback.
        every { modelBuilder.get() } throws error
        val buildEnvBuilder = mockk<ModelBuilder<BuildEnvironment>>(relaxed = true)
        every { buildEnvBuilder.withCancellationToken(any()) } returns buildEnvBuilder
        every { buildEnvBuilder.withArguments(*anyVararg()) } returns buildEnvBuilder
        every { buildEnvBuilder.setJvmArguments(*anyVararg()) } returns buildEnvBuilder
        val buildEnvironment = mockk<BuildEnvironment>(relaxed = true)
        every { firstConnection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { secondConnection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "8.5"

        every { firstConnection.model(IdeaProject::class.java) } returns modelBuilder
        every { secondConnection.model(IdeaProject::class.java) } returns modelBuilder

        val gradleUserHomeArgs = mutableListOf<File?>()
        val connections = listOf(firstConnection, secondConnection)
        var callCount = 0

        every { connectionFactory.getConnection(any(), any()) } answers {
            gradleUserHomeArgs.add(secondArg())
            connections[callCount++]
        }

        val resolver = GradleBuildTool(
            connectionFactory = connectionFactory,
            retryConfig = GradleDependencyResolver.RetryConfig(
                initialDelayMs = 0,
                isolatedUserHome = { IsolatedGradleUserHome.under(fakeHome.toString()) },
            ),
            authority = ExecutionAuthoritySource.GRANTED,
        )

        val result = resolver.resolve(workspaceRoot = projectDir, onProgress = null)

        assertEquals(0, result.dependencies.size)
        assertEquals(0, result.sourceDirectories.size)

        verify(exactly = 2) { connectionFactory.getConnection(any(), any()) }
        assertEquals(2, gradleUserHomeArgs.size)
        assertNull(gradleUserHomeArgs[0], "First attempt should use the default Gradle user home")

        val isolated = gradleUserHomeArgs[1]
        assertNotNull(isolated, "Retry attempt should use an isolated Gradle user home directory")
        assertEquals("gradle-user-home", isolated.name)
        assertEquals(".groovy-lsp", isolated.parentFile.name)
        assertTrue(isolated.exists(), "Retry attempt should create the isolated Gradle user home directory")
        assertTrue(isolated.isDirectory, "Isolated Gradle user home should be a directory")
        assertEquals(fakeHome.resolve(".groovy-lsp/gradle-user-home").toFile(), isolated)
        if (supportsPosix(fakeHome)) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(isolated.toPath())))
        }
    }

    @Test
    fun `refuses a world-writable isolated home and returns the original failure`(
        @TempDir projectDir: Path,
        @TempDir fakeHome: Path,
    ) {
        assumeTrue(supportsPosix(fakeHome), "POSIX permissions required")
        val isolated = createOwnerOnlyParent(fakeHome).resolve("gradle-user-home")
        Files.createDirectory(isolated)
        Files.setPosixFilePermissions(isolated, PosixFilePermissions.fromString("rwxrwxrwx"))
        val fixture =
            ModelFetchFixture(projectDir, isolatedUserHome = { IsolatedGradleUserHome.under(fakeHome.toString()) }) {
                error(INIT_SCRIPT_FAILURE)
            }

        val result = fixture.resolve()

        assertEquals(1, fixture.connectionsOpened, "An untrusted home must never reach Gradle")
        assertEquals(listOf<File?>(null), fixture.userHomeArgs.toList())
        assertEquals(ResolutionCodes.INIT_SCRIPT_ERROR, assertIs<ResolutionStatus.Failed>(result.status).code)
        assertTrue(Files.getPosixFilePermissions(isolated).contains(PosixFilePermission.OTHERS_WRITE), "not repaired")
    }

    @Test
    fun `refuses a symlinked isolated home on the resolve path`(@TempDir projectDir: Path, @TempDir fakeHome: Path) {
        createSymlinkedIsolatedHome(fakeHome)
        val fixture = ModelFetchFixture(
            projectDir,
            isolatedUserHome = { IsolatedGradleUserHome.under(fakeHome.toString()) },
        ) { error(INIT_SCRIPT_FAILURE) }

        val result = fixture.resolve()

        assertEquals(1, fixture.connectionsOpened)
        assertEquals(listOf<File?>(null), fixture.userHomeArgs.toList())
        assertEquals(ResolutionCodes.INIT_SCRIPT_ERROR, assertIs<ResolutionStatus.Failed>(result.status).code)
    }

    @Test
    fun `no trusted isolated home on the model fetch path rethrows the first failure`(@TempDir projectDir: Path) {
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { null }) { error(INIT_SCRIPT_FAILURE) }

        val failure = assertThrows<IllegalStateException> { fixture.fetchIdeaProject() }

        assertEquals(INIT_SCRIPT_FAILURE, failure.message)
        assertEquals(1, fixture.connectionsOpened)
    }

    @Test
    fun `refuses a world-writable isolated home on the model fetch path`(
        @TempDir projectDir: Path,
        @TempDir fakeHome: Path,
    ) {
        assumeTrue(supportsPosix(fakeHome), "POSIX permissions required")
        val isolated = createOwnerOnlyParent(fakeHome).resolve("gradle-user-home")
        Files.createDirectory(isolated)
        Files.setPosixFilePermissions(isolated, PosixFilePermissions.fromString("rwxrwxrwx"))
        val fixture =
            ModelFetchFixture(projectDir, isolatedUserHome = { IsolatedGradleUserHome.under(fakeHome.toString()) }) {
                error(INIT_SCRIPT_FAILURE)
            }

        assertThrows<IllegalStateException> { fixture.fetchIdeaProject() }

        assertEquals(1, fixture.connectionsOpened)
        assertEquals(listOf<File?>(null), fixture.userHomeArgs.toList())
    }

    @Test
    fun `refuses a symlinked isolated home on the model fetch path`(
        @TempDir projectDir: Path,
        @TempDir fakeHome: Path,
    ) {
        createSymlinkedIsolatedHome(fakeHome)
        val fixture = ModelFetchFixture(
            projectDir,
            isolatedUserHome = { IsolatedGradleUserHome.under(fakeHome.toString()) },
        ) { error(INIT_SCRIPT_FAILURE) }

        assertThrows<IllegalStateException> { fixture.fetchIdeaProject() }

        assertEquals(1, fixture.connectionsOpened)
        assertEquals(listOf<File?>(null), fixture.userHomeArgs.toList())
    }

    @Test
    fun `a trusted isolated home on the model fetch path is used for the retry`(
        @TempDir projectDir: Path,
        @TempDir fakeHome: Path,
    ) {
        val fixture =
            ModelFetchFixture(projectDir, isolatedUserHome = {
                IsolatedGradleUserHome.under(fakeHome.toString())
            }) { call ->
                if (call == 1) error(INIT_SCRIPT_FAILURE)
            }

        fixture.fetchIdeaProject()

        assertEquals(2, fixture.connectionsOpened)
        assertEquals(fakeHome.resolve(".groovy-lsp/gradle-user-home").toFile(), fixture.userHomeArgs[1])
    }

    private fun createSymlinkedIsolatedHome(fakeHome: Path) {
        val target = Files.createDirectories(fakeHome.resolve("elsewhere"))
        val link = createOwnerOnlyParent(fakeHome).resolve("gradle-user-home")
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "Symbolic links unavailable: $e")
        }
    }

    @Test
    fun `a throwing provider keeps the original failure on the resolve path`(@TempDir projectDir: Path) {
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { throw SecurityException("denied") }) {
            error(INIT_SCRIPT_FAILURE)
        }

        val result = fixture.resolve()

        assertEquals(1, fixture.connectionsOpened)
        assertEquals(ResolutionCodes.INIT_SCRIPT_ERROR, assertIs<ResolutionStatus.Failed>(result.status).code)
    }

    @Test
    fun `a throwing provider rethrows the first failure on the model fetch path`(@TempDir projectDir: Path) {
        val providerFailure = SecurityException("denied")
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { throw providerFailure }) {
            error(INIT_SCRIPT_FAILURE)
        }

        val failure = assertThrows<IllegalStateException> { fixture.fetchIdeaProject() }

        assertEquals(INIT_SCRIPT_FAILURE, failure.message)
        assertEquals(listOf<Throwable>(providerFailure), failure.suppressed.toList())
        assertEquals(1, fixture.connectionsOpened)
    }

    /** Creates `.groovy-lsp` rwx------ so that a refusal in these tests comes from the leaf check, not the parent. */
    private fun createOwnerOnlyParent(fakeHome: Path): Path {
        val parent = Files.createDirectories(fakeHome.resolve(".groovy-lsp"))
        if (supportsPosix(fakeHome)) {
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"))
        }
        return parent
    }

    @Test
    fun `a cancellation thrown by the provider ends the resolve path as cancelled`(@TempDir projectDir: Path) {
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { throw CancellationException("stop") }) {
            error(INIT_SCRIPT_FAILURE)
        }

        assertThrows<CancellationException> { fixture.resolve() }
        assertEquals(1, fixture.connectionsOpened)
    }

    @Test
    fun `a cancellation thrown by the provider ends the model fetch path as cancelled`(@TempDir projectDir: Path) {
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { throw CancellationException("stop") }) {
            error(INIT_SCRIPT_FAILURE)
        }

        assertThrows<CancellationException> { fixture.fetchIdeaProject() }
        assertEquals(1, fixture.connectionsOpened)
    }

    @Test
    fun `cancelling during the lookup wins on the resolve path`(@TempDir projectDir: Path) {
        val cancellation = ResolutionCancellation()
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { cancellation.cancel().let { null } }) {
            error(INIT_SCRIPT_FAILURE)
        }

        assertThrows<CancellationException> { fixture.resolve(cancellation) }
        assertEquals(1, fixture.connectionsOpened)
    }

    @Test
    fun `cancelling during the lookup wins on the model fetch path`(@TempDir projectDir: Path) {
        val cancellation = ResolutionCancellation()
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { cancellation.cancel().let { null } }) {
            error(INIT_SCRIPT_FAILURE)
        }

        assertThrows<CancellationException> { fixture.fetchIdeaProject(cancellation) }
        assertEquals(1, fixture.connectionsOpened)
    }

    @Test
    fun `an Error from the provider propagates on the resolve path`(@TempDir projectDir: Path) {
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { throw LookupError() }) {
            error(INIT_SCRIPT_FAILURE)
        }

        assertThrows<LookupError> { fixture.resolve() }
        assertEquals(1, fixture.connectionsOpened)
    }

    @Test
    fun `an Error from the provider propagates on the model fetch path`(@TempDir projectDir: Path) {
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { throw LookupError() }) {
            error(INIT_SCRIPT_FAILURE)
        }

        assertThrows<LookupError> { fixture.fetchIdeaProject() }
        assertEquals(1, fixture.connectionsOpened)
    }

    @Test
    fun `an interrupted provider restores the interrupt flag and keeps the original failure`(
        @TempDir projectDir: Path,
    ) {
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { throw InterruptedException("stop") }) {
            error(INIT_SCRIPT_FAILURE)
        }

        try {
            val failure = assertThrows<IllegalStateException> { fixture.fetchIdeaProject() }

            assertEquals(INIT_SCRIPT_FAILURE, failure.message)
            assertTrue(Thread.currentThread().isInterrupted, "Interrupt status must be preserved for the caller")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `cancelling during the lookup stops the model fetch even when a trusted home is returned`(
        @TempDir projectDir: Path,
        @TempDir fakeHome: Path,
    ) {
        val cancellation = ResolutionCancellation()
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = {
            cancellation.cancel()
            IsolatedGradleUserHome.under(fakeHome.toString())
        }) { error(INIT_SCRIPT_FAILURE) }

        assertThrows<CancellationException> { fixture.fetchIdeaProject(cancellation) }
        assertEquals(1, fixture.connectionsOpened)
        assertEquals(listOf<File?>(null), fixture.userHomeArgs.toList())
    }

    @Test
    fun `an interrupted provider restores the interrupt flag on the resolve path`(@TempDir projectDir: Path) {
        val fixture = ModelFetchFixture(projectDir, isolatedUserHome = { throw InterruptedException("stop") }) {
            error(INIT_SCRIPT_FAILURE)
        }

        try {
            val result = fixture.resolve()

            assertEquals(1, fixture.connectionsOpened)
            assertEquals(ResolutionCodes.INIT_SCRIPT_ERROR, assertIs<ResolutionStatus.Failed>(result.status).code)
            assertTrue(Thread.currentThread().isInterrupted, "Interrupt status must be preserved for the caller")
        } finally {
            Thread.interrupted()
        }
    }

    private class LookupError : Error("lookup failed")

    private fun supportsPosix(path: Path) = path.fileSystem.supportedFileAttributeViews().contains("posix")

    @Test
    fun `does not retry when model fetch fails for unrelated reasons`(@TempDir projectDir: Path) {
        projectDir.resolve("build.gradle").toFile().writeText(
            """
            plugins { id 'java' }
            """.trimIndent(),
        )

        val connectionFactory = mockk<GradleConnectionFactory>()
        val connection = mockk<ProjectConnection>()
        val modelBuilder = mockk<ModelBuilder<IdeaProject>>()
        every { modelBuilder.withCancellationToken(any()) } returns modelBuilder
        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJvmArguments(any(), any()) } returns modelBuilder
        every { modelBuilder.get() } throws RuntimeException("some other failure")
        every { connection.model(IdeaProject::class.java) } returns modelBuilder

        every { connectionFactory.getConnection(any(), any()) } returns connection

        val resolver = GradleBuildTool(
            connectionFactory = connectionFactory,
            retryConfig = GradleDependencyResolver.RetryConfig(initialDelayMs = 0),
            authority = ExecutionAuthoritySource.GRANTED,
        )
        resolver.resolve(workspaceRoot = projectDir, onProgress = null)

        verify(exactly = 1) { connectionFactory.getConnection(any(), any()) }
        verify { connectionFactory.getConnection(any(), null) }
    }

    @Test
    fun `retries on lock timeout exception and succeeds on second attempt`(@TempDir projectDir: Path) {
        projectDir.resolve("build.gradle").toFile().writeText(
            """
            plugins { id 'java' }
            """.trimIndent(),
        )

        val connectionFactory = mockk<GradleConnectionFactory>()
        val connection = mockk<ProjectConnection>()
        val modelBuilder = mockk<ModelBuilder<IdeaProject>>()
        every { modelBuilder.withCancellationToken(any()) } returns modelBuilder
        val ideaProject = mockk<IdeaProject>()
        val emptyModules = EmptyIdeaModules()

        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJvmArguments(any(), any()) } returns modelBuilder
        every { ideaProject.modules } returns emptyModules

        val buildEnvBuilder = mockk<ModelBuilder<BuildEnvironment>>(relaxed = true)

        every { buildEnvBuilder.withCancellationToken(any()) } returns buildEnvBuilder
        every { buildEnvBuilder.withArguments(*anyVararg()) } returns buildEnvBuilder
        every { buildEnvBuilder.setJvmArguments(*anyVararg()) } returns buildEnvBuilder
        val buildEnvironment = mockk<BuildEnvironment>(relaxed = true)
        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "8.5"

        // First attempt fails with lock timeout, second succeeds
        val lockTimeoutError = RuntimeException(
            "Timeout waiting to lock build logic queue. It is currently in use by another process.",
        )
        var callCount = 0
        every { modelBuilder.get() } answers {
            callCount++
            if (callCount == 1) {
                throw lockTimeoutError
            }
            ideaProject
        }
        every { connection.model(IdeaProject::class.java) } returns modelBuilder
        every { connectionFactory.getConnection(any(), any()) } returns connection

        // Use zero-delay config for fast test execution
        val fastRetryConfig = GradleDependencyResolver.RetryConfig(
            maxAttempts = 4,
            initialDelayMs = 0L,
            backoffMultiplier = 1.0,
        )
        val resolver = GradleBuildTool(
            connectionFactory = connectionFactory,
            retryConfig = fastRetryConfig,
            authority = ExecutionAuthoritySource.GRANTED,
        )
        val result = resolver.resolve(workspaceRoot = projectDir, onProgress = null)

        // Verify it retried and succeeded
        assertEquals(0, result.dependencies.size) // Empty project, no deps
        assertEquals(2, callCount, "Should have retried after lock timeout")
    }

    @Test
    fun `gives up after max retry attempts on persistent lock timeout`(@TempDir projectDir: Path) {
        projectDir.resolve("build.gradle").toFile().writeText(
            """
            plugins { id 'java' }
            """.trimIndent(),
        )

        val connectionFactory = mockk<GradleConnectionFactory>()
        val connection = mockk<ProjectConnection>()
        val modelBuilder = mockk<ModelBuilder<IdeaProject>>()
        every { modelBuilder.withCancellationToken(any()) } returns modelBuilder

        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJvmArguments(any(), any()) } returns modelBuilder

        val buildEnvBuilder = mockk<ModelBuilder<BuildEnvironment>>(relaxed = true)

        every { buildEnvBuilder.withCancellationToken(any()) } returns buildEnvBuilder
        every { buildEnvBuilder.withArguments(*anyVararg()) } returns buildEnvBuilder
        every { buildEnvBuilder.setJvmArguments(*anyVararg()) } returns buildEnvBuilder
        val buildEnvironment = mockk<BuildEnvironment>(relaxed = true)
        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "8.5"

        // Always fail with lock timeout
        val lockTimeoutError = RuntimeException(
            "Timeout waiting to lock build logic queue. It is currently in use by another process.",
        )
        var attemptCount = 0
        every { modelBuilder.get() } answers {
            attemptCount++
            throw lockTimeoutError
        }
        every { connection.model(IdeaProject::class.java) } returns modelBuilder
        every { connectionFactory.getConnection(any(), any()) } returns connection

        // Use zero-delay config for fast test execution
        val fastRetryConfig = GradleDependencyResolver.RetryConfig(
            maxAttempts = 4,
            initialDelayMs = 0L,
            backoffMultiplier = 1.0,
        )
        val resolver = GradleBuildTool(
            connectionFactory = connectionFactory,
            retryConfig = fastRetryConfig,
            authority = ExecutionAuthoritySource.GRANTED,
        )
        val result = resolver.resolve(workspaceRoot = projectDir, onProgress = null)

        // Should have tried MAX_ATTEMPTS (4) times then given up
        assertEquals(4, attemptCount, "Should have retried 4 times before giving up")
        assertEquals(0, result.dependencies.size)
        assertEquals(0, result.sourceDirectories.size)
    }

    @Test
    fun `retries transient distribution download timeout and succeeds on next attempt`(@TempDir projectDir: Path) {
        val downloadTimeout = GradleConnectionException(
            "Could not install Gradle distribution from '$DISTRIBUTION_URL'.",
            IOException(
                "Downloading from $DISTRIBUTION_URL failed: timeout (10000ms)",
                SocketTimeoutException("Read timed out"),
            ),
        )
        val fixture = ModelFetchFixture(projectDir) { call -> if (call == 1) throw downloadTimeout }

        val result = fixture.resolve()

        assertEquals(2, fixture.modelCalls, "Should retry after a transient distribution download timeout")
        assertTrue(result.isUsable, "Second attempt succeeded, so resolution should be usable")
    }

    @Test
    fun `does not retry distribution download that returned HTTP 404`(@TempDir projectDir: Path) {
        val notFound = GradleConnectionException(
            "Could not install Gradle distribution from '$DISTRIBUTION_URL'.",
            IOException("Server returned HTTP response code: 404 for URL: $DISTRIBUTION_URL"),
        )
        val fixture = ModelFetchFixture(projectDir) { throw notFound }

        val result = fixture.resolve()

        assertEquals(1, fixture.modelCalls, "A missing distribution version is deterministic and must not be retried")
        assertFalse(result.isUsable)
    }

    @Test
    fun `stops retrying transient failures once the resolving thread is interrupted`(@TempDir projectDir: Path) {
        val lockTimeout = RuntimeException("Timeout waiting to lock build logic queue.")
        val fixture = ModelFetchFixture(projectDir) {
            Thread.currentThread().interrupt()
            throw lockTimeout
        }

        try {
            val result = fixture.resolve()

            assertEquals(1, fixture.modelCalls, "An interrupted (cancelled) resolution must not keep retrying")
            assertFalse(result.isUsable)
            assertTrue(Thread.currentThread().isInterrupted, "Interrupt status must be preserved for the caller")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `cancelling during retry backoff ends the resolution within one step`(@TempDir projectDir: Path) {
        val firstFailure = CountDownLatch(1)
        // A backoff far longer than the bound: only cancellation can end it in time.
        val slowRetries = GradleDependencyResolver.RetryConfig(maxAttempts = 4, initialDelayMs = 60_000L)
        val fixture = ModelFetchFixture(projectDir, slowRetries) {
            firstFailure.countDown()
            error("Timeout waiting to lock build logic queue.")
        }
        val cancellation = ResolutionCancellation()

        val resolution = CompletableFuture.supplyAsync { fixture.resolve(cancellation) }
        assertTrue(firstFailure.await(BOUND_SECONDS, TimeUnit.SECONDS), "First attempt never ran")
        cancellation.cancel()

        assertCancelledWithinBound(resolution)
        assertEquals(1, fixture.modelCalls, "A cancelled resolution must not start another attempt")
    }

    @Test
    fun `cancelling a blocked model fetch cancels its tooling api token and does not retry`(@TempDir projectDir: Path) {
        val fetching = CountDownLatch(1)
        val fixture = ModelFetchFixture(projectDir) {
            fetching.countDown()
            val token = tokens.lastOrNull() ?: fail("IdeaProject fetch ran without a cancellation token")
            // Stands in for the Tooling API, which polls its token while an operation or download runs.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BOUND_SECONDS)
            while (!token.isCancellationRequested && System.nanoTime() < deadline) Thread.onSpinWait()
            throw BuildCancelledException("Build cancelled.")
        }
        val cancellation = ResolutionCancellation()

        val resolution = CompletableFuture.supplyAsync { fixture.resolve(cancellation) }
        assertTrue(fetching.await(BOUND_SECONDS, TimeUnit.SECONDS), "Model fetch never started")
        cancellation.cancel()

        assertCancelledWithinBound(resolution)
        assertTrue(fixture.tokens.single().isCancellationRequested, "The Tooling API token must be cancelled")
        assertEquals(1, fixture.modelCalls, "A cancelled fetch must not be retried")
        assertEquals(1, fixture.connectionsOpened, "A cancelled fetch must not fall back to an isolated user home")
    }

    @Test
    fun `an already cancelled resolution never connects`(@TempDir projectDir: Path) {
        val fixture = ModelFetchFixture(projectDir) {}
        val cancellation = ResolutionCancellation().apply { cancel() }

        assertThrows<CancellationException> { fixture.resolve(cancellation) }
        assertEquals(0, fixture.connectionsOpened)
    }

    private fun assertCancelledWithinBound(resolution: CompletableFuture<*>) {
        val failure = assertThrows<ExecutionException>("Resolution was not cancelled within ${BOUND_SECONDS}s") {
            resolution.get(BOUND_SECONDS, TimeUnit.SECONDS)
        }
        assertIs<CancellationException>(failure.cause, "Expected cancellation, got ${failure.cause}")
    }

    /** Mocks one connection whose IdeaProject fetch runs [onModelFetch] with the 1-based call number. */
    private class ModelFetchFixture(
        private val projectDir: Path,
        retryConfig: GradleDependencyResolver.RetryConfig = ZERO_DELAY_RETRIES,
        isolatedUserHome: () -> TrustedGradleUserHome? = { null },
        onModelFetch: ModelFetchFixture.(Int) -> Unit,
    ) {
        private val modelCallCount = Counter()
        private val connectionCount = Counter()

        /** IdeaProject fetches started. */
        val modelCalls: Int
            get() = modelCallCount.value.toInt()

        /** Connections requested, including the isolated-user-home fallback. */
        val connectionsOpened: Int
            get() = connectionCount.value.toInt()

        /** Tooling API tokens attached to IdeaProject fetches, in call order. */
        val tokens = CopyOnWriteArrayList<CancellationToken>()

        private val effectiveRetryConfig = retryConfig.copy(isolatedUserHome = isolatedUserHome)

        /** Gradle user home argument of each connection requested, in order. */
        val userHomeArgs = CopyOnWriteArrayList<File?>()

        private val connectionFactory = mockk<GradleConnectionFactory>()

        init {
            projectDir.resolve("build.gradle").toFile().writeText("plugins { id 'java' }")
            val connection = mockk<ProjectConnection>()
            val modelBuilder = mockk<ModelBuilder<IdeaProject>>()
            every { modelBuilder.withCancellationToken(any()) } answers {
                tokens.add(firstArg())
                modelBuilder
            }
            val ideaProject = mockk<IdeaProject>()
            every { ideaProject.modules } returns EmptyIdeaModules()
            every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
            every { modelBuilder.setJvmArguments(any(), any()) } returns modelBuilder
            every { modelBuilder.get() } answers {
                // The call's own number, even when fetches overlap.
                onModelFetch(modelCallCount.increment().toInt())
                ideaProject
            }
            val buildEnvBuilder = mockk<ModelBuilder<BuildEnvironment>>(relaxed = true)
            every { buildEnvBuilder.withCancellationToken(any()) } returns buildEnvBuilder
            every { buildEnvBuilder.withArguments(*anyVararg()) } returns buildEnvBuilder
            every { buildEnvBuilder.setJvmArguments(*anyVararg()) } returns buildEnvBuilder
            val buildEnvironment = mockk<BuildEnvironment>(relaxed = true)
            every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
            every { buildEnvBuilder.get() } returns buildEnvironment
            every { buildEnvironment.gradle.gradleVersion } returns "8.5"
            every { connection.model(IdeaProject::class.java) } returns modelBuilder
            every { connectionFactory.getConnection(any(), any()) } answers {
                connectionCount.increment()
                userHomeArgs.add(secondArg())
                connection
            }
        }

        fun resolve(cancellation: ResolutionCancellation = ResolutionCancellation()) = GradleBuildTool(
            connectionFactory = connectionFactory,
            retryConfig = effectiveRetryConfig,
            authority = ExecutionAuthoritySource.GRANTED,
        ).resolve(workspaceRoot = projectDir, onProgress = null, cancellation = cancellation)

        fun fetchIdeaProject(cancellation: ResolutionCancellation = ResolutionCancellation()) =
            GradleDependencyResolver(
                connectionFactory = connectionFactory,
                retryConfig = effectiveRetryConfig,
                authority = ExecutionAuthoritySource.GRANTED,
            ).fetchIdeaProject(projectDir, cancellation)
    }

    private companion object {
        val ZERO_DELAY_RETRIES = GradleDependencyResolver.RetryConfig(
            maxAttempts = 4,
            initialDelayMs = 0L,
            backoffMultiplier = 1.0,
        )
        const val BOUND_SECONDS = 5L
        const val INIT_SCRIPT_FAILURE = "Could not open cp_init generic class cache for initialization script"

        const val DISTRIBUTION_URL = "https://services.gradle.org/distributions/gradle-9.2.1-bin.zip"
    }
}
