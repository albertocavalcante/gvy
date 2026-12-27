// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.build.ArtifactStamp
import com.github.albertocavalcante.gvy.build.DependencyProvenance
import com.github.albertocavalcante.gvy.build.DependencyRole
import com.github.albertocavalcante.gvy.build.DependencyTarget
import com.github.albertocavalcante.gvy.build.ResolvedDependencyArtifact
import com.github.albertocavalcante.gvy.build.TargetDependencyEvidence
import com.github.albertocavalcante.gvy.build.TargetDependencySnapshot
import com.github.albertocavalcante.gvy.build.TargetDependencyState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.hours

/**
 * A classpath entry of an observed target that changes on disk without a build-file change refreshes that target's
 * compile key: a jar on the next tick, a class directory after a watcher event under it (#1364).
 */
class ClasspathRestamperTest {
    @TempDir
    lateinit var root: Path

    private val compilation = GroovyCompilationService()

    /** Never runs its own launches during a test: ticks and drains are driven directly. */
    private val idle = CoroutineScope(Job())
    private val main by lazy { Files.createDirectories(root.resolve("src/main/groovy")) }
    private val document by lazy { main.resolve("A.groovy").toUri() }

    @AfterEach
    fun tearDown() {
        idle.cancel()
        compilation.shutdown()
    }

    private fun restamper(stat: (Path) -> EntryStat = ClasspathRestamp::statEntry) =
        ClasspathRestamper(compilation, idle, interval = 1.hours, debounce = 1.hours, stat = stat)

    private fun evidence(vararg entries: Path) = TargetDependencyEvidence.Scoped(
        listOf(
            TargetDependencySnapshot(
                target = DependencyTarget(URI.create("test:main"), root, "main"),
                role = DependencyRole.COMPILE,
                provenance = DependencyProvenance("test", 1),
                state = TargetDependencyState.COMPLETE,
                artifacts = entries.map { ResolvedDependencyArtifact(it, stamp = ArtifactStamp.of(it)) },
                sourceRoots = listOf(main),
            ),
        ),
    )

    private fun observe(evidence: TargetDependencyEvidence) =
        compilation.updateWorkspaceModel(root, evidence.entries(), listOf(main), evidence)

    private fun TargetDependencyEvidence.entries() =
        (this as? TargetDependencyEvidence.Scoped)?.snapshots?.flatMap { it.artifacts }?.map { it.path }.orEmpty()

    private fun key() = compilation.workspaceManager.fingerprintFor(document)

    private fun write(path: Path, size: Int, modified: Long): Path {
        Files.createDirectories(path.parent)
        Files.write(path, ByteArray(size))
        return Files.setLastModifiedTime(path, FileTime.fromMillis(modified))
    }

    @Test
    fun `a jar replaced on disk changes the target key on the next tick`(): Unit = runBlocking {
        val jar = write(root.resolve("lib/dep.jar"), 3, 1_000_000)
        observe(evidence(jar))
        val before = key()

        write(jar, 5, 2_000_000)

        assertTrue(restamper().tick(), "the replaced jar was not noticed")
        assertNotEquals(before, key())
    }

    @Test
    fun `a same-size jar replacement with preserved mtime refreshes the target and reflection once`(): Unit =
        runBlocking {
            val jar = jarWithResource("dep.jar", "old-marker.txt")
            val replacement = jarWithResource("replacement.jar", "new-marker.txt")
            Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(jar))
            assertEquals(Files.size(jar), Files.size(replacement))
            observe(evidence(jar))
            val before = key()
            val restamper = restamper()
            val reflection = compilation.classpathService

