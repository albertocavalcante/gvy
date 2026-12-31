// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.TestEnvironment
import kotlinx.coroutines.runBlocking
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class GradleCompilerTaskIntegrationTest {
    @TempDir
    lateinit var temporaryDirectory: Path
    private val connections = CopyOnWriteArrayList<ProjectConnection>()

    @AfterEach
    fun closeConnections() {
        connections.forEach(ProjectConnection::close)
    }

    private fun producer(): GradleScopedDependencyProducer {
        val property = System.getProperty("gvy.gradle.scoped.test.installation")
        assumeTrue(property != null || !TestEnvironment.isRunningInBazel, "Skipped in Bazel: no Gradle installation")
        val installation = Path.of(requireNotNull(property))
        val userHome = Path.of(requireNotNull(System.getProperty("gvy.gradle.scoped.test.home")))
        val factory = GradleConnectionFactory { directory, _ ->
            GradleConnector.newConnector()
                .useInstallation(installation.toFile())
                .useGradleUserHomeDir(userHome.toFile())
                .forProjectDirectory(directory.toFile())
                .connect()
                .also(connections::add)
        }
        return GradleScopedDependencyProducer(
            factory,
            Path.of(System.getProperty("java.home")),
            initScriptDirectory = temporaryDirectory.resolve("producer/init-scripts"),
            authority = ExecutionAuthoritySource.GRANTED,
        )
    }

    @Test
    fun `compiler task evidence preserves distinct ordered inputs without selecting a launcher`() {
        val root = Files.createDirectories(temporaryDirectory.resolve("compiler-evidence")).toRealPath()
        Files.writeString(root.resolve("settings.gradle"), "gradle.startParameter.offline = true\n")
        Files.writeString(root.resolve("gradle.properties"), GRADLE_PROPERTIES)
        Files.writeString(
            root.resolve("build.gradle"),
            """
            plugins { id 'groovy' }
            sourceSets { custom }
            sourceSets.main.runtimeClasspath = files('runtime-conflict.jar')
            tasks.named('compileGroovy') { groovyClasspath = files('compiler-b.jar', 'compiler-a.jar') }
            tasks.named('compileCustomGroovy') {
                groovyClasspath = files('compiler-c.jar')
                javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(99) }
            }
            """.trimIndent(),
        )
        val compilerArtifact = Files.writeString(root.resolve("compiler-a.jar"), "compiler")
        Files.writeString(root.resolve("compiler-b.jar"), "second compiler")
        Files.writeString(root.resolve("compiler-c.jar"), "custom compiler")
        val mainDir = Files.createDirectories(root.resolve("src/main/groovy"))
        val customDir = Files.createDirectories(root.resolve("src/custom/groovy"))
        val mainSource = Files.writeString(mainDir.resolve("Main.groovy"), "class Main {}")
        val customSource = Files.writeString(customDir.resolve("Custom.groovy"), "class Custom {}")

        val contexts = requireNotNull(runBlocking { producer().resolveExecutionContexts(root) })
        val main = contexts.single { it.sourceSet == "main" }
        val custom = contexts.single { it.sourceSet == "custom" }
        val mainCompiler = assertIs<GradleCompilerTaskEvidence.Observed>(main.compilerTask)
        val customCompiler = assertIs<GradleCompilerTaskEvidence.Observed>(custom.compilerTask)
        assertEquals(GradleCompilerFreshness.METADATA_ONLY, mainCompiler.freshness)
        assertEquals(":compileGroovy", mainCompiler.taskPath)
        assertEquals(setOf(mainSource), mainCompiler.sourceFiles)
        assertEquals(listOf(root.resolve("compiler-b.jar"), root.resolve("compiler-a.jar")), mainCompiler.classpath)
        assertEquals(":compileCustomGroovy", customCompiler.taskPath)
        assertEquals(setOf(customSource), customCompiler.sourceFiles)
        assertEquals(listOf(root.resolve("compiler-c.jar")), customCompiler.classpath)
        assertEquals(GradleCompilerLauncher.Unknown, mainCompiler.launcher)
        assertEquals(GradleCompilerLauncher.Unknown, customCompiler.launcher)
        assertEquals(listOf(root.resolve("runtime-conflict.jar")), main.runtimeClasspath)
        assertFalse(Files.exists(root.resolve("build/classes")))

        assertRefreshTracksCompilerChanges(root, main, compilerArtifact)
    }

    private fun assertRefreshTracksCompilerChanges(root: Path, main: GradleExecutionContext, compilerArtifact: Path) {
        val buildFile = root.resolve("build.gradle")
        Files.writeString(
            buildFile,
            Files.readString(buildFile).replace(
                "'compiler-b.jar', 'compiler-a.jar'",
                "'compiler-a.jar', 'compiler-b.jar'",
            ),
        )
        val refreshed = requireNotNull(runBlocking { producer().resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        assertNotEquals(main.generation, refreshed.generation)
        assertEquals(
            listOf(root.resolve("compiler-a.jar"), root.resolve("compiler-b.jar")),
            assertIs<GradleCompilerTaskEvidence.Observed>(refreshed.compilerTask).classpath,
        )
        Files.writeString(compilerArtifact, "changed compiler artifact")
        val changed = requireNotNull(runBlocking { producer().resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        assertNotEquals(refreshed.generation, changed.generation)
    }

    @Test
    fun `compiler generation changes when artifact is replaced with same size and modification time`() {
        val root = Files.createDirectories(temporaryDirectory.resolve("replacement")).toRealPath()
        Files.writeString(root.resolve("settings.gradle"), "gradle.startParameter.offline = true\n")
        Files.writeString(root.resolve("gradle.properties"), GRADLE_PROPERTIES)
        Files.writeString(
            root.resolve("build.gradle"),
            """
            plugins { id 'groovy' }
            tasks.named('compileGroovy') { groovyClasspath = files('compiler.jar') }
            """.trimIndent(),
        )
        val artifact = Files.writeString(root.resolve("compiler.jar"), "original")
        val before = Files.readAttributes(artifact, BasicFileAttributes::class.java)
        val producer = producer()
        val original = requireNotNull(runBlocking { producer.resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        val unchanged = requireNotNull(runBlocking { producer.resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        assertEquals(original.generation, unchanged.generation)
        val replacement = Files.writeString(root.resolve("replacement.jar"), "replaced")
        Files.setLastModifiedTime(replacement, before.lastModifiedTime())
        Files.move(replacement, artifact, StandardCopyOption.REPLACE_EXISTING)
        val after = Files.readAttributes(artifact, BasicFileAttributes::class.java)
        assertEquals(before.size(), after.size())
        assertEquals(before.lastModifiedTime().toMillis(), after.lastModifiedTime().toMillis())
        assumeTrue(before.fileKey() != after.fileKey() || before.creationTime() != after.creationTime())
        val changed = requireNotNull(runBlocking { producer.resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        assertNotEquals(original.generation, changed.generation)
    }

    @Test
    fun `online observation does not evaluate compiler classpath providers`() {
        val root = Files.createDirectories(temporaryDirectory.resolve("online-compiler")).toRealPath()
        Files.writeString(root.resolve("settings.gradle"), "gradle.startParameter.offline = false\n")
        Files.writeString(root.resolve("gradle.properties"), GRADLE_PROPERTIES)
        Files.writeString(
            root.resolve("build.gradle"),
            """
            plugins { id 'groovy' }
            tasks.named('compileGroovy') {
                groovyClasspath = files(providers.provider {
                    file('classpath-read').text = 'read'
                    file('compiler.jar')
                })
            }
            """.trimIndent(),
        )
        val producer = producer()
        val first = requireNotNull(runBlocking { producer.resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        assertFalse(Files.exists(root.resolve("classpath-read")))
        assertEquals(GradleCompilerTaskEvidence.Unknown, first.compilerTask)
        val second = requireNotNull(runBlocking { producer.resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        assertEquals(first.generation, second.generation)
        assertFalse(Files.exists(root.resolve("classpath-read")))
    }

    @Test
    fun `directory and unavailable compiler entries cannot establish reusable freshness`() {
        val root = Files.createDirectories(temporaryDirectory.resolve("uncertain-compiler")).toRealPath()
        Files.writeString(root.resolve("settings.gradle"), "gradle.startParameter.offline = true\n")
        Files.writeString(root.resolve("gradle.properties"), GRADLE_PROPERTIES)
        Files.writeString(
            root.resolve("build.gradle"),
            """
            plugins { id 'groovy' }
            tasks.named('compileGroovy') { groovyClasspath = files('classes', 'missing.jar') }
            """.trimIndent(),
        )
        Files.createDirectories(root.resolve("classes/empty/nested"))

        val producer = producer()
        val first = requireNotNull(runBlocking { producer.resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        val compiler = assertIs<GradleCompilerTaskEvidence.Observed>(first.compilerTask)
        assertEquals(GradleCompilerFreshness.UNVERIFIABLE, compiler.freshness)
        assertEquals(
            listOf(
                GradleCompilerArtifactState.NonRegular,
                GradleCompilerArtifactState.Unavailable,
            ),
            compiler.artifactStates,
        )
        val second = requireNotNull(runBlocking { producer.resolveExecutionContexts(root) })
            .single { it.sourceSet == "main" }
        assertNotEquals(first.generation, second.generation)
    }

    @Test
    fun `compiler evidence copies and protects its input collections`() {
        val path = temporaryDirectory.resolve("compiler.jar")
        val sources = mutableSetOf(path)
        val classpath = mutableListOf(path)
        val states = mutableListOf<GradleCompilerArtifactState>(GradleCompilerArtifactState.Unavailable)
        val observed = GradleCompilerTaskEvidence.Observed(
            ":compileGroovy",
            sources,
            classpath,
            states,
            GradleCompilerFreshness.UNVERIFIABLE,
        )
        sources.clear()
        classpath.clear()
        states.clear()
        assertEquals(setOf(path), observed.sourceFiles)
        assertEquals(listOf(path), observed.classpath)
        assertEquals(listOf(GradleCompilerArtifactState.Unavailable), observed.artifactStates)
        assertFailsWith<UnsupportedOperationException> { (observed.sourceFiles as MutableSet).clear() }
        assertFailsWith<UnsupportedOperationException> { (observed.classpath as MutableList).clear() }
        assertFailsWith<UnsupportedOperationException> { (observed.artifactStates as MutableList).clear() }
    }

    companion object {
        private val GRADLE_PROPERTIES = """
            org.gradle.jvmargs=-Xmx256m -XX:MaxMetaspaceSize=256m
            org.gradle.daemon.idletimeout=1000
        """.trimIndent()
    }
}
