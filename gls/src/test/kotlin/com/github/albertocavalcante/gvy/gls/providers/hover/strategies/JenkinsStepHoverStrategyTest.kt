// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.strategies

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.config.ModeResolver
import com.github.albertocavalcante.gvy.gls.project.JenkinsCapabilities
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContext
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderProfile
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderer
import com.github.albertocavalcante.gvy.jenkins.GlobalVariable
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedParameter
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedStepMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.enrichment.DeprecationInfo
import com.github.albertocavalcante.gvy.jenkins.metadata.enrichment.StepCategory
import com.github.albertocavalcante.gvy.jenkins.metadata.extracted.StepScope
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.MarkupKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.nio.file.Path

/**
 * Unit tests for JenkinsStepHoverStrategy.
 *
 * Tests the hover functionality for Jenkins Pipeline steps and vars/ global variables.
 */
class JenkinsStepHoverStrategyTest {

    private lateinit var jenkinsCapabilities: JenkinsCapabilities
    private lateinit var modeResolver: ModeResolver
    private lateinit var strategy: JenkinsStepHoverStrategy
    private lateinit var context: HoverContext

    private val jenkinsFileUri = URI.create("file:///workspace/Jenkinsfile")

    @BeforeEach
    fun setup() {
        jenkinsCapabilities = mockk(relaxed = true)
        modeResolver = mockk()
        strategy = JenkinsStepHoverStrategy(jenkinsCapabilities, modeResolver)

        context = HoverContext(
            moduleNode = null,
            contentGenerator = mockk(relaxed = true),
            documentUri = jenkinsFileUri,
        )
    }

    private fun renderHover(
        node: ASTNode,
        ctx: HoverContext = context,
        profile: HoverRenderProfile = HoverRenderProfile.STANDARD_MARKDOWN,
    ): Hover? = strategy.generateHover(node, ctx)?.let { HoverRenderer.render(it, profile) }

    @Test
    fun `canHandle returns true for MethodCallExpression with jenkinsCapabilities`() {
        val node = mockk<MethodCallExpression>()

        assertThat(strategy.canHandle(node)).isTrue()
    }

    @Test
    fun `canHandle returns false for non-MethodCallExpression`() {
        val node = mockk<VariableExpression>()

        assertThat(strategy.canHandle(node)).isFalse()
    }

    @Test
    fun `canHandle returns false when jenkinsCapabilities is null`() {
        val strategyWithoutCapabilities = JenkinsStepHoverStrategy(null, modeResolver)
        val node = mockk<MethodCallExpression>()

        assertThat(strategyWithoutCapabilities.canHandle(node)).isFalse()
    }

    @Test
    fun `generateHover returns null when Jenkins mode not enabled`() {
        val node = createMethodCallExpression("echo")
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns false

        val result = renderHover(node, context)

        assertThat(result).isNull()
    }

    @Test
    fun `generateHover returns null for non-MethodCallExpression`() {
        val node = mockk<VariableExpression>()
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true

        val result = renderHover(node, context)

        assertThat(result).isNull()
    }

    @Test
    fun `generateHover returns null when method name cannot be determined`() {
        val node = mockk<MethodCallExpression>()
        every { node.methodAsString } returns null
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true

        val result = renderHover(node, context)

        assertThat(result).isNull()
    }

