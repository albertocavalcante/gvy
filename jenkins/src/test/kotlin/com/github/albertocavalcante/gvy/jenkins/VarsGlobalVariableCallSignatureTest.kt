// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VarsGlobalVariableCallSignatureTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `parses typed, untyped, generic, and default-value call signatures from vars scripts`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        Files.writeString(
            varsDir.resolve("deployApp.groovy"),
            """
            void call(Map<String, Object> config = [:], String env = 'staging', boolean dryRun = false, body = null) {
                echo "${'$'}env"
            }
            """.trimIndent(),
        )
        Files.writeString(
            varsDir.resolve("deployApp.txt"),
            "<p>Deploys the application to the selected environment.</p>",
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val variable = provider.getGlobalVariables().single()

        assertEquals("deployApp", variable.name)
        assertEquals(1, variable.callLineNumber)
        assertEquals("Deploys the application to the selected environment.", variable.documentation)
        assertEquals(
            listOf(
                GlobalVariableCallSignature(
                    parameters = listOf(
                        GlobalVariableParameter("config", "Map<String, Object>", "[:]"),
                        GlobalVariableParameter("env", "String", "'staging'"),
                        GlobalVariableParameter("dryRun", "boolean", "false"),
                        GlobalVariableParameter("body", "def", "null"),
                    ),
                    returnType = "void",
                    lineNumber = 1,
                ),
            ),
            variable.callSignatures,
        )
    }

    @Test
    fun `parses overloaded call methods without duplicating script methods`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        Files.writeString(
            varsDir.resolve("notifyBuild.groovy"),
            """
            def helper() { 'ignored' }

            def call(String message) {
                echo message
            }

            String call(String channel, String message, boolean urgent = false) {
                return "${'$'}channel:${'$'}message"
            }
            """.trimIndent(),
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val variable = provider.getGlobalVariables().single()

        assertEquals(3, variable.callLineNumber)
        assertEquals(2, variable.callSignatures.size)

        val first = variable.callSignatures[0]
        assertEquals("def", first.returnType)
        assertEquals(listOf(GlobalVariableParameter("message", "String", null)), first.parameters)
        assertEquals(3, first.lineNumber)

        val second = variable.callSignatures[1]
        assertEquals("String", second.returnType)
        assertEquals(
            listOf(
                GlobalVariableParameter("channel", "String", null),
                GlobalVariableParameter("message", "String", null),
                GlobalVariableParameter("urgent", "boolean", "false"),
            ),
            second.parameters,
        )
        assertEquals(7, second.lineNumber)
    }

    @Test
    fun `returns empty callSignatures when vars script has no call method or fails to parse`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        Files.writeString(varsDir.resolve("helpers.groovy"), "def helper(String x) { x }")
        Files.writeString(varsDir.resolve("broken.groovy"), "def call( {")

        val provider = VarsGlobalVariableProvider(tempDir)
        val byName = provider.getGlobalVariables().associateBy { it.name }

        assertTrue(byName.getValue("helpers").callSignatures.isEmpty())
        assertTrue(byName.getValue("broken").callSignatures.isEmpty())
    }

    @Test
    fun `ignores call methods inside helper classes declared in a vars script`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        Files.writeString(
            varsDir.resolve("deploy.groovy"),
            """
            class Request {
                void call(int ignored) {}
            }

            void call(String env) {
                echo env
            }
            """.trimIndent(),
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val variable = provider.getGlobalVariables().single()

        assertEquals(5, variable.callLineNumber)
        assertEquals(
            listOf(
                GlobalVariableCallSignature(
                    parameters = listOf(GlobalVariableParameter("env", "String", null)),
                    returnType = "void",
                    lineNumber = 5,
                ),
            ),
            variable.callSignatures,
        )
    }

    @Test
    fun `slices default values cleanly after astral-plane emoji characters`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        Files.writeString(
            varsDir.resolve("release.groovy"),
            "void call(String icon = '🚀', String tag = 'v1.0') { echo icon + tag }",
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val variable = provider.getGlobalVariables().single()
        val sig = variable.callSignatures.single()

        assertEquals(
            listOf(
                GlobalVariableParameter("icon", "String", "'🚀'"),
                GlobalVariableParameter("tag", "String", "'v1.0'"),
            ),
            sig.parameters,
        )
    }

    @Test
    fun `preserves nested generics and wildcards in vars call parameter and return types`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        Files.writeString(
            varsDir.resolve("matrix.groovy"),
            """
            Map<String, List<Integer>> call(
                List<? extends Number> values,
                Map<String, List<String>> tags
            ) {
                return [:]
            }
            """.trimIndent(),
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val sig = provider.getGlobalVariables().single().callSignatures.single()

        assertEquals("Map<String, List<Integer>>", sig.returnType)
        assertEquals(
            listOf(
                GlobalVariableParameter("values", "List<? extends Number>", null),
                GlobalVariableParameter("tags", "Map<String, List<String>>", null),
            ),
            sig.parameters,
        )
    }
}
