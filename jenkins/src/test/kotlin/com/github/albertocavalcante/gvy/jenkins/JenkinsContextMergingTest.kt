// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.jenkins.metadata.BundledJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.JenkinsStepMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MetadataProvenance
import com.github.albertocavalcante.gvy.jenkins.metadata.OwnerEvidence
import com.github.albertocavalcante.gvy.jenkins.metadata.SourceKind
import com.github.albertocavalcante.gvy.jenkins.metadata.StepParameter
import com.github.albertocavalcante.gvy.jenkins.metadata.SymbolKind
import com.github.albertocavalcante.gvy.jenkins.metadata.VersionedMetadataLoader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JenkinsContextMergingTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `getAllMetadata should merge stable parameters when overlaying dynamic metadata`() {
        // 2. Define a dynamic step for "sh" (which exists in StableStepDefinitions)
        // Stable "sh" has parameters like "script", "returnStdout", etc.
        // Our dynamic version only defines "script" and a NEW "customDynamicParam".
        // It notably MISSES "returnStdout".
        val dynamicSh = JenkinsStepMetadata(
            name = "sh",
            plugin = "workflow-durable-task",
            parameters = mapOf(
                "script" to StepParameter("script", "String", required = true), // Overrides stable
                "customDynamicParam" to StepParameter("customDynamicParam", "String", documentation = "Dynamic param"),
            ),
            documentation = "Dynamic docs",
        )

        val dynamicMetadata = BundledJenkinsMetadata(
            steps = mapOf("sh" to dynamicSh),
            globalVariables = emptyMap(),
            postConditions = emptyMap(),
            declarativeOptions = emptyMap(),
            agentTypes = emptyMap(),
        )

        // 3. Publish the dynamic metadata through a classpath scan
        val context = JenkinsContext(
            configuration = JenkinsConfiguration(),
            workspaceRoot = tempDir,
            pluginManager = JenkinsPluginManager(),
            bundledMetadataLoader = { VersionedMetadataLoader().loadMerged() },
            classpathScanner = { dynamicMetadata },
        )
        val classpath = listOf(tempDir.resolve("workflow-durable-task-step.jar"))
        context.scanClasspath(classpath)

        // 4. Act
        val result = context.getAllMetadata(classpath)
        val mergedSh = result.steps["sh"]

        // 5. Assert
        assertNotNull(mergedSh, "Should resolve 'sh' step")

        // Dynamic overrides
        assertEquals("Dynamic docs", mergedSh.extractedDocumentation, "Should use dynamic documentation")

        // Check Parameters
        val params = mergedSh.namedParams
        assertTrue(params.containsKey("script"), "Should contain 'script'")
        assertTrue(params.containsKey("customDynamicParam"), "Should contain 'customDynamicParam'")

        // CRITICAL CHECK: Does it assume "returnStatus" or "returnStdout" from stable/bundled definitions?
        // Note: StableStepDefinitions for "sh" usually includes "returnStdout".
        // We verify that this parameter is PRESERVED even though dynamicSh didn't have it.
        assertTrue(params.containsKey("returnStdout"), "Should preserve 'returnStdout' from stable definitions")
        assertTrue(params.containsKey("returnStatus"), "Should preserve 'returnStatus' from stable definitions")

        // The scanner label carries no owner evidence, so the curated owner and a single candidate remain.
        assertEquals("workflow-durable-task-step", mergedSh.plugin)
        val candidate = result.catalogue.candidates(SymbolKind.EXECUTABLE_STEP, "sh").single()
        assertEquals(OwnerEvidence.CURATED, candidate.ownerEvidence)
        assertTrue(candidate.contributors.any { it.legacyPlugin == "workflow-durable-task" })
    }

    @Test
    fun `scanner-shaped sh keeps hover and completion metadata from bundled and stable data`() {
        // JenkinsClasspathScanner names the plugin after the jar file (no extension) and records no owner evidence.
        val scanned = JenkinsStepMetadata(
            name = "sh",
            plugin = "workflow-durable-task-step-1400.v7fd111b_ec82f",
            provenance = MetadataProvenance(
                SourceKind.STATIC_DISCOVERY,
                plugin = "workflow-durable-task-step-1400.v7fd111b_ec82f",
            ),
            parameters = mapOf("script" to StepParameter("script", "String")),
            // The placeholder text earlier scanner versions emitted; it must not replace curated text.
            documentation = "Loaded from org.jenkinsci.plugins.workflow.steps.durable_task.ShellStep\$DescriptorImpl",
        )
        val curated = assertNotNull(VersionedMetadataLoader().loadMerged().getStep("sh"))
        val context = JenkinsContext(
            configuration = JenkinsConfiguration(),
            workspaceRoot = tempDir,
            pluginManager = JenkinsPluginManager(),
            bundledMetadataLoader = { VersionedMetadataLoader().loadMerged() },
            classpathScanner = { BundledJenkinsMetadata(steps = mapOf("sh" to scanned), globalVariables = emptyMap()) },
        )
        val classpath = listOf(tempDir.resolve("workflow-durable-task-step-1400.v7fd111b_ec82f.jar"))
        context.scanClasspath(classpath)

        val metadata = context.getAllMetadata(classpath)

        // Hover reads getStep and completion reads steps / getStep(...).namedParams.
        assertTrue("sh" in metadata.steps, "sh must stay offered as a step")
        val sh = assertNotNull(metadata.getStep("sh"), "sh must stay resolvable for hover")
        assertEquals("workflow-durable-task-step", sh.plugin)
        assertTrue(
            sh.namedParams.keys.containsAll(listOf("script", "returnStdout", "returnStatus")),
            "completion keys: ${sh.namedParams.keys}",
        )
        assertEquals(curated.documentation, sh.documentation, "the curated description survives the scan")
        assertEquals(curated.documentationUrl, sh.documentationUrl)
        assertEquals(curated.category, sh.category)
    }

    @Test
    fun `matching evidenced owner preserves legacy and contributed parameters`() {
        val dynamic = JenkinsStepMetadata(
            name = "sh",
            plugin = "workflow-durable-task-step",
            ownerPlugin = "workflow-durable-task-step",
            ownerEvidence = OwnerEvidence.CURATED,
            provenance = MetadataProvenance(SourceKind.CURATED, plugin = "workflow-durable-task-step"),
            parameters = mapOf("extra" to StepParameter("extra", "String")),
        )
        val context = JenkinsContext(
            configuration = JenkinsConfiguration(),
            workspaceRoot = tempDir,
            pluginManager = JenkinsPluginManager(),
            bundledMetadataLoader = { VersionedMetadataLoader().loadMerged() },
            classpathScanner = { BundledJenkinsMetadata(steps = mapOf("sh" to dynamic), globalVariables = emptyMap()) },
        )
        val classpath = listOf(tempDir.resolve("owner-evidence.jar"))
        context.scanClasspath(classpath)
        val metadata = context.getAllMetadata(classpath)
        val sh = assertNotNull(metadata.getStep("sh"))
        assertTrue("script" in sh.namedParams)
        assertTrue("extra" in sh.namedParams)
        assertEquals(1, metadata.catalogue.candidates(SymbolKind.EXECUTABLE_STEP, "sh").size)
    }
}
