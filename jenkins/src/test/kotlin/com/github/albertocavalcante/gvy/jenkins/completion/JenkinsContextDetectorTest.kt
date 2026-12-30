// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.completion

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for JenkinsContextDetector - detects cursor context in Jenkinsfiles.
 *
 * TDD RED phase: These tests define expected context detection behavior.
 */
class JenkinsContextDetectorTest {

    @Test
    fun `detects env dot context`() {
        val line = "    def x = env."
        val context = JenkinsContextDetector.detectFromLine(line, position = 16)

        assertTrue(context.isEnvContext)
        assertFalse(context.isPostContext)
        assertFalse(context.isOptionsContext)
    }

    @Test
    fun `detects env dot context with partial text`() {
        val line = "    def x = env.BU"
        val context = JenkinsContextDetector.detectFromLine(line, position = 18)

        assertTrue(context.isEnvContext)
        assertEquals("BU", context.partialText)
    }

    @Test
    fun `detects params dot context`() {
        val line = "    if (params."
        val context = JenkinsContextDetector.detectFromLine(line, position = 15)

        assertTrue(context.isParamsContext)
    }

    @Test
    fun `detects currentBuild dot context`() {
        val line = "    echo currentBuild."
        val context = JenkinsContextDetector.detectFromLine(line, position = 22)

        assertTrue(context.isCurrentBuildContext)
    }

    @Test
    fun `detects post block context`() {
        val lines = listOf(
            "pipeline {",
            "    stages { }",
            "    post {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 3, column = 8)

        assertTrue(context.isPostContext)
        assertEquals("post", context.currentBlock)
    }

    @Test
    fun `detects options block context`() {
        val lines = listOf(
            "pipeline {",
            "    options {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 8)

        assertTrue(context.isOptionsContext)
    }

    @Test
    fun `detects agent block context`() {
        val lines = listOf(
            "pipeline {",
            "    agent {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 8)

        assertTrue(context.isAgentContext)
        assertEquals("agent", context.currentBlock)
    }

    @Test
    fun `detects stage block context`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 3, column = 12)

        assertTrue(context.isStageContext)
    }

    @Test
    fun `detects steps block context`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            steps {",
            "                ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 4, column = 16)

        assertTrue(context.isStepsContext)
        assertEquals("steps", context.currentBlock)
    }

    @Test
    fun `detects when block context`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Deploy') {",
            "            when {",
            "                ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 4, column = 16)

        assertTrue(context.isWhenContext)
    }

