// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.config.ModeResolver
import com.github.albertocavalcante.gvy.gls.project.JenkinsCapabilities
import com.github.albertocavalcante.gvy.gls.providers.completion.JenkinsStepCompletionProvider
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContext
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderProfile
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderer
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.JenkinsStepHoverStrategy
import com.github.albertocavalcante.gvy.jenkins.metadata.JenkinsStepMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MetadataMerger
import com.github.albertocavalcante.gvy.jenkins.metadata.MetadataProvenance
import com.github.albertocavalcante.gvy.jenkins.metadata.SourceKind
import com.github.albertocavalcante.gvy.jenkins.metadata.StepParameter
import com.github.albertocavalcante.gvy.jenkins.metadata.VersionedMetadataLoader
import com.github.albertocavalcante.gvy.jenkins.metadata.enrichment.EnrichmentMetadataLoader
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.junit.jupiter.api.Test
import java.net.URI

/**
 * A classpath scan records `sh` with the jar name as its plugin and no owner evidence. Real bundled and
 * stable metadata must still give `sh` its hover and completion, rather than an unresolved ambiguity.
 */
class JenkinsScannedStepMetadataTest {

    private val jenkinsFileUri = URI.create("file:///workspace/Jenkinsfile")

    private val metadata: MergedJenkinsMetadata by lazy {
        val scannedPlugin = "workflow-durable-task-step-1400.v7fd111b_ec82f"
        val scanned = JenkinsStepMetadata(
            name = "sh",
            plugin = scannedPlugin,
            provenance = MetadataProvenance(SourceKind.STATIC_DISCOVERY, plugin = scannedPlugin),
            parameters = mapOf("script" to StepParameter("script", "String")),
            documentation = "Loaded from org.jenkinsci.plugins.workflow.steps.durable_task.ShellStep",
        )
        MetadataMerger.mergeWithEnrichment(
            VersionedMetadataLoader().loadMergedAll(dynamicSteps = mapOf("sh" to scanned)),
            EnrichmentMetadataLoader().load(),
        )
    }

    @Test
    fun `completion offers sh and its parameter keys`() {
        val steps = JenkinsStepCompletionProvider.getStepCompletions(metadata).map { it.label }
        val keys = JenkinsStepCompletionProvider.getParameterCompletions("sh", emptySet(), metadata).map { it.label }

        assertThat(steps).contains("sh")
        assertThat(keys).contains("script:", "returnStdout:", "returnStatus:")
    }

    @Test
    fun `hover describes sh with its curated plugin`() {
        val capabilities = mockk<JenkinsCapabilities>(relaxed = true)
        every { capabilities.getAllMetadata(any()) } returns metadata
        every { capabilities.getGlobalVariables() } returns emptyList()
        val modeResolver = mockk<ModeResolver>()
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true

        val model = JenkinsStepHoverStrategy(capabilities, modeResolver)
            .generateHover(parseCall("sh('make')"), HoverContext(null, mockk(relaxed = true), jenkinsFileUri))

        val value = model?.let { HoverRenderer.render(it, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value }
        assertThat(value).startsWith("Jenkins Step\n")
        assertThat(value).contains("sh(")
        assertThat(value).contains("*workflow-durable-task-step")
        assertThat(value).contains("`returnStdout`")
        assertThat(value).contains("Execute a shell script on a node.")
        assertThat(value).doesNotContain("Loaded from")
    }

    private fun parseCall(code: String): MethodCallExpression {
        val result = GroovyParserFacade().parse(ParseRequest(jenkinsFileUri, code))
        val statement = result.ast!!.statementBlock.statements.first() as ExpressionStatement
        return statement.expression as MethodCallExpression
    }
}