    @Test
    fun `generateHover creates hover for vars global variable with documentation`() {
        val node = createMethodCallExpression("myCustomStep")
        val globalVar = GlobalVariable(
            name = "myCustomStep",
            path = Path.of("/workspace/vars/myCustomStep.groovy"),
            documentation = "This is a custom step from shared library.\n\nIt does something useful.",
            callLineNumber = 5,
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns listOf(globalVar)

        val result = renderHover(node, context)

        assertThat(result).isNotNull()
        val markupContent = result!!.contents.right
        assertThat(markupContent.kind).isEqualTo(MarkupKind.MARKDOWN)
        assertThat(markupContent.value).startsWith("Jenkins Shared Library\n")
        assertThat(markupContent.value).contains("```groovy\nmyCustomStep(...)\n```")
        assertThat(markupContent.value).contains("This is a custom step from shared library")
        assertThat(markupContent.value).contains("*vars/myCustomStep.groovy*")
        assertThat(markupContent.value).doesNotContain("## Jenkins Shared Library")

        // Check hover range
        assertThat(result.range).isNotNull()
        assertThat(result.range.start.line).isEqualTo(0)
        assertThat(result.range.start.character).isEqualTo(0)
        // Groovy lastColumnNumber is exclusive (length + 1, 1-based) -> LSP exclusive end == name length
        assertThat(result.range.end.character).isEqualTo("myCustomStep".length)
    }

    @Test
    fun `generateHover creates hover for vars global variable without documentation`() {
        val node = createMethodCallExpression("undocumentedStep")
        val globalVar = GlobalVariable(
            name = "undocumentedStep",
            path = Path.of("/workspace/vars/undocumentedStep.groovy"),
            documentation = "",
            callLineNumber = 1,
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns listOf(globalVar)

        val result = renderHover(node, context)

        assertThat(result).isNotNull()
        val markupContent = result!!.contents.right
        assertThat(markupContent.kind).isEqualTo(MarkupKind.MARKDOWN)
        assertThat(markupContent.value).startsWith("Jenkins Shared Library\n")
        assertThat(markupContent.value).contains("```groovy\nundocumentedStep(...)\n```")
        assertThat(markupContent.value).contains("*vars/undocumentedStep.groovy*")
        assertThat(markupContent.value).doesNotContain("No documentation available")
        assertThat(markupContent.value).doesNotContain("Add a `vars/undocumentedStep.txt`")
        assertThat(markupContent.value).doesNotContain("---")
    }

    @Test
    fun `generateHover creates hover for Jenkins step with metadata`() {
        val node = createMethodCallExpression("echo")
        val metadata = createMockMetadata(
            stepName = "echo",
            stepDoc = "Prints a message to the console.",
            plugin = "workflow-basic-steps",
            params = mapOf(
                "message" to MergedParameter(
                    name = "message",
                    type = "String",
                    defaultValue = null,
                    description = "The message to print",
                    required = true,
                    validValues = null,
                    examples = emptyList(),
                ),
            ),
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val result = renderHover(node, context)

        assertThat(result).isNotNull()
        val markupContent = result!!.contents.right
        assertThat(markupContent.kind).isEqualTo(MarkupKind.MARKDOWN)
        assertThat(markupContent.value).startsWith("Jenkins Step\n")
        assertThat(markupContent.value).contains("```groovy\necho(message: String)\n```")
        assertThat(markupContent.value).contains("Prints a message to the console")
        assertThat(markupContent.value).contains("**Parameters**")
        assertThat(markupContent.value).contains("- `message` *(required)* — The message to print")
        assertThat(markupContent.value).contains("*workflow-basic-steps*")
        assertThat(markupContent.value).doesNotContain("## Jenkins Step:")
        assertThat(markupContent.value).doesNotContain("### Parameters")
        assertThat(markupContent.value).doesNotContain("**Plugin:**")
    }

    @Test
    fun `generateHover creates hover for Jenkins step with optional parameters`() {
        val node = createMethodCallExpression("readFile")
        val metadata = createMockMetadata(
            stepName = "readFile",
            stepDoc = "Read file from workspace.",
            plugin = "workflow-basic-steps",
            params = mapOf(
                "file" to MergedParameter(
                    name = "file",
                    type = "String",
                    defaultValue = null,
                    description = "Path to the file",
                    required = true,
                    validValues = null,
                    examples = emptyList(),
                ),
                "encoding" to MergedParameter(
                    name = "encoding",
                    type = "String",
                    defaultValue = "UTF-8",
                    description = "File encoding",
                    required = false,
                    validValues = null,
                    examples = emptyList(),
                ),
            ),
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val result = renderHover(node, context)

        assertThat(result).isNotNull()
        val markupContent = result!!.contents.right
        assertThat(markupContent.value).startsWith("Jenkins Step\n")
        assertThat(markupContent.value).contains("readFile(file: String, encoding: String = UTF-8)")
        assertThat(markupContent.value).contains("- `file` *(required)* — Path to the file")
        assertThat(markupContent.value).contains("- `encoding` — File encoding")
        assertThat(markupContent.value).doesNotContain("- `encoding` *(required)*")
    }

    @Test
    fun `step metadata hover range covers only the method name`() {
        val code = "echo 'hi'"
        val node = parseCall(code)
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns
            createMockMetadata("echo", "Prints a message.", null, emptyMap())

        val range = requireNotNull(strategy.generateHover(node, context)?.range)

        assertThat(range.start.character).isEqualTo(0)
        assertThat(range.end.character).isEqualTo("echo".length)
    }

    @Test
    fun `vars hover range covers only the method name`() {
        val code = "myCustomStep 'x'"
        val node = parseCall(code)
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns listOf(
            GlobalVariable(
                name = "myCustomStep",
                path = Path.of("/workspace/vars/myCustomStep.groovy"),
                documentation = "docs",
                callLineNumber = 1,
            ),
        )

        val range = requireNotNull(strategy.generateHover(node, context)?.range)

        assertThat(range.start.character).isEqualTo(0)
        assertThat(range.end.character).isEqualTo("myCustomStep".length)
    }

    private fun parseCall(code: String): MethodCallExpression {
        val result = GroovyParserFacade().parse(ParseRequest(jenkinsFileUri, code))
        val statement = result.ast!!.statementBlock.statements.first() as ExpressionStatement
        return statement.expression as MethodCallExpression
    }

    @Test
    fun `hover range is omitted instead of negative for a synthetic node without position`() {
        val node = createMethodCallExpression("echo")
        every { node.lineNumber } returns -1
        every { node.columnNumber } returns -1
        every { node.lastLineNumber } returns -1
        every { node.lastColumnNumber } returns -1
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns
            createMockMetadata("echo", "Prints a message.", null, emptyMap())

        val hover = strategy.generateHover(node, context)!!

        assertThat(hover.range).isNull()
    }

    @Test
    fun `vars hover range is omitted for a synthetic node without position`() {
        val node = createMethodCallExpression("myCustomStep")
        every { node.lineNumber } returns -1
        every { node.columnNumber } returns -1
        every { node.lastLineNumber } returns -1
        every { node.lastColumnNumber } returns -1
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns listOf(
            GlobalVariable(
                name = "myCustomStep",
                path = Path.of("/workspace/vars/myCustomStep.groovy"),
                documentation = "docs",
                callLineNumber = 1,
            ),
        )

        assertThat(strategy.generateHover(node, context)!!.range).isNull()
    }

    @Test
    fun `generateHover returns null when step not found in metadata`() {
        val node = createMethodCallExpression("unknownStep")
        val metadata = createMockMetadata(
            stepName = "echo",
            stepDoc = "Echo step",
            plugin = null,
            params = emptyMap(),
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val result = renderHover(node, context)

        assertThat(result).isNull()
    }

    @Test
    fun `generateHover returns null when getAllMetadata returns null`() {
        val node = createMethodCallExpression("echo")

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns null

        val result = renderHover(node, context)

        assertThat(result).isNull()
    }

    @Test
    fun `generateHover prefers vars global variable over step metadata`() {
        val node = createMethodCallExpression("echo")
        val globalVar = GlobalVariable(
            name = "echo",
            path = Path.of("/workspace/vars/echo.groovy"),
            documentation = "Custom echo from shared library",
            callLineNumber = 1,
        )
        val metadata = createMockMetadata(
            stepName = "echo",
            stepDoc = "Built-in echo step",
            plugin = "workflow-basic-steps",
            params = emptyMap(),
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns listOf(globalVar)
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val result = renderHover(node, context)

        assertThat(result).isNotNull()
        val markupContent = result!!.contents.right
        // Should prefer the vars/ global variable
        assertThat(markupContent.value).startsWith("Jenkins Shared Library\n")
        assertThat(markupContent.value).contains("```groovy\necho(...)\n```")
        assertThat(markupContent.value).contains("Custom echo from shared library")
        assertThat(markupContent.value).doesNotContain("Built-in echo step")
    }

    @Test
    fun `generateHover creates hover for step without plugin info`() {
        val node = createMethodCallExpression("sh")
        val metadata = createMockMetadata(
            stepName = "sh",
            stepDoc = "Execute shell script",
            plugin = null,
            params = mapOf(
                "script" to MergedParameter(
                    name = "script",
                    type = "String",
                    defaultValue = null,
                    description = "Shell script to execute",
                    required = true,
                    validValues = null,
                    examples = emptyList(),
                ),
            ),
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val result = renderHover(node, context)

        assertThat(result).isNotNull()
        val markupContent = result!!.contents.right
        assertThat(markupContent.value).startsWith("Jenkins Step\n")
        assertThat(markupContent.value).contains("```groovy\nsh(script: String)\n```")
        assertThat(markupContent.value).contains("Execute shell script")
        assertThat(markupContent.value).doesNotContain("**Plugin:**")
    }

    @Test
    fun `generateHover creates hover for step without parameters`() {
        val node = createMethodCallExpression("checkout")
        val metadata = createMockMetadata(
            stepName = "checkout",
            stepDoc = "Check out from version control",
            plugin = "workflow-scm-step",
            params = emptyMap(),
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val result = renderHover(node, context)

        assertThat(result).isNotNull()
        val markupContent = result!!.contents.right
        assertThat(markupContent.value).startsWith("Jenkins Step\n")
        assertThat(markupContent.value).contains("```groovy\ncheckout()\n```")
        assertThat(markupContent.value).contains("Check out from version control")
        assertThat(markupContent.value).doesNotContain("**Parameters**")
        assertThat(markupContent.value).doesNotContain("### Parameters")
    }

    // Helper function to create a mock MethodCallExpression
    private fun createMethodCallExpression(methodName: String): MethodCallExpression {
        val methodCall = mockk<MethodCallExpression>(relaxed = true)
        every { methodCall.methodAsString } returns methodName
        every { methodCall.isImplicitThis } returns true
        every { methodCall.lineNumber } returns 1
        every { methodCall.columnNumber } returns 1
        every { methodCall.lastLineNumber } returns 1
        every { methodCall.lastColumnNumber } returns methodName.length + 1
        return methodCall
    }

    @Test
    fun `should return Jenkins hover for non-Jenkinsfile when mode is explicitly JENKINS`() {
        // Test for JENKINS mode on a regular .groovy file (not a Jenkinsfile)
        // This documents the expected behavior when mode wiring is implemented
        val regularGroovyFileUri = URI.create("file:///workspace/src/main/groovy/MyScript.groovy")
        val contextForGroovyFile = HoverContext(
            moduleNode = null,
            contentGenerator = mockk(relaxed = true),
            documentUri = regularGroovyFileUri,
        )

        val node = createMethodCallExpression("echo")
        val metadata = createMockMetadata(
            stepName = "echo",
            stepDoc = "Prints a message to the console.",
            plugin = "workflow-basic-steps",
            params = mapOf(
                "message" to MergedParameter(
                    name = "message",
                    type = "String",
                    defaultValue = null,
                    description = "The message to print",
                    required = true,
                    validValues = null,
                    examples = emptyList(),
                ),
            ),
        )

        // Mock the mode resolver to return true (simulating JENKINS mode explicitly set)
        every { modeResolver.isJenkinsModeEnabled(regularGroovyFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val result = renderHover(node, contextForGroovyFile)

        // Should show Jenkins step hover when mode is explicitly JENKINS
        assertThat(result).isNotNull()
        val markupContent = result!!.contents.right
        assertThat(markupContent.kind).isEqualTo(MarkupKind.MARKDOWN)
        assertThat(markupContent.value).startsWith("Jenkins Step\n")
        assertThat(markupContent.value).contains("```groovy\necho(message: String)\n```")
        assertThat(markupContent.value).contains("Prints a message to the console")
        assertThat(markupContent.value).contains("**Parameters**")
        assertThat(markupContent.value).contains("- `message` *(required)* — The message to print")
        assertThat(markupContent.value).contains("*workflow-basic-steps*")
    }

    @Test
    fun `progressive parameter compression bounds signature and docs for a 10+ parameter step`() {
        val node = createMethodCallExpression("deployRelease")
        val params = linkedMapOf(
            "optFirst" to MergedParameter("optFirst", "String", "alpha", "First optional", false, null, emptyList()),
            "service" to MergedParameter("service", "String", null, "Target service", true, null, emptyList()),
            "optSecond" to MergedParameter("optSecond", "int", "30", "Timeout seconds", false, null, emptyList()),
            "cluster" to MergedParameter("cluster", "String", null, "Cluster name", true, null, emptyList()),
            "optThird" to MergedParameter("optThird", "boolean", "false", "Dry run flag", false, null, emptyList()),
            "optFourth" to MergedParameter("optFourth", "String", "v1", "API version", false, null, emptyList()),
            "optFifth" to MergedParameter("optFifth", "int", "3", "Retry count", false, null, emptyList()),
            "optSixth" to MergedParameter("optSixth", "String", null, "Region", false, null, emptyList()),
            "optSeventh" to MergedParameter("optSeventh", "boolean", "true", "Wait ready", false, null, emptyList()),
            "optEighth" to MergedParameter("optEighth", "String", null, "Namespace", false, null, emptyList()),
            "optNinth" to MergedParameter("optNinth", "String", null, "Owner tag", false, null, emptyList()),
        )
        val metadata = createMockMetadata(
            stepName = "deployRelease",
            stepDoc = "Deploys a release artifact.",
            plugin = "deploy-plugin",
            params = params,
            deprecation = DeprecationInfo(since = "3.0", replacement = "deployV2", message = "Legacy step."),
        )

        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val result = requireNotNull(renderHover(node, context))
        val value = result.contents.right.value
        val signatureBlock = value.substringAfter("```groovy\n").substringBefore("\n```")
        // Signature shows 2 required params first + 3 optional params + elision comment for remaining 6 optional params
        assertThat(signatureBlock).contains("service: String")
        assertThat(signatureBlock).contains("cluster: String")
        assertThat(signatureBlock).contains("optFirst: String = alpha")
        assertThat(signatureBlock).contains("optSecond: int = 30")
        assertThat(signatureBlock).contains("optThird: boolean = false")
        assertThat(signatureBlock).contains("// +6 optional parameters")
        assertThat(signatureBlock).doesNotContain("optFourth")
        assertThat(signatureBlock.indexOf("service")).isLessThan(signatureBlock.indexOf("optFirst"))
        assertThat(signatureBlock.lines().all { it.length <= 56 }).isTrue()

        // Deprecation blockquote appears in Band 2 without warning emoji
        assertThat(value).contains("> **Deprecated** (since 3.0): Legacy step. Use `deployV2` instead.")
        assertThat(value).doesNotContain("⚠")

        // Band 3 docs cap at 5 params (2 required + 3 optional), include (`Type = default`), and show +6 omitted
        assertThat(value).contains("- `service` (`String`) *(required)* — Target service")
        assertThat(value).contains("- `cluster` (`String`) *(required)* — Cluster name")
        assertThat(value).contains("- `optFirst` (`String = alpha`) — First optional")
        assertThat(value).contains("- `optSecond` (`int = 30`) — Timeout seconds")
        assertThat(value).contains("- `optThird` (`boolean = false`) — Dry run flag")
        assertThat(value).doesNotContain("- `optFourth`")
        assertThat(value).contains("*+6 more parameters*")

        // PLAIN_TEXT profile strips all markdown cleanly
        val plainHover = requireNotNull(
            renderHover(node, context, HoverRenderProfile.PLAIN_TEXT),
        )
        assertThat(plainHover.contents.right.kind).isEqualTo(MarkupKind.PLAINTEXT)
        assertThat(plainHover.contents.right.value).doesNotContain("```")
        assertThat(plainHover.contents.right.value).doesNotContain("**")
        assertThat(plainHover.contents.right.value).contains("+6 more parameters")
    }

    @Test
    fun `step with five total parameters documents all five and uses singular optional signature notice`() {
        val node = createMethodCallExpression("notifyBuild")
        val params = linkedMapOf(
            "message" to MergedParameter("message", "String", null, "Message body", true, null, emptyList()),
            "opt1" to MergedParameter("opt1", "String", "a", "First", false, null, emptyList()),
            "opt2" to MergedParameter("opt2", "String", "b", "Second", false, null, emptyList()),
            "opt3" to MergedParameter("opt3", "String", "c", "Third", false, null, emptyList()),
            "opt4" to MergedParameter("opt4", "String", "d", "Fourth", false, null, emptyList()),
        )
        val metadata = createMockMetadata("notifyBuild", "Sends notice.", "notify-plugin", params)
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val value = requireNotNull(renderHover(node, context)).contents.right.value
        assertThat(value).contains("// +1 optional parameter\n")
        assertThat(value).doesNotContain("optional parameters")
        assertThat(value).contains("- `opt4` (`String = d`) — Fourth")
        assertThat(value).doesNotContain("more parameter")
    }

    @Test
    fun `parameters with unknown requiredness are retained without claiming optionality`() {
        val node = createMethodCallExpression("customGdsl")
        val params = linkedMapOf(
            "p1" to MergedParameter("p1", "String", null, "First", null, null, emptyList()),
            "p2" to MergedParameter("p2", "String", null, "Second", null, null, emptyList()),
            "p3" to MergedParameter("p3", "String", null, "Third", null, null, emptyList()),
            "p4" to MergedParameter("p4", "String", null, "Fourth", null, null, emptyList()),
            "p5" to MergedParameter("p5", "String", null, "Fifth", null, null, emptyList()),
        )
        val metadata = createMockMetadata("customGdsl", "GDSL step.", null, params)
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val value = requireNotNull(renderHover(node, context)).contents.right.value
        val signatureBlock = value.substringAfter("```groovy\n").substringBefore("\n```")
        assertThat(signatureBlock).contains("p1: String", "p2: String", "p3: String", "p4: String", "p5: String")
        assertThat(signatureBlock).doesNotContain("optional")
    }

    @Test
    fun `long parameter default value is compressed to stay within 56 characters per line`() {
        val node = createMethodCallExpression("archiveLogs")
        val longDefault = "'" + "a".repeat(60) + "'"
        val params = linkedMapOf(
            "path" to MergedParameter("path", "String", longDefault, "Target path", false, null, emptyList()),
        )
        val metadata = createMockMetadata("archiveLogs", "Archives logs.", "logs-plugin", params)
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val value = requireNotNull(renderHover(node, context)).contents.right.value
        val signatureBlock = value.substringAfter("```groovy\n").substringBefore("\n```")
        assertThat(signatureBlock.lines().all { it.length <= 56 }).isTrue()
        assertThat(signatureBlock).contains("…")
        // Full untruncated default must still appear in the Band 3 parameter bullet.
        assertThat(value).contains(longDefault)
    }

    @Test
    fun `normalizes HTML in Jenkins vars txt and step metadata to clean Markdown`() {
        val varsNode = createMethodCallExpression("deployApp")
        val globalVar = GlobalVariable(
            name = "deployApp",
            path = Path.of("/workspace/vars/deployApp.groovy"),
            documentation = "<p>Deploys <code>app</code> to <a href=\"https://jenkins.example.com\">prod</a>." +
                "<script>alert(1)</script></p>",
            callLineNumber = 1,
        )
        every { modeResolver.isJenkinsModeEnabled(jenkinsFileUri) } returns true
        every { jenkinsCapabilities.getGlobalVariables() } returns listOf(globalVar)

        val varsRendered = requireNotNull(renderHover(varsNode, context)).contents.right.value
        assertThat(varsRendered).contains("Deploys `app` to [prod](https://jenkins.example.com).")
        assertThat(varsRendered).doesNotContain("<p>")
        assertThat(varsRendered).doesNotContain("&lt;p&gt;")
        assertThat(varsRendered).doesNotContain("alert(1)")

        val stepNode = createMethodCallExpression("sh")
        val metadata = createMockMetadata(
            stepName = "sh",
            stepDoc = "<p>Runs a <b>shell</b> script.</p>",
            plugin = "workflow-durable-task-step",
            params = mapOf(
                "script" to MergedParameter(
                    name = "script",
                    type = "String",
                    defaultValue = null,
                    description = "The <code>sh</code> command to run.",
                    required = true,
                    validValues = null,
                    examples = emptyList(),
                ),
            ),
        )
        every { jenkinsCapabilities.getGlobalVariables() } returns emptyList()
        every { jenkinsCapabilities.getAllMetadata(any()) } returns metadata

        val stepRendered = requireNotNull(renderHover(stepNode, context)).contents.right.value
        assertThat(stepRendered).contains("Runs a **shell** script.")
        assertThat(stepRendered).contains("The `sh` command to run.")
        assertThat(stepRendered).doesNotContain("&lt;p&gt;")
        assertThat(stepRendered).doesNotContain("&lt;code&gt;")
    }

    // Helper function to create mock MergedJenkinsMetadata
    private fun createMockMetadata(
        stepName: String,
        stepDoc: String?,
        plugin: String?,
        params: Map<String, MergedParameter>,
        deprecation: DeprecationInfo? = null,
    ): MergedJenkinsMetadata {
        val stepMetadata = MergedStepMetadata(
            name = stepName,
            scope = StepScope.GLOBAL,
            positionalParams = emptyList(),
            namedParams = params,
            extractedDocumentation = null,
            returnType = null,
            plugin = plugin,
            enrichedDescription = stepDoc,
            documentationUrl = null,
            category = StepCategory.UTILITY,
            examples = emptyList(),
            deprecation = deprecation,
        )

        return MergedJenkinsMetadata(
            jenkinsVersion = "2.400",
            steps = mapOf(stepName to stepMetadata),
            globalVariables = emptyMap(),
            sections = emptyMap(),
            directives = emptyMap(),
            declarativeOptions = emptyMap(),
        )
    }
}