    @Test
    fun `detects environment block context`() {
        val lines = listOf(
            "pipeline {",
            "    environment {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 8)

        assertTrue(context.isEnvironmentContext)
    }

    @Test
    fun `detects parameters block context`() {
        val lines = listOf(
            "pipeline {",
            "    parameters {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 8)

        assertTrue(context.isParametersContext)
    }

    @Test
    fun `detects triggers block context`() {
        val lines = listOf(
            "pipeline {",
            "    triggers {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 8)

        assertTrue(context.isTriggersContext)
    }

    @Test
    fun `detects tools block context`() {
        val lines = listOf(
            "pipeline {",
            "    tools {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 8)

        assertTrue(context.isToolsContext)
    }

    @Test
    fun `detects script block context in declarative`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            steps {",
            "                script {",
            "                    ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 5, column = 20)

        assertTrue(context.isScriptContext)
    }

    @Test
    fun `detects nested post success context`() {
        val lines = listOf(
            "pipeline {",
            "    post {",
            "        success {",
            "            ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 3, column = 12)

        assertTrue(context.isPostContext)
        assertEquals("success", context.postCondition)
    }

    @Test
    fun `current block reports success inside post condition`() {
        val lines = listOf(
            "pipeline {",
            "    post {",
            "        success {",
            "            ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 4, column = 12)

        assertEquals("success", context.currentBlock)
    }

    @Test
    fun `detects step parameter context`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Test') {",
            "            steps {",
            "                sh ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 4, column = 19)

        assertTrue(context.isStepParameterContext)
        assertEquals("sh", context.currentStepName)
    }

    @Test
    fun `detects step named parameter context`() {
        val line = "                sh script: 'test', return"
        val context = JenkinsContextDetector.detectFromLine(line, position = 40)

        assertTrue(context.isStepParameterContext)
        assertEquals("sh", context.currentStepName)
    }

    @Test
    fun `handles empty document`() {
        val lines = emptyList<String>()
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 0, column = 0)

        assertFalse(context.isPostContext)
        assertFalse(context.isOptionsContext)
        assertTrue(context.isTopLevel)
    }

    @Test
    fun `handles scripted pipeline context`() {
        val lines = listOf(
            "node {",
            "    stage('Build') {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 8)

        assertTrue(context.isScriptedPipeline)
        assertTrue(context.isInNode)
    }

    @Test
    fun `identifies declarative pipeline`() {
        val lines = listOf(
            "pipeline {",
            "    agent any",
            "    stages {",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 4)

        assertTrue(context.isDeclarativePipeline)
        assertFalse(context.isScriptedPipeline)
    }

    @Test
    fun `tracks enclosing blocks`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            steps {",
            "                ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 4, column = 16)

        assertEquals(listOf("pipeline", "stages", "stage", "steps"), context.enclosingBlocks)
    }

    @Test
    fun `one-line post condition opening is tracked`() {
        val lines = listOf(
            "pipeline {",
            "    post { always {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 2, column = 8)

        assertEquals(listOf("pipeline", "post", "always"), context.enclosingBlocks)
        assertEquals("always", context.currentBlock)
    }

    @Test
    fun `when expression blocks are tracked as enclosing blocks`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            when {",
            "                allOf {",
            "                    expression {",
            "                        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 6, column = 24)

        assertEquals(
            listOf("pipeline", "stages", "stage", "when", "allOf", "expression"),
            context.enclosingBlocks,
        )
    }

    @Test
    fun `when condition combinators anyOf and not are tracked`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            when { anyOf { not {",
            "                ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 4, column = 16)

        assertEquals(listOf("pipeline", "stages", "stage", "when", "anyOf", "not"), context.enclosingBlocks)
    }

    @Test
    fun `a block opening inside a string literal is ignored`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            steps {",
            "                echo 'always {'",
            "                ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 5, column = 16)

        assertEquals(listOf("pipeline", "stages", "stage", "steps"), context.enclosingBlocks)
    }

    @Test
    fun `a closing brace inside a string literal does not close the block`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            steps {",
            "                echo \"}\" /* } */",
            "                ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 5, column = 16)

        assertEquals(listOf("pipeline", "stages", "stage", "steps"), context.enclosingBlocks)
    }

    @Test
    fun `text after the cursor on the cursor line does not close blocks`() {
        // One-line `when { allOf { branch 'x'; | } }`, or an editor that auto-closed `allOf { | }`.
        val line = "            when { allOf { branch 'main'; } }"
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            line,
        )
        val column = line.indexOf("; }") + 2
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 3, column = column)

        assertEquals(listOf("pipeline", "stages", "stage", "when", "allOf"), context.enclosingBlocks)
        assertEquals("when", context.currentBlock)
    }

    @Test
    fun `after a stage closes inside parallel, the cursor is back in parallel`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Parallel') {",
            "            parallel {",
            "                stage('A') {",
            "                    steps { sh 'make' }",
            "                }",
            "                ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 7, column = 16)

        assertEquals(listOf("pipeline", "stages", "stage", "parallel"), context.enclosingBlocks)
    }

    @Test
    fun `a closed block inside an untracked if block does not linger`() {
        val lines = listOf(
            "pipeline {",
            "    stages {",
            "        stage('Build') {",
            "            steps {",
            "                script {",
            "                    if (params.DEPLOY) {",
            "                        stage('Deploy') {",
            "                        }",
            "                        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 8, column = 24)

        assertEquals(listOf("pipeline", "stages", "stage", "steps", "script"), context.enclosingBlocks)
    }

    /** Inside `steps {}` of a stage, after [body] (lines that open and close within the steps block). */
    private fun enclosingAfter(vararg body: String): List<String> {
        val lines = listOf(
            "pipeline {",
            "    agent any",
            "    stages {",
            "        stage('Build') {",
            "            steps {",
        ) + body + "                "
        return JenkinsContextDetector.detectFromDocument(
            lines,
            lineNumber = lines.lastIndex,
            column = 16,
        ).enclosingBlocks
    }

    private val inSteps = listOf("pipeline", "stages", "stage", "steps")

    @Test
    fun `braces and block keywords inside a multi-line triple-quoted shell script do not shift the blocks`() {
        assertEquals(
            inSteps,
            enclosingAfter(
                "                sh '''",
                "                    if [ -f x ]; then { echo hi; }",
                "                    }",
                "                    post { success {",
                "                '''",
            ),
        )
    }

    @Test
    fun `a multi-line GString does not shift the blocks`() {
        assertEquals(
            inSteps,
            enclosingAfter(
                "                sh \"\"\"",
                "                    echo \"${'$'}{env.X} }\"",
                "                    always {",
                "                \"\"\"",
            ),
        )
    }

    @Test
    fun `a multi-line block comment does not shift the blocks`() {
        assertEquals(
            inSteps,
            enclosingAfter(
                "                /* disabled:",
                "                stage('Old') {",
                "                } } }",
                "                */",
            ),
        )
    }

    @Test
    fun `a multi-line dollar-slashy string does not shift the blocks`() {
        assertEquals(
            inSteps,
            enclosingAfter(
                "                def json = ${'$'}/",
                "                    { \"a\": { \"b\": 1 } } }",
                "                /${'$'}",
            ),
        )
    }

    @Test
    fun `a multi-line slashy regex does not shift the blocks, while division stays code`() {
        assertEquals(
            inSteps,
            enclosingAfter(
                "                def re = /^a{2}",
                "                    }b/",
                "                def half = total / 2 / count",
            ),
        )
    }

    @Test
    fun `a stray quote early in the file does not blank the blocks after it`() {
        val lines = listOf(
            "pipeline {",
            "    agent any",
            "    stages {",
            "        stage('A') {",
            "            steps {",
            "                echo 'half-edited",
            "            }",
            "        }",
            "    }",
            "    post {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 10, column = 8)

        assertEquals(listOf("pipeline", "post"), context.enclosingBlocks)
    }

    @Test
    fun `a GString with a multi-line closure interpolation does not shift the blocks`() {
        assertEquals(
            inSteps,
            enclosingAfter(
                "                echo \"Files: ${'$'}{files.collect { f ->",
                "                    f.name } }\"",
            ),
        )
    }

    @Test
    fun `a half-typed GString interpolation does not swallow the braces after it`() {
        val lines = listOf(
            "pipeline {",
            "    agent any",
            "    stages {",
            "        stage('A') {",
            "            steps {",
            "                echo \"${'$'}{env.X",
            "            }",
            "        }",
            "    }",
            "    post {",
            "        ",
        )
        val context = JenkinsContextDetector.detectFromDocument(lines, lineNumber = 10, column = 8)

        assertEquals(listOf("pipeline", "post"), context.enclosingBlocks)
    }

    /** Enclosing blocks at the end of [lines] (the cursor sits at the end of the last line). */
    private fun enclosingAtEnd(vararg lines: String): List<String> {
        val context = JenkinsContextDetector.detectFromDocument(lines.toList(), lines.lastIndex, lines.last().length)
        return context.enclosingBlocks
    }

    @Test
    fun `matrix, axes, axis, excludes and exclude are tracked`() {
        val head = arrayOf("pipeline {", "  stages {", "    stage('M') {", "      matrix {")
        assertEquals(listOf("pipeline", "stages", "stage", "matrix"), enclosingAtEnd(*head, "        "))
        assertEquals(
            listOf("pipeline", "stages", "stage", "matrix", "axes", "axis"),
            enclosingAtEnd(*head, "        axes {", "          axis {", "            "),
        )
        assertEquals(
            listOf("pipeline", "stages", "stage", "matrix", "excludes", "exclude"),
            enclosingAtEnd(*head, "        excludes {", "          exclude {", "            "),
        )
    }

    @Test
    fun `agent sub-blocks are tracked`() {
        val head = arrayOf("pipeline {", "  agent {")
        assertEquals(listOf("pipeline", "agent", "docker"), enclosingAtEnd(*head, "    docker {", "      "))
        assertEquals(listOf("pipeline", "agent", "dockerfile"), enclosingAtEnd(*head, "    dockerfile {", "      "))
        assertEquals(listOf("pipeline", "agent", "kubernetes"), enclosingAtEnd(*head, "    kubernetes {", "      "))
    }

    @Test
    fun `a stage input block is tracked`() {
        assertEquals(
            listOf("pipeline", "stages", "stage", "input"),
            enclosingAtEnd("pipeline {", "  stages {", "    stage('D') {", "      input {", "        "),
        )
    }

    @Test
    fun `an untracked timeout block that closes inside steps leaves the cursor in steps`() {
        assertEquals(
            listOf("pipeline", "stages", "stage", "steps"),
            enclosingAtEnd(
                "pipeline {",
                "  stages {",
                "    stage('B') {",
                "      steps {",
                "        timeout(time: 1) {",
                "          sh 'make'",
                "        }",
                "        ",
            ),
        )
    }

    @Test
    fun `detects multi-line stage and next-line agent block headers`() {
        assertEquals(
            listOf("pipeline", "stages", "stage"),
            enclosingAtEnd(
                "pipeline {",
                "  stages {",
                "    stage(",
                "      'Build'",
                "    ) {",
                "      ",
            ),
        )
        assertEquals(
            listOf("pipeline", "agent"),
            enclosingAtEnd(
                "pipeline {",
                "  agent",
                "  {",
                "    ",
            ),
        )
    }

    @Test
    fun `detects stage block header with nested parentheses`() {
        assertEquals(
            listOf("pipeline", "stages", "stage"),
            enclosingAtEnd(
                "pipeline {",
                "  stages {",
                "    stage(getName()) {",
                "      ",
            ),
        )
    }

    @Test
    fun `does not trigger property context inside strings, comments, or suffixed identifiers`() {
        val inString = JenkinsContextDetector.detectFromLine("echo \"see env.\"", position = 14)
        assertFalse(inString.isEnvContext)

        val bareString = JenkinsContextDetector.detectFromLine("\"see env.\"", position = 9)
        assertFalse(bareString.isEnvContext)

        val inComment = JenkinsContextDetector.detectFromLine("// env.", position = 7)
        assertFalse(inComment.isEnvContext)

        val suffixedEnv = JenkinsContextDetector.detectFromLine("myenv.", position = 6)
        assertFalse(suffixedEnv.isEnvContext)

        val qualifiedEnv = JenkinsContextDetector.detectFromLine("foo.env.", position = 8)
        assertFalse(qualifiedEnv.isEnvContext)

        val suffixedParams = JenkinsContextDetector.detectFromLine("myparams.", position = 9)
        assertFalse(suffixedParams.isParamsContext)

        val suffixedBuild = JenkinsContextDetector.detectFromLine("mycurrentBuild.", position = 15)
        assertFalse(suffixedBuild.isCurrentBuildContext)
    }

    @Test
    fun `does not treat Groovy keywords as step parameter context`() {
        val keywords = listOf("if", "else", "return", "def", "for", "while", "try", "catch", "class")
        for (keyword in keywords) {
            val line = "    $keyword "
            val context = JenkinsContextDetector.detectFromLine(line, position = line.length)
            assertFalse(context.isStepParameterContext, "Keyword '$keyword' must not trigger step parameter context")
            assertEquals(null, context.currentStepName, "Keyword '$keyword' must not be currentStepName")
        }
    }

    @Test
    fun `detects property context inside active GString interpolations but not single-quoted or escaped strings`() {
        val bracedEnv = JenkinsContextDetector.detectFromLine("sh \"echo \${env.BU", position = 17)
        assertTrue(bracedEnv.isEnvContext)
        assertEquals("BU", bracedEnv.partialText)
        assertFalse(bracedEnv.isStepParameterContext)

        val bareEnv = JenkinsContextDetector.detectFromLine("echo \"Branch: \$env.BR", position = 21)
        assertTrue(bareEnv.isEnvContext)
        assertEquals("BR", bareEnv.partialText)

        val escapedDollar = JenkinsContextDetector.detectFromLine("echo \"Branch: \\\$env.", position = 20)
        assertFalse(escapedDollar.isEnvContext)

        val singleQuoted = JenkinsContextDetector.detectFromLine("sh 'echo \${env.", position = 15)
        assertFalse(singleQuoted.isEnvContext)

        val multiLineGString = JenkinsContextDetector.detectFromDocument(
            listOf(
                "pipeline {",
                "  stages {",
                "    stage('Build') {",
                "      steps {",
                "        sh \"\"\"",
                "          echo \${params.DEP",
                "        \"\"\"",
            ),
            lineNumber = 5,
            column = 27,
        )
        assertTrue(multiLineGString.isParamsContext)
        assertEquals("DEP", multiLineGString.partialText)
        assertTrue(multiLineGString.isStepsContext)

        val stringInsideInterpolation =
            JenkinsContextDetector.detectFromLine("sh \"echo \${'env.'", position = 17)
        assertFalse(stringInsideInterpolation.isEnvContext)
    }
}