            reflection.acquireClasspath().use { previous ->
                Files.move(replacement, jar, StandardCopyOption.REPLACE_EXISTING)

                assertTrue(restamper.tick(), "the replacement must invalidate the workspace")
                assertNotEquals(before, key())
                assertFalse(previous.isCurrent())
            }
            reflection.acquireClasspath().use { current ->
                assertNotNull(current.classLoader.getResource("new-marker.txt"))
                assertNull(current.classLoader.getResource("old-marker.txt"))
                assertFalse(restamper.tick(), "the unchanged replacement should keep its generation")
                assertTrue(current.isCurrent())
            }
        }

    @Test
    fun `a class rewritten in a class directory changes the target key after an event under it`(): Unit = runBlocking {
        val classes = Files.createDirectories(root.resolve("build/classes"))
        val type = write(classes.resolve("p/B.class"), 3, 1_000_000)
        observe(evidence(classes))
        val before = key()
        val restamper = restamper()

        write(type, 5, 2_000_000)
        restamper.onWatchedPaths(listOf(type))

        assertTrue(restamper.drain(), "the rewritten class was not noticed")
        assertNotEquals(before, key())
    }

    @Test
    fun `a class directory restamp refreshes reflection while an acquired lease keeps its generation`(): Unit =
        runBlocking {
            val classes = Files.createDirectories(root.resolve("build/classes"))
            val type = writeVersionedClass(classes, "before")
            observe(evidence(classes))
            val restamper = restamper()
            val className = "example.Versioned"
            val reflection = compilation.classpathService

            reflection.acquireClasspath().use { previous ->
                assertTrue(reflection.getMethods(className).any { it.name == "before" })
                val before = ArtifactStamp.of(classes)
                writeVersionedClass(classes, "afterRestamp")
                assertNotEquals(before, ArtifactStamp.of(classes), "the rewritten class must change its stamp")
                restamper.onWatchedPaths(listOf(type))

                assertTrue(restamper.drain())
                assertFalse(previous.isCurrent(), "reflection must retire the stale generation")
                assertTrue(reflection.getMethods(className).any { it.name == "afterRestamp" })
                assertFalse(reflection.getMethods(className).any { it.name == "before" })
                assertTrue(previous.reflection.getMethods(className).any { it.name == "before" })
            }
        }

    @Test
    fun `shutdown retires reflection and late workspace updates cannot reopen it`() {
        val first = jarWithResource("first.jar", "old-marker.txt")
        val original = evidence(first)
        observe(original)
        val reflection = compilation.classpathService
        val firstStamp = assertNotNull(ArtifactStamp.of(first))
        val restamped = assertNotNull(
            ClasspathRestamp.restampFiles(original) {
                EntryStat.File(firstStamp.copy(lastModifiedMillis = firstStamp.lastModifiedMillis + 1))
            },
        )
        val second = jarWithResource("second.jar", "new-marker.txt")
        val refreshed = evidence(second)

        val retiredLoader = reflection.acquireClasspath().use { previous ->
            val loader = previous.classLoader
            assertNotNull(loader.getResource("old-marker.txt"))

            compilation.shutdown()

            assertFalse(previous.isCurrent(), "shutdown must retire the project's reflection generation")
            assertNotNull(loader.getResource("old-marker.txt"), "a held request lease keeps its loader alive")
            assertFalse(compilation.restampTargets(original, restamped), "a late re-stamp must be rejected")
            observe(refreshed)
            reflection.acquireClasspath().use { current ->
                assertNull(current.classLoader.getResource("old-marker.txt"))
                assertNull(
                    current.classLoader.getResource("new-marker.txt"),
                    "a late import must not reopen reflection",
                )
            }
            loader
        }
        assertNull(retiredLoader.getResource("old-marker.txt"), "the last lease must release the retired loader")
    }

    private fun writeVersionedClass(classes: Path, method: String): Path {
        val sources = Files.createDirectories(root.resolve("java-source"))
        val source = Files.writeString(
            sources.resolve("Versioned.java"),
            "package example; public class Versioned { public void $method() {} }",
        )
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
        assertEquals(0, compiler.run(null, null, null, "-d", classes.toString(), source.toString()))
        return classes.resolve("example/Versioned.class")
    }

    private fun jarWithResource(name: String, resource: String): Path {
        val path = root.resolve(name)
        JarOutputStream(Files.newOutputStream(path)).use { jar ->
            jar.putNextEntry(JarEntry(resource))
            jar.write("present".toByteArray())
            jar.closeEntry()
        }
        return path
    }

    @Test
    fun `an event during a directory walk is walked again once that walk ends`(): Unit = runBlocking {
        val classes = Files.createDirectories(root.resolve("build/classes"))
        val type = write(classes.resolve("p/B.class"), 3, 1_000_000)
        observe(evidence(classes))
        val walks = AtomicInteger()
        val walking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val live = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // The first walk reads the tree, then stalls: an event arriving meanwhile describes a later state
        val restamper = ClasspathRestamper(compilation, live, interval = 1.hours, debounce = ZERO, walk = { path ->
            val stamp = ArtifactStamp.of(path)
            if (walks.incrementAndGet() == 1) {
                walking.countDown()
                release.await(WAIT_SECONDS, TimeUnit.SECONDS)
            }
            stamp
        })
        try {
            write(type, 5, 2_000_000)
            restamper.onWatchedPaths(listOf(type))
            assertTrue(walking.await(WAIT_SECONDS, TimeUnit.SECONDS), "the first walk never started")

            write(type, 7, 3_000_000) // the build's last write lands while the first walk is still running
            restamper.onWatchedPaths(listOf(type))
            release.countDown()

            withTimeout(WAIT_SECONDS * 1_000) {
                while (observedStamp() != ArtifactStamp.of(classes)) delay(POLL_MILLIS)
            }
            assertEquals(2, walks.get(), "the event during the walk must cause exactly one more walk")
        } finally {
            release.countDown()
            live.cancel()
        }
    }

    private fun observedStamp(): ArtifactStamp? =
        (compilation.workspaceManager.current().targets as TargetDependencyEvidence.Scoped)
            .snapshots.single().artifacts.single().stamp

    @Test
    fun `a re-stamp keeps every closed file already indexed`(): Unit = runBlocking {
        val classes = Files.createDirectories(root.resolve("build/classes"))
        val type = write(classes.resolve("p/B.class"), 3, 1_000_000)
        val alpha = main.resolve("Alpha.groovy").also { Files.writeString(it, "class Alpha {}\n") }
        val beta = main.resolve("Beta.groovy").also { Files.writeString(it, "class Beta {}\n") }
        observe(evidence(classes))
        compilation.indexAllWorkspaceSources(listOf(alpha.toUri(), beta.toUri()))
        compilation.getWorkspaceCompiler().compileWorkspace()
        val semantic = checkNotNull(compilation.getWorkspaceSymbolIndex())
        val named = { name: String ->
            compilation.symbolIndexingService.findClasses(ClassNameQuery.Exact(name)).map { it.name }
        }
        assertEquals(listOf("Alpha"), named("Alpha"), "precondition")
        assertTrue(semantic.getDocument(beta.toUri()) != null, "precondition")
        val restamper = restamper()

        write(type, 5, 2_000_000)
        restamper.onWatchedPaths(listOf(type))

        assertTrue(restamper.drain(), "precondition: the rewritten class was noticed")
        assertEquals(listOf("Alpha"), named("Alpha"), "a closed file left the class lookup")
        assertEquals(listOf("Beta"), named("Beta"), "a closed file left the class lookup")
        assertTrue(semantic.getDocument(alpha.toUri()) != null, "a closed file left the semantic index")
        assertTrue(semantic.getDocument(beta.toUri()) != null, "a closed file left the semantic index")
    }

    @Test
    fun `a tick that finds nothing changed keeps the model`(): Unit = runBlocking {
        observe(evidence(write(root.resolve("lib/dep.jar"), 3, 1_000_000)))
        val model = compilation.workspaceManager.current()

        assertFalse(restamper().tick())
        assertSame(model, compilation.workspaceManager.current())
    }

    @Test
    fun `a re-stamp of evidence a newer observation replaced is not published`() {
        val jar = write(root.resolve("lib/dep.jar"), 3, 1_000_000)
        val stale = evidence(jar)
        observe(stale)
        write(jar, 5, 2_000_000)
        val refreshed = checkNotNull(ClasspathRestamp.restampFiles(stale, ClasspathRestamp::statEntry))
        val newer = evidence(jar, write(root.resolve("lib/other.jar"), 1, 1_000_000))
        observe(newer)

        compilation.classpathService.acquireClasspath().use { current ->
            assertFalse(compilation.restampTargets(stale, refreshed))
            assertSame(newer, compilation.workspaceManager.current().targets)
            assertTrue(current.isCurrent(), "rejected re-stamp must not retire reflection")
        }
    }

    @Test
    fun `without target evidence a tick reads nothing`(): Unit = runBlocking {
        compilation.updateWorkspaceModel(root, listOf(write(root.resolve("lib/dep.jar"), 3, 1)), listOf(main))
        var stats = 0

        val counting = restamper {
            stats++
            EntryStat.Missing
        }

        assertFalse(counting.tick())
        assertEquals(0, stats)
    }

    @Test
    fun `only in-workspace class directories are watched`() {
        val inside = Files.createDirectories(root.resolve("build/classes"))
        write(inside.resolve("A.class"), 1, 1)
        val jar = write(root.resolve("lib/dep.jar"), 1, 1)
        observe(evidence(inside, jar))

        assertEquals(listOf(inside.toAbsolutePath().normalize()), restamper().watchedDirectories(root))
        assertEquals(emptyList(), restamper().watchedDirectories(null))
    }

    private companion object {
        const val WAIT_SECONDS = 10L
        const val POLL_MILLIS = 10L
    }
}
