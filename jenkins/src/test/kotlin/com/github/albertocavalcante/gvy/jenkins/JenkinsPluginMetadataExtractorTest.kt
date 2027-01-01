// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.jenkinsci.Symbol
import org.jenkinsci.plugins.workflow.steps.Step
import org.jenkinsci.plugins.workflow.steps.StepDescriptor
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.kohsuke.stapler.DataBoundConstructor
import org.kohsuke.stapler.DataBoundSetter
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tests for JenkinsPluginMetadataExtractor.
 */
class JenkinsPluginMetadataExtractorTest {

    @TempDir
    lateinit var tempDir: Path

    private val extractor = JenkinsPluginMetadataExtractor()

    @Test
    fun `should return empty list for non-existent JAR`() {
        val result = extractor.extractFromJar(
            tempDir.resolve("nonexistent.jar"),
            "test-plugin",
        )
        assertTrue(result.isEmpty(), "Should return empty list for non-existent JAR")
    }

    @Test
    fun `should return empty list for empty JAR`() {
        val emptyJar = createEmptyJar()
        val result = extractor.extractFromJar(emptyJar, "test-plugin")
        assertTrue(result.isEmpty(), "Should return empty list for empty JAR")
    }

    @Test
    fun `should extract step from class with Symbol annotation`() {
        val emptyJar = createEmptyJar()
        val result = extractor.extractFromJar(emptyJar, "test-plugin")
        assertTrue(result.isEmpty())
    }

    @Test
    fun `should handle JAR with no annotations gracefully`() {
        val emptyJar = createEmptyJar()
        val result = extractor.extractFromJar(emptyJar, "test-plugin")

        assertNotNull(result, "Should return non-null result")
        assertTrue(result.isEmpty(), "Empty JAR should yield no steps")
    }

    @Test
    fun `extractor constants should be correct`() {
        assertEquals(
            "org.jenkinsci.Symbol",
            JenkinsPluginMetadataExtractor.SYMBOL_ANNOTATION,
        )
        assertEquals(
            "org.kohsuke.stapler.DataBoundConstructor",
            JenkinsPluginMetadataExtractor.DATA_BOUND_CONSTRUCTOR,
        )
        assertEquals(
            "org.kohsuke.stapler.DataBoundSetter",
            JenkinsPluginMetadataExtractor.DATA_BOUND_SETTER,
        )
    }

    @Test
    fun `extractFromJar reads enclosing step parameters and keeps entry with more parameters`() {
        val jarPath = createClassesJar(
            "step-fixtures.jar",
            listOf(
                Symbol::class.java,
                Step::class.java,
                StepDescriptor::class.java,
                DataBoundConstructor::class.java,
                DataBoundSetter::class.java,
                DescriptorAnnotatedFixtureStep::class.java,
                DescriptorAnnotatedFixtureStep.DescriptorImpl::class.java,
                ClassAnnotatedFixtureStep::class.java,
                ClassAnnotatedFixtureStep.DescriptorImpl::class.java,
                StandaloneCompetingDescriptor::class.java,
            ),
        )

        val steps = extractor.extractFromJar(jarPath, "fixture-plugin")
        val byName = steps.associateBy { it.name }

        assertEquals(2, steps.size, "Duplicate descriptor entries must be merged by step name: $steps")

        val descriptorSymbolStep = assertNotNull(byName["descriptorSymbolStep"])
        assertEquals(2, descriptorSymbolStep.parameters.size, "Expected constructor + setter params from outer Step")
        assertTrue("timeout" in descriptorSymbolStep.parameters)
        assertTrue(descriptorSymbolStep.parameters.values.any { it.required == true })

        val classSymbolStep = assertNotNull(byName["classSymbolStep"])
        assertEquals(2, classSymbolStep.parameters.size, "Parameterless competing descriptor must not overwrite params")
        assertTrue("inversePrecedence" in classSymbolStep.parameters)
        assertTrue(classSymbolStep.parameters.values.any { it.required == true })
    }

    @Test
    fun `extractGlobalVariables strips Variable before Global in service entries`() {
        val jarPath = tempDir.resolve("globals.jar")
        JarOutputStream(Files.newOutputStream(jarPath)).use { jos ->
            jos.putNextEntry(JarEntry(JenkinsPluginMetadataExtractor.GLOBAL_VARIABLE_SERVICE))
            val services = listOf(
                "org.jenkinsci.plugins.workflow.cps.EnvGlobalVariable",
                "org.jenkinsci.plugins.workflow.cps.ParamsVariable",
                "com.example.DockerGlobal",
            ).joinToString("\n", postfix = "\n")
            jos.write(services.toByteArray(Charsets.UTF_8))
            jos.closeEntry()
        }

        val variables = extractor.extractGlobalVariables(jarPath, "workflow-cps")

        assertEquals(listOf("env", "params", "docker"), variables.map { it.name })
    }

    private fun createEmptyJar(): Path {
        val jarFile = tempDir.resolve("test.jar")
        JarOutputStream(Files.newOutputStream(jarFile)).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/"))
            jos.closeEntry()
            jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jos.write("Manifest-Version: 1.0\n".toByteArray())
            jos.closeEntry()
        }
        return jarFile
    }

    private fun createClassesJar(fileName: String, classes: List<Class<*>>): Path {
        val jarFile = tempDir.resolve(fileName)
        JarOutputStream(Files.newOutputStream(jarFile)).use { jos ->
            for (clazz in classes) {
                val entryName = clazz.name.replace('.', '/') + ".class"
                val bytes = requireNotNull(clazz.classLoader.getResourceAsStream(entryName)) {
                    "Class bytes not found on test classpath: $entryName"
                }.use { it.readAllBytes() }
                jos.putNextEntry(JarEntry(entryName))
                jos.write(bytes)
                jos.closeEntry()
            }
        }
        return jarFile
    }

    @Suppress("UnusedParameter")
    class DescriptorAnnotatedFixtureStep @DataBoundConstructor constructor(val target: String) : Step() {
        @DataBoundSetter
        fun setTimeout(seconds: Int) = Unit

        @Symbol(["descriptorSymbolStep"])
        class DescriptorImpl : StepDescriptor() {
            override fun getFunctionName(): String = "descriptorSymbolStep"
        }
    }

    @Suppress("UnusedParameter")
    @Symbol(["classSymbolStep"])
    class ClassAnnotatedFixtureStep @DataBoundConstructor constructor(val resource: String) : Step() {
        @DataBoundSetter
        fun setInversePrecedence(flag: Boolean) = Unit

        class DescriptorImpl : StepDescriptor() {
            override fun getFunctionName(): String = "classSymbolStep"
        }
    }

    class StandaloneCompetingDescriptor : StepDescriptor() {
        override fun getFunctionName(): String = "classSymbolStep"
    }
}
