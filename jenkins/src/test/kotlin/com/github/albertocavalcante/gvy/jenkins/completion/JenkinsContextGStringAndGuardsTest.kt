// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.completion

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JenkinsContextGStringAndGuardsTest {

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

        val insideTripleSingleQuoted = JenkinsContextDetector.detectFromDocument(
            listOf(
                "pipeline {",
                "  stages {",
                "    stage('Build') {",
                "      steps {",
                "        sh '''",
                "          echo \"\${env.",
                "        '''",
            ),
            lineNumber = 5,
            column = 23,
        )
        assertFalse(insideTripleSingleQuoted.isEnvContext)
    }
}
