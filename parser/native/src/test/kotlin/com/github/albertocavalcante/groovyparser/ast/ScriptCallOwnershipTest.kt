// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals

class ScriptCallOwnershipTest {

    private val uri = URI.create("file:///workspace/Jenkinsfile")
    private val stepReceivers = setOf("steps")

    @Test
    fun `implicit and explicit this calls in script classify as SCRIPT_THIS`() {
        assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("this.sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("node { sh('ls') }", "sh"))
    }

    @Test
    fun `dynamic steps receiver classifies as DYNAMIC_RECEIVER even inside a class`() {
        assertEquals(ScriptCallDispatch.DYNAMIC_RECEIVER, classify("steps.sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.DYNAMIC_RECEIVER, classify("def run(steps) { steps.sh('ls') }", "sh"))
        assertEquals(
            ScriptCallDispatch.DYNAMIC_RECEIVER,
            classify("class Helper { def steps\n void run() { steps.sh('ls') } }", "sh"),
        )
        assertEquals(
            ScriptCallDispatch.DYNAMIC_RECEIVER,
            classify("class Helper { groovy.lang.Script steps\n void run() { steps.sh('ls') } }", "sh"),
        )
    }

    @Test
    fun `typed or concretely initialized steps receiver classifies as OTHER`() {
        assertEquals(ScriptCallDispatch.OTHER, classify("String steps = 'x'\nsteps.sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("def steps = new Object()\nsteps.sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("def steps = [:]\nsteps.sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("def steps = []\nsteps.sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("def steps = 'abc'\nsteps.sh('ls')", "sh"))
    }

    @Test
    fun `unrelated receivers and safe or spread dispatch classify as OTHER`() {
        assertEquals(ScriptCallDispatch.OTHER, classify("Thread.sleep(1000)", "sleep"))
        assertEquals(ScriptCallDispatch.OTHER, classify("logger.error('failed')", "error"))
        assertEquals(ScriptCallDispatch.OTHER, classify("myHelper.deploy()", "deploy"))
        assertEquals(ScriptCallDispatch.OTHER, classify("myClient.sh(returnStdout: true)", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("this?.sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("steps?.sh('ls')", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("items*.sh('ls')", "sh"))
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("class Sub extends groovy.lang.Script { def run() { super.sh('ls') } }", "sh"),
        )
    }

    @Test
    fun `implicit this inside non-script class or static script method classifies as OTHER`() {
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("class Helper { void run() { sh('ls') } }", "sh"),
        )
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("static void helper() { sh('ls') }", "sh"),
        )
    }

    @Test
    fun `script members and lexical declarations shadow implicit this calls`() {
        assertEquals(ScriptCallDispatch.OTHER, classify("def deploy() {}\ndeploy()", "deploy"))
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("@groovy.transform.Field def sh = { Map m -> }\nsh(script: 'ls')", "sh"),
        )
        assertEquals(ScriptCallDispatch.OTHER, classify("def sh = { Map m -> }\nsh(script: 'ls')", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("def f = { sh -> sh('ls') }", "sh"))
        assertEquals(ScriptCallDispatch.OTHER, classify("def run(sh) { sh('ls') }", "sh"))
    }

    @Test
    fun `unrelated scope locals do not shadow script calls`() {
        assertEquals(
            ScriptCallDispatch.SCRIPT_THIS,
            classify("def unrelated() { def sh = 1 }\nsh('ls')", "sh"),
        )
        assertEquals(
            ScriptCallDispatch.SCRIPT_THIS,
            classify("def sh = 1\ndef helper() { sh('ls') }", "sh"),
        )
        assertEquals(
            ScriptCallDispatch.SCRIPT_THIS,
            classify("def build = build(job: 'x', wait: false)", "build"),
        )
        assertEquals(
            ScriptCallDispatch.SCRIPT_THIS,
            classify("sh('a')\ndef sh = 1", "sh"),
        )
        assertEquals(
            ScriptCallDispatch.SCRIPT_THIS,
            classify("def sh = { Map args -> }\nthis.sh(script: 'ls')", "sh"),
        )
        assertEquals(
            ScriptCallDispatch.DYNAMIC_RECEIVER,
            classify("def steps = [:]\nsteps = this\nsteps.sh(script: 'ls')", "sh"),
        )
    }

    @Test
    fun `null astModel still enforces receiver ownership`() {
        val result = GroovyParserFacade().parse(ParseRequest(uri, "myClient.sh('ls')\nsteps.sh('ls')\nsh('ls')"))
        val calls = result.astModel.getAllNodes()
            .filterIsInstance<MethodCallExpression>()
            .sortedBy { it.lineNumber }
        assertEquals(ScriptCallDispatch.OTHER, classifyScriptCall(calls[0], null, uri, stepReceivers))
        assertEquals(ScriptCallDispatch.DYNAMIC_RECEIVER, classifyScriptCall(calls[1], null, uri, stepReceivers))
        assertEquals(ScriptCallDispatch.SCRIPT_THIS, classifyScriptCall(calls[2], null, uri, stepReceivers))
    }

    @Test
    fun `canonicalization phase classifies typed, concrete, and shadowed calls identically`() {
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("String steps = 'x'\nsteps.sh('ls')", "sh", Phases.CANONICALIZATION),
        )
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("def steps = new Object()\nsteps.sh('ls')", "sh", Phases.CANONICALIZATION),
        )
        assertEquals(
            ScriptCallDispatch.DYNAMIC_RECEIVER,
            classify("def steps = [:]\nsteps = this\nsteps.sh(script: 'ls')", "sh", Phases.CANONICALIZATION),
        )
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("def deploy() {}\ndeploy()", "deploy", Phases.CANONICALIZATION),
        )
        assertEquals(
            ScriptCallDispatch.SCRIPT_THIS,
            classify("def sh = 1\ndef helper() { sh('ls') }", "sh", Phases.CANONICALIZATION),
        )
        assertEquals(
            ScriptCallDispatch.SCRIPT_THIS,
            classify("def build = build(job: 'x', wait: false)", "build", Phases.CANONICALIZATION),
        )
    }

    private fun classify(code: String, methodName: String, compilePhase: Int = Phases.CONVERSION): ScriptCallDispatch {
        val result = GroovyParserFacade().parse(ParseRequest(uri, code, compilePhase = compilePhase))
        val call = result.astModel.getAllNodes()
            .filterIsInstance<MethodCallExpression>()
            .first { it.methodAsString == methodName }
        return classifyScriptCall(call, result.astModel, uri, stepReceivers)
    }
}
