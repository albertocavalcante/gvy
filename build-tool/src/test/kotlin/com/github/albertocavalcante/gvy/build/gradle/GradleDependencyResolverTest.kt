// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.gradle.tooling.ModelBuilder
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.model.build.BuildEnvironment
import org.gradle.tooling.model.idea.IdeaProject
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class GradleDependencyResolverTest {

    private val connectionFactory = mockk<GradleConnectionFactory>()
    private val compatibilityService = mockk<GradleCompatibilityService>()
    private val failureAnalyzer = mockk<GradleFailureAnalyzer>()

    private val connection = mockk<ProjectConnection>(relaxed = true)
    private val modelBuilder = mockk<ModelBuilder<IdeaProject>>(relaxed = true)
    private val buildEnvBuilder = mockk<ModelBuilder<BuildEnvironment>>(relaxed = true)
    private val buildEnvironment = mockk<BuildEnvironment>(relaxed = true)
    private val ideaProject = mockk<IdeaProject>(relaxed = true)

    init {
        // Builders are fluent: the resolver attaches a cancellation token and keeps using the same builder.
        every { modelBuilder.withCancellationToken(any()) } returns modelBuilder
        every { buildEnvBuilder.withCancellationToken(any()) } returns buildEnvBuilder
        every { buildEnvBuilder.withArguments(*anyVararg()) } returns buildEnvBuilder
        every { buildEnvBuilder.setJvmArguments(*anyVararg()) } returns buildEnvBuilder
    }

    @Test
    fun `should set java home on model builder when configured`() {
        // Given
        val projectDir = Paths.get("/tmp/project")
        val javaHome = Paths.get("/tmp/jdk21")

        // Setup mocks
        every { connectionFactory.getConnection(any(), any()) } returns connection

        // Return our modelBuilder mock instead of a relaxed one
        every { connection.model(IdeaProject::class.java) } returns modelBuilder
        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every {
            modelBuilder.setJvmArguments("-Xmx1g", "-XX:+UseG1GC")
        } returns modelBuilder
        every { modelBuilder.setJavaHome(any()) } returns modelBuilder

        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "8.5"

        // Assume compatible
        every { compatibilityService.checkCompatibility(any(), any()) } returns GradleRuntimeSupport.SUPPORTED
        every { modelBuilder.get() } returns ideaProject

        // For relaxed or missing answers in failure analyzer
        every { failureAnalyzer.isTransient(any()) } returns false
        every { failureAnalyzer.isInitScriptError(any()) } returns false

        // When
        val resolver = GradleDependencyResolver(
            connectionFactory = connectionFactory,
            compatibilityService = compatibilityService,
            failureAnalyzer = failureAnalyzer,
            javaHome = javaHome,
            authority = ExecutionAuthoritySource.GRANTED,
        )
        resolver.resolveDependencies(projectDir)

        // Then
        verify { modelBuilder.setJavaHome(javaHome.toFile()) }
    }

    @Test
    fun `should capture jdk major version from release file`(
        @org.junit.jupiter.api.io.TempDir tempDir: java.nio.file.Path,
    ) {
        // Given
        val jdkHome = tempDir.resolve("jdk-17")
        java.nio.file.Files.createDirectories(jdkHome)
        val releaseFile = jdkHome.resolve("release")
        java.nio.file.Files.writeString(releaseFile, "JAVA_VERSION=\"17.0.2\"")

        // Setup mocks
        every { connectionFactory.getConnection(any(), any()) } returns connection

        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment

        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "7.3"
        // We expect check compatible to be called with 17
        every { compatibilityService.checkCompatibility("7.3", 17) } returns GradleRuntimeSupport.SUPPORTED

        every { connection.model(IdeaProject::class.java) } returns modelBuilder
        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJvmArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJavaHome(any()) } returns modelBuilder
        every { modelBuilder.get() } returns ideaProject

        val resolver = GradleDependencyResolver(
            connectionFactory = connectionFactory,
            compatibilityService = compatibilityService,
            failureAnalyzer = failureAnalyzer,
            javaHome = jdkHome,
            authority = ExecutionAuthoritySource.GRANTED,
        )

        // When
        resolver.resolveDependencies(Paths.get("/tmp/project"))

        // Then
        verify { compatibilityService.checkCompatibility("7.3", 17) }
    }

    @Test
    fun `should capture jdk 8 version from release file`(
        @org.junit.jupiter.api.io.TempDir tempDir: java.nio.file.Path,
    ) {
        // Given
        val jdkHome = tempDir.resolve("jdk-8")
        java.nio.file.Files.createDirectories(jdkHome)
        val releaseFile = jdkHome.resolve("release")
        // JDK 8 format: 1.8.0_xxx
        java.nio.file.Files.writeString(releaseFile, "JAVA_VERSION=\"1.8.0_312\"")

        // Setup mocks
        every { connectionFactory.getConnection(any(), any()) } returns connection
        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "6.8" // Compatible with 8
        every { compatibilityService.checkCompatibility("6.8", 8) } returns GradleRuntimeSupport.SUPPORTED

        val resolver = GradleDependencyResolver(
            connectionFactory = connectionFactory,
            compatibilityService = compatibilityService,
            failureAnalyzer = failureAnalyzer,
            javaHome = jdkHome,
            authority = ExecutionAuthoritySource.GRANTED,
        )

        // Force resolution to trigger check
        runCatching { resolver.resolveDependencies(Paths.get("/tmp/project")) }.let {}

        // Then
        verify { compatibilityService.checkCompatibility("6.8", 8) }
    }

    @Test
    fun `should fallback to runtime version when release file missing`(
        @org.junit.jupiter.api.io.TempDir tempDir: java.nio.file.Path,
    ) {
        // Given empty java home
        val jdkHome = tempDir.resolve("empty-jdk")
        java.nio.file.Files.createDirectories(jdkHome)

        // Setup mocks
        every { connectionFactory.getConnection(any(), any()) } returns connection
        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "8.0"

        val runtimeVersion = Runtime.version().feature()
        every { compatibilityService.checkCompatibility("8.0", runtimeVersion) } returns GradleRuntimeSupport.SUPPORTED

        val resolver = GradleDependencyResolver(
            connectionFactory = connectionFactory,
            compatibilityService = compatibilityService,
            failureAnalyzer = failureAnalyzer,
            javaHome = jdkHome,
            authority = ExecutionAuthoritySource.GRANTED,
        )

        // Force resolution
        runCatching { resolver.resolveDependencies(Paths.get("/tmp/project")) }.let {}

        // Then
        verify { compatibilityService.checkCompatibility("8.0", runtimeVersion) }
    }

    @Test
    fun `model operation gets the idle timeout and jvm arguments, pre-flight gets none`() {
        every { connectionFactory.getConnection(any(), any()) } returns connection
        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { connection.model(IdeaProject::class.java) } returns modelBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "8.5"
        every { compatibilityService.checkCompatibility(any(), any()) } returns GradleRuntimeSupport.SUPPORTED
        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJvmArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.get() } returns ideaProject

        GradleDependencyResolver(
            connectionFactory = connectionFactory,
            compatibilityService = compatibilityService,
            failureAnalyzer = failureAnalyzer,
            authority = ExecutionAuthoritySource.GRANTED,
        ).resolveDependencies(Paths.get("/tmp/project"))

        // The BuildEnvironment is produced in-process by the Tooling API and never starts a daemon.
        val expected = GradleOperationArguments.buildArguments(GradleDaemonSettings())
        verify(exactly = 1) { modelBuilder.withArguments(*expected) }
        verify(exactly = 1) { modelBuilder.setJvmArguments("-Xmx1g", "-XX:+UseG1GC") }
        verify(exactly = 0) { buildEnvBuilder.withArguments(*anyVararg()) }
        verify(exactly = 0) { buildEnvBuilder.setJvmArguments(*anyVararg()) }
    }

    @Test
    fun `unknown compatibility permits model resolution`() {
        every { connectionFactory.getConnection(any(), any()) } returns connection
        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { connection.model(IdeaProject::class.java) } returns modelBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "10.0"
        every { compatibilityService.checkCompatibility(any(), any()) } returns GradleRuntimeSupport.UNKNOWN
        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJvmArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.get() } returns ideaProject

        GradleDependencyResolver(
            connectionFactory = connectionFactory,
            compatibilityService = compatibilityService,
            failureAnalyzer = failureAnalyzer,
            authority = ExecutionAuthoritySource.GRANTED,
        ).resolveDependencies(Paths.get("/tmp/project"))

        verify(exactly = 1) { modelBuilder.get() }
        verify(exactly = 0) { compatibilityService.suggestFix(any(), any()) }
    }

    @Test
    fun `holds a lease on the connection for the whole resolution when the factory supports it`() {
        val leasing = mockk<LeasingConnectionFactory>()
        var released = false
        every { leasing.acquire(any(), any()) } returns ConnectionLease(connection) { released = true }
        every { connection.model(BuildEnvironment::class.java) } returns buildEnvBuilder
        every { connection.model(IdeaProject::class.java) } returns modelBuilder
        every { buildEnvBuilder.get() } returns buildEnvironment
        every { buildEnvironment.gradle.gradleVersion } returns "8.5"
        every { compatibilityService.checkCompatibility(any(), any()) } returns GradleRuntimeSupport.SUPPORTED
        every { modelBuilder.withArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.setJvmArguments(*anyVararg()) } returns modelBuilder
        every { modelBuilder.get() } returns ideaProject

        GradleDependencyResolver(
            connectionFactory = leasing,
            compatibilityService = compatibilityService,
            failureAnalyzer = failureAnalyzer,
            authority = ExecutionAuthoritySource.GRANTED,
        ).resolveDependencies(Paths.get("/tmp/project"))

        verify(exactly = 1) { leasing.acquire(any(), any()) }
        verify(exactly = 0) { leasing.getConnection(any(), any()) }
        assertTrue(released, "the lease must be released when the resolution ends")
    }
}
