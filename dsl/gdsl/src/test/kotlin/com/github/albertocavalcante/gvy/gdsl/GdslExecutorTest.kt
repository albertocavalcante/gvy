// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gdsl

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class GdslExecutorTest {

    private val executor = GdslExecutor()

    @Nested
    inner class BundledSamples {

        @Test
        fun `reads the Spock GDSL sample`() {
            val script = this::class.java.getResource("/bundled-gdsls/spock.gdsl")?.readText()
                ?: error("Spock GDSL sample not found")

            assertThat(executor.executeAndCapture(script, "spock.gdsl").success).isTrue()
        }

        @Test
        fun `reads the Grails GDSL sample`() {
            val script = this::class.java.getResource("/bundled-gdsls/grails.gdsl")?.readText()
                ?: error("Grails GDSL sample not found")

            assertThat(executor.executeAndCapture(script, "grails.gdsl").success).isTrue()
        }
    }

    @Nested
    inner class ExecuteAndCaptureMethod {

        @Test
        fun `captures method from simple contributor`() {
            val script = """
                def ctx = context(ctype: "java.lang.String")
                contributor(ctx) {
                    method(name: "echo", type: "void", doc: "Print message")
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "test.gdsl")

            assertThat(result.success).isTrue()
            assertThat(result.methods).hasSize(1)
            assertThat(result.methods[0].name).isEqualTo("echo")
            assertThat(result.methods[0].returnType).isEqualTo("void")
            assertThat(result.methods[0].documentation).isEqualTo("Print message")
        }

        @Test
        fun `captures property from contributor`() {
            val script = """
                def ctx = context(scope: scriptScope())
                contributor(ctx) {
                    property(name: "env", type: "EnvActionImpl")
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "test.gdsl")

            assertThat(result.success).isTrue()
            assertThat(result.properties).hasSize(1)
            assertThat(result.properties[0].name).isEqualTo("env")
            assertThat(result.properties[0].type).isEqualTo("EnvActionImpl")
        }

        @Test
        fun `captures method with positional parameters`() {
            val script = """
                contributor([context()]) {
                    method(name: "echo", type: "void", params: [message: 'java.lang.String'])
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "test.gdsl")

            assertThat(result.methods[0].parameters).hasSize(1)
            assertThat(result.methods[0].parameters[0].name).isEqualTo("message")
            assertThat(result.methods[0].parameters[0].type).isEqualTo("java.lang.String")
        }

        @Test
        fun `captures method with named parameters`() {
            val script = """
                contributor([context()]) {
                    method(name: "sh", type: "Object", namedParams: [
                        parameter(name: 'script', type: 'String'),
                        parameter(name: 'returnStdout', type: 'boolean'),
                    ])
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "test.gdsl")

            assertThat(result.methods[0].namedParameters).hasSize(2)
            assertThat(result.methods[0].namedParameters[0].name).isEqualTo("script")
            assertThat(result.methods[0].namedParameters[1].name).isEqualTo("returnStdout")
        }

        @Test
        fun `captures explicit and omitted named parameter requiredness`() {
            val script = """
                contributor([context()]) {
                    method(name: "sample", namedParams: [
                        parameter(name: 'unknown'),
                        parameter(name: 'optional', required: false),
                        parameter(name: 'required', required: true),
                    ])
                }
            """.trimIndent()
            val result = executor.executeAndCapture(script, "test.gdsl")
            assertThat(result.success).isTrue()
            assertThat(result.methods.single().namedParameters.map { it.required }).containsExactly(null, false, true)
        }

        @Test
        fun `captures multiple methods from single contributor`() {
            val script = """
                contributor([context()]) {
                    method(name: "echo", type: "void")
                    method(name: "sh", type: "Object")
                    method(name: "bat", type: "Object")
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "test.gdsl")

            assertThat(result.methods).hasSize(3)
            assertThat(result.methods.map { it.name }).containsExactly("echo", "sh", "bat")
        }

        @Test
        fun `captures methods and properties from multiple contributors`() {
            val script = """
                def scriptCtx = context(scope: scriptScope())
                contributor(scriptCtx) {
                    method(name: "echo", type: "void")
                    property(name: "env", type: "EnvActionImpl")
                }

                def nodeCtx = context(scope: closureScope())
                contributor(nodeCtx) {
                    method(name: "sh", type: "Object")
                    property(name: "currentBuild", type: "RunWrapper")
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "test.gdsl")

            assertThat(result.methods).hasSize(2)
            assertThat(result.properties).hasSize(2)
            assertThat(result.methods.map { it.name }).containsExactlyInAnyOrder("echo", "sh")
            assertThat(result.properties.map { it.name }).containsExactlyInAnyOrder("env", "currentBuild")
        }

        @Test
        fun `returns error result for invalid script`() {
            val script = """
                this is not valid groovy syntax {{{
            """.trimIndent()

            val result = executor.executeAndCapture(script, "invalid.gdsl")

            assertThat(result.success).isFalse()
            assertThat(result.error).isNotNull()
            assertThat(result.methods).isEmpty()
            assertThat(result.properties).isEmpty()
        }

        @Test
        fun `skips a throw statement instead of running it`() {
            val script = """
                throw new RuntimeException("Test error")
            """.trimIndent()

            val result = executor.executeAndCapture(script, "error.gdsl")

            assertThat(result.success).isTrue()
            assertThat(result.warnings).singleElement().asString().contains("ThrowStatement")
        }

        @Test
        fun `handles empty contributor`() {
            val script = """
                contributor([context()]) {
                    // empty
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "empty.gdsl")

            assertThat(result.success).isTrue()
            assertThat(result.methods).isEmpty()
            assertThat(result.properties).isEmpty()
        }

        @Test
        fun `handles script with no contributors`() {
            val script = """
                def x = 1 + 2
            """.trimIndent()

            val result = executor.executeAndCapture(script, "no-contributor.gdsl")

            assertThat(result.success).isTrue()
            assertThat(result.methods).isEmpty()
            assertThat(result.properties).isEmpty()
        }
    }

    @Nested
    inner class JenkinsGdslParsing {

        @Test
        fun `parses Jenkins-style GDSL with script scope`() {
            val script = """
                //The global script scope
                def ctx = context(scope: scriptScope())
                contributor(ctx) {
                    method(name: 'echo', type: 'Object', params: [message:'java.lang.String'], doc: 'Print Message')
                    method(name: 'error', type: 'Object', params: [message:'java.lang.String'], doc: 'Error signal')
                    property(name: 'env', type: 'org.jenkinsci.plugins.workflow.cps.EnvActionImpl')
                    property(name: 'params', type: 'org.jenkinsci.plugins.workflow.cps.ParamsVariable')
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "jenkins.gdsl")

            assertThat(result.success).isTrue()
            assertThat(result.methods).hasSize(2)
            assertThat(result.properties).hasSize(2)
            assertThat(result.methods.map { it.name }).containsExactly("echo", "error")
            assertThat(result.properties.map { it.name }).containsExactly("env", "params")
        }

        @Test
        fun `parses Jenkins-style GDSL with closure scope`() {
            val script = """
                //Steps that require a node context
                def nodeCtx = context(scope: closureScope())
                contributor(nodeCtx) {
                    method(name: 'sh', type: 'Object', params: [script:'java.lang.String'], doc: 'Shell Script')
                    method(name: 'bat', type: 'Object', params: [script:'java.lang.String'], doc: 'Windows Batch Script')
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "jenkins-node.gdsl")

            assertThat(result.success).isTrue()
            assertThat(result.methods).hasSize(2)
            assertThat(result.methods.map { it.name }).containsExactly("sh", "bat")
        }

        @Test
        fun `enclosingCall in if condition applies scope only inside the if block`() {
            val script = """
                def nodeCtx = context(scope: closureScope())
                contributor(nodeCtx) {
                    if (enclosingCall('node')) {
                        method(name: 'sh', type: 'Object')
                    }
                    method(name: 'afterNode', type: 'Object')
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "enclosing-direct.gdsl")

            assertThat(result.success).isTrue()
            val byName = result.methods.associateBy { it.name }
            assertThat(byName.getValue("sh").enclosingCall).isEqualTo("node")
            assertThat(byName.getValue("afterNode").enclosingCall).isNull()
        }

        @Test
        fun `local enclosingCall variable applies scope only inside guarding if block without leaking`() {
            val script = """
                def nodeCtx = context(scope: closureScope())
                contributor(nodeCtx) {
                    def call = enclosingCall('node')
                    method(name: 'beforeIf', type: 'Object')
                    if (call) {
                        method(name: 'insideIf', type: 'Object')
                        property(name: 'insideProp', type: 'java.lang.String')
                    }
                    method(name: 'afterIf', type: 'Object')
                    property(name: 'afterProp', type: 'java.lang.String')
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "enclosing-local.gdsl")

            assertThat(result.success).isTrue()
            val methodsByName = result.methods.associateBy { it.name }
            val propsByName = result.properties.associateBy { it.name }
            assertThat(methodsByName.getValue("beforeIf").enclosingCall).isNull()
            assertThat(methodsByName.getValue("insideIf").enclosingCall).isEqualTo("node")
            assertThat(propsByName.getValue("insideProp").enclosingCall).isEqualTo("node")
            assertThat(methodsByName.getValue("afterIf").enclosingCall).isNull()
            assertThat(propsByName.getValue("afterProp").enclosingCall).isNull()
        }

        @Test
        fun `nested enclosingCall restores outer scope after inner if block`() {
            val script = """
                contributor(context(scope: closureScope())) {
                    if (enclosingCall('node')) {
                        if (enclosingCall('stage')) {
                            method(name: 'innerStep', type: 'Object')
                        }
                        method(name: 'outerAfterInner', type: 'Object')
                    }
                    method(name: 'outsideAll', type: 'Object')
                }
            """.trimIndent()

            val result = executor.executeAndCapture(script, "enclosing-nested.gdsl")

            assertThat(result.success).isTrue()
            val byName = result.methods.associateBy { it.name }
            assertThat(byName.getValue("innerStep").enclosingCall).isEqualTo("stage")
            assertThat(byName.getValue("outerAfterInner").enclosingCall).isEqualTo("node")
            assertThat(byName.getValue("outsideAll").enclosingCall).isNull()
        }
    }
}
