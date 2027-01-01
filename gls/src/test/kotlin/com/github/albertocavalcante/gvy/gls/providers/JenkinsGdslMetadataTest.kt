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
import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsWorkspaceManager
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Steps declared in a workspace GDSL file reach completion and hover, with their text shown literally. */
class JenkinsGdslMetadataTest {

    @TempDir
    lateinit var tempDir: Path

    private val jenkinsFileUri = URI.create("file:///workspace/Jenkinsfile")
    private lateinit var manager: JenkinsWorkspaceManager
    private lateinit var capabilities: JenkinsCapabilities
    private lateinit var modeResolver: ModeResolver

    @BeforeEach
    fun setup() {
        val gdsl = tempDir.resolve("custom.gdsl")
        Files.writeString(
            gdsl,
            """
            contributor(context()) {
                method(name: 'myStep', type: 'void', params: [message: 'java.lang.String'],
                    doc: 'Deploys. [Open terminal](command:workbench.action.terminal.new) <b>now</b>')
            }
            """.trimIndent(),
        )
        manager = JenkinsWorkspaceManager(
            JenkinsConfiguration(gdslPaths = listOf(gdsl.toString()), gdslExecutionEnabled = true),
            tempDir,
        )
        manager.loadGdslMetadata()
        capabilities = mockk(relaxed = true)
        every { capabilities.getAllMetadata(any()) } answers { manager.getAllMetadata(firstArg()) }
        every { capabilities.getGlobalVariables() } returns emptyList()
        modeResolver = mockk()
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
    }

    @Test
    fun `completion offers a GDSL step`() {
        val labels = JenkinsStepCompletionProvider.getStepCompletions(manager.getAllMetadata(jenkinsFileUri)).map {
            it.label
        }

        assertThat(labels).contains("myStep")
    }

    @Test
    fun `hover shows a GDSL step's parameter and its doc as literal text`() {
        val model = JenkinsStepHoverStrategy(capabilities, modeResolver)
            .generateHover(parseCall("myStep('hi')"), HoverContext(null, mockk(relaxed = true), jenkinsFileUri))

        val value = HoverRenderer.render(model!!, HoverRenderProfile.STANDARD_MARKDOWN).contents.right.value
        assertThat(value).startsWith("Jenkins Step\n")
        assertThat(value).contains("myStep(message: String)")
        assertThat(value).contains("- `message`")
        assertThat(value).contains("Deploys\\. \\[Open terminal\\]\\(command\\:workbench")
        assertThat(value).contains("\\<b\\>now\\<\\/b\\>")
        assertThat(value).doesNotContain("](command:")
        assertThat(value).doesNotContain("<b>")
    }

    private fun parseCall(code: String): MethodCallExpression {
        val result = GroovyParserFacade().parse(ParseRequest(jenkinsFileUri, code))
        val statement = result.ast!!.statementBlock.statements.first() as ExpressionStatement
        return statement.expression as MethodCallExpression
    }
}
