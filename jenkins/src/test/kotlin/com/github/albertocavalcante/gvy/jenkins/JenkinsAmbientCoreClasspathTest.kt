// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.jenkins.metadata.BundledJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.JenkinsStepMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JenkinsAmbientCoreClasspathTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `incomplete ambient core is scanned for metadata but excluded from compilation`() {
        val repository = root.resolve("maven")
        val core =
            incompleteCore(repository.resolve("org/jenkins-ci/main/jenkins-core/2.580.3/jenkins-core-2.580.3.jar"))
        val projectJar = emptyJar(root.resolve("project.jar"))
        URLClassLoader(arrayOf(core.toUri().toURL()), null).use { loader ->
            assertFailsWith<NoClassDefFoundError> { Class.forName("hudson.model.Job", false, loader) }
        }
        val scans = mutableListOf<List<Path>>()
        val context = context(scans) { repository }

        val scoped = context.buildScopedClasspath(emptyList(), listOf(projectJar))

        assertTrue(projectJar in scoped.entries)
        assertFalse(core in scoped.entries)
        assertEquals(listOf(projectJar, core), scoped.scanKey)
        assertEquals(listOf(scoped.scanKey), scans)
        assertTrue("discoveredStep" in context.getAllMetadata(scoped.scanKey).steps)
        assertTrue(scoped.entries.any { Files.isRegularFile(it.resolve(CPS_SCRIPT_STUB)) })
    }

    @Test
    fun `explicit Jenkins core and dependency are retained without ambient lookup`() {
        val explicitCore = incompleteCore(root.resolve("jenkins-core-2.479.3.jar"))
        val dependency = staplerJar(root.resolve("stapler.jar"))
        val scans = mutableListOf<List<Path>>()
        val context = context(scans) { error("Explicit core must prevent ambient lookup") }

        val scoped = context.buildScopedClasspath(emptyList(), listOf(explicitCore, dependency))

        assertEquals(listOf(explicitCore, dependency), scoped.scanKey)
        assertEquals(listOf(scoped.scanKey), scans)
        assertTrue(scoped.entries.containsAll(scoped.scanKey))
        URLClassLoader(scoped.scanKey.map { it.toUri().toURL() }.toTypedArray(), null).use { loader ->
            assertEquals("hudson.model.Job", Class.forName("hudson.model.Job", false, loader).name)
        }
    }

    @Test
    fun `absent ambient core keeps explicit sources and bundled stubs`() {
        val projectJar = emptyJar(root.resolve("project.jar"))
        val scans = mutableListOf<List<Path>>()
        val context = context(scans) { null }

        val scoped = context.buildScopedClasspath(emptyList(), listOf(projectJar))

        assertEquals(listOf(projectJar), scoped.scanKey)
        assertEquals(listOf(scoped.scanKey), scans)
        assertTrue(projectJar in scoped.entries)
        assertTrue(scoped.entries.any { Files.isRegularFile(it.resolve(CPS_SCRIPT_STUB)) })
    }

    private fun context(scans: MutableList<List<Path>>, lookup: () -> Path?): JenkinsContext = JenkinsContext(
        configuration = JenkinsConfiguration(),
        workspaceRoot = root,
        pluginManager = JenkinsPluginManager(),
        metadataSources = MetadataSources(
            bundledMetadataLoader = {
                MergedJenkinsMetadata(
                    jenkinsVersion = "test",
                    steps = emptyMap(),
                    globalVariables = emptyMap(),
                    sections = emptyMap(),
                    directives = emptyMap(),
                )
            },
            classpathScanner = { paths ->
                scans.add(paths)
                BundledJenkinsMetadata(
                    steps = mapOf(
                        "discoveredStep" to JenkinsStepMetadata(
                            name = "discoveredStep",
                            plugin = "test",
                            parameters = emptyMap(),
                        ),
                    ),
                    globalVariables = emptyMap(),
                )
            },
            mavenRepositoryLookupOverride = lookup,
        ),
        stubHooks = StubHooks(cacheRoot = root.resolve("stubs")),
    )

    /** A core class whose transitive interface is deliberately absent, as in the reproduced Stapler failure. */
    private fun incompleteCore(path: Path): Path {
        Files.createDirectories(path.parent)
        val writer = ClassWriter(0)
        writer.visit(
            Opcodes.V11,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT,
            "hudson/model/Job",
            null,
            "java/lang/Object",
            arrayOf("org/kohsuke/stapler/StaplerProxy"),
        )
        writer.visitEnd()
        return classJar(path, "hudson/model/Job", writer.toByteArray())
    }

    private fun staplerJar(path: Path): Path {
        val writer = ClassWriter(0)
        writer.visit(
            Opcodes.V11,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
            "org/kohsuke/stapler/StaplerProxy",
            null,
            "java/lang/Object",
            null,
        )
        writer.visitEnd()
        return classJar(path, "org/kohsuke/stapler/StaplerProxy", writer.toByteArray())
    }

    private fun classJar(path: Path, internalName: String, bytecode: ByteArray): Path {
        JarOutputStream(Files.newOutputStream(path)).use { jar ->
            jar.putNextEntry(JarEntry("$internalName.class"))
            jar.write(bytecode)
            jar.closeEntry()
        }
        return path
    }

    private fun emptyJar(path: Path): Path {
        JarOutputStream(Files.newOutputStream(path)).use { }
        return path
    }

    private companion object {
        const val CPS_SCRIPT_STUB = "org/jenkinsci/plugins/workflow/cps/CpsScript.groovy"
    }
}
