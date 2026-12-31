// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import groovy.lang.Script
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.NamedArgumentListExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test
    fun `inherited Object and Script methods only shadow matching overloads`() {
        for (phase in listOf(Phases.CONVERSION, Phases.CANONICALIZATION)) {
            assertEquals(ScriptCallDispatch.OTHER, classify("notify()", "notify", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("this.notify()", "notify", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("notify('a')", "notify", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("this.notify('a')", "notify", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("notify channel: 'c'", "notify", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("notify { echo 'hi' }", "notify", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("notify('a', *args)", "notify", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("notify(*args)", "notify", phase))

            assertEquals(ScriptCallDispatch.OTHER, classify("evaluate('a')", "evaluate", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("evaluate()", "evaluate", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("evaluate('a', 'b')", "evaluate", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("evaluate script: 'a'", "evaluate", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("evaluate { echo 'hi' }", "evaluate", phase))

            assertEquals(ScriptCallDispatch.OTHER, classify("print('a')", "print", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("print(a: 'b')", "print", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("print()", "print", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("print('a', 'b')", "print", phase))

            assertEquals(ScriptCallDispatch.OTHER, classify("printf('%s')", "printf", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("printf('%s %s', 'a', 'b')", "printf", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("printf()", "printf", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("printf(format: '%s')", "printf", phase))

            assertEquals(ScriptCallDispatch.OTHER, classify("wait()", "wait", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("wait(1000)", "wait", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("wait(1000, 1)", "wait", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("wait(timeout: 5)", "wait", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("wait('a', 'b', 'c')", "wait", phase))
        }
    }

    @Test
    fun `compiler-generated script main only shadows matching String array varargs calls`() {
        // Top-level implicit main(...) stays a MethodCallExpression in CONVERSION (CANONICALIZATION lowers
        // top-level implicit calls to StaticMethodCallExpression, while explicit this and closure calls remain
        // MethodCallExpressions in both phases).
        assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("main(k: 'v')", "main"))
        assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("main { echo 'hi' }", "main"))
        assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("main(*args) { echo 'hi' }", "main"))
        assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("main(*args, [k: 'v'])", "main"))
        // Groovy treats trailing String[] as varargs, so 0-arg, String, String[], and bare spread calls fit.
        assertEquals(ScriptCallDispatch.OTHER, classify("main()", "main"))
        assertEquals(ScriptCallDispatch.OTHER, classify("main('a')", "main"))
        assertEquals(ScriptCallDispatch.OTHER, classify("main('a', 'b')", "main"))
        assertEquals(ScriptCallDispatch.OTHER, classify("main(['a'] as String[])", "main"))
        assertEquals(ScriptCallDispatch.OTHER, classify("main(*args)", "main"))

        for (phase in listOf(Phases.CONVERSION, Phases.CANONICALIZATION)) {
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("this.main(k: 'v')", "main", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("node { main(k: 'v') }", "main", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("this.main { echo 'hi' }", "main", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("node { main { echo 'hi' } }", "main", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("this.main(*args) { echo 'hi' }", "main", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("node { main(*args, [k: 'v']) }", "main", phase))

            assertEquals(ScriptCallDispatch.OTHER, classify("this.main()", "main", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("node { main() }", "main", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("this.main('a')", "main", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("node { main('a') }", "main", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("this.main(['a'] as String[])", "main", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("node { main(*args) }", "main", phase))
        }
    }

    @Test
    fun `trailing arguments after spread expression are checked against overload parameters`() {
        for (phase in listOf(Phases.CONVERSION, Phases.CANONICALIZATION)) {
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("evaluate(*args) { echo 'hi' }", "evaluate", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("evaluate(*args, [a: 'b'])", "evaluate", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("evaluate(*args, a: 'b')", "evaluate", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("evaluate(*args)", "evaluate", phase))

            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("wait(*args) { echo 'hi' }", "wait", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("wait(*args, [timeout: 5])", "wait", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("wait(*args)", "wait", phase))

            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("run(*args) { echo 'hi' }", "run", phase))

            assertEquals(ScriptCallDispatch.OTHER, classify("printf(*args) { echo 'hi' }", "printf", phase))
            assertEquals(ScriptCallDispatch.OTHER, classify("printf(*args, [a: 'b'])", "printf", phase))
            assertEquals(ScriptCallDispatch.SCRIPT_THIS, classify("printf(*args, a: 'b')", "printf", phase))
        }
    }

    @Test
    fun `script-declared methods still shadow by name regardless of arity`() {
        assertEquals(ScriptCallDispatch.OTHER, classify("def notify() {}\nnotify('a')", "notify"))
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("def notify() {}\nnotify('a')", "notify", Phases.CANONICALIZATION),
        )
        assertEquals(ScriptCallDispatch.OTHER, classify("def evaluate() {}\nevaluate('a', 'b')", "evaluate"))
        assertEquals(ScriptCallDispatch.OTHER, classify("def main(String x) {}\nmain(k: 'v')", "main"))
        assertEquals(
            ScriptCallDispatch.OTHER,
            classify("def main(String x) {}\nmain(k: 'v')", "main", Phases.CANONICALIZATION),
        )
        assertEquals(ScriptCallDispatch.OTHER, classify("def main(String x) {}\nmain { echo 'hi' }", "main"))
    }

    @Test
    fun `inherited default parameters, varargs, and map parameters are matched accurately`() {
        val base = ClassNode("CustomBase", 1, ClassHelper.make(Script::class.java)).apply {
            addStubMethod(
                "greet",
                Parameter(ClassHelper.STRING_TYPE, "target"),
                Parameter(ClassHelper.STRING_TYPE, "prefix", ConstantExpression("hi")),
            )
            addStubMethod("configure", Parameter(ClassHelper.MAP_TYPE, "opts"))
            addStubMethod("joinAll", Parameter(ClassHelper.STRING_TYPE.makeArray(), "parts"))
        }
        val script = ClassNode("Jenkinsfile", 1, base).apply { isScript = true }
        val namedArg = NamedArgumentListExpression(
            listOf(MapEntryExpression(ConstantExpression("k"), ConstantExpression("v"))),
        )
        val a = ConstantExpression("a")
        val b = ConstantExpression("b")
        val c = ConstantExpression("c")

        assertFalse(script.declaresScriptMember("greet", callOf("greet")))
        assertTrue(script.declaresScriptMember("greet", callOf("greet", a)))
        assertTrue(script.declaresScriptMember("greet", callOf("greet", a, b)))
        assertFalse(script.declaresScriptMember("greet", callOf("greet", a, b, c)))
        assertFalse(script.declaresScriptMember("greet", callOf("greet", namedArg)))

        assertTrue(script.declaresScriptMember("configure", callOf("configure", namedArg)))
        assertFalse(script.declaresScriptMember("configure", callOf("configure")))

        assertTrue(script.declaresScriptMember("joinAll", callOf("joinAll")))
        assertTrue(script.declaresScriptMember("joinAll", callOf("joinAll", a)))
        assertTrue(script.declaresScriptMember("joinAll", callOf("joinAll", a, b)))
        assertFalse(script.declaresScriptMember("joinAll", callOf("joinAll", namedArg)))
    }

    @Test
    fun `spread arguments validate trailing and middle argument shapes for fixed and varargs overloads`() {
        val base = ClassNode("CustomBase", 1, ClassHelper.make(Script::class.java)).apply {
            addStubMethod(
                "withCallback",
                Parameter(ClassHelper.STRING_TYPE, "label"),
                Parameter(ClassHelper.CLOSURE_TYPE, "body"),
            )
            addStubMethod(
                "varargsWithCallback",
                Parameter(ClassHelper.CLOSURE_TYPE, "body"),
                Parameter(ClassHelper.STRING_TYPE.makeArray(), "parts"),
            )
            addStubMethod("joinAll", Parameter(ClassHelper.STRING_TYPE.makeArray(), "parts"))
        }
        val script = ClassNode("Jenkinsfile", 1, base).apply { isScript = true }
        val spread = SpreadExpression(VariableExpression("args"))
        val closure = ClosureExpression(Parameter.EMPTY_ARRAY, BlockStatement())
        val mapArg = NamedArgumentListExpression(
            listOf(MapEntryExpression(ConstantExpression("k"), ConstantExpression("v"))),
        )
        val strArg = ConstantExpression("x")

        assertTrue(script.declaresScriptMember("withCallback", callOf("withCallback", spread, closure)))
        assertFalse(script.declaresScriptMember("withCallback", callOf("withCallback", spread, closure, strArg)))
        assertTrue(script.declaresScriptMember("withCallback", callOf("withCallback", spread, closure, spread)))
        assertFalse(
            script.declaresScriptMember("withCallback", callOf("withCallback", spread, closure, strArg, spread)),
        )

        assertTrue(script.declaresScriptMember("varargsWithCallback", callOf("varargsWithCallback", spread, closure)))
        assertFalse(
            script.declaresScriptMember("varargsWithCallback", callOf("varargsWithCallback", strArg, spread, closure)),
        )
        assertFalse(
            script.declaresScriptMember("varargsWithCallback", callOf("varargsWithCallback", spread, closure, closure)),
        )

        assertTrue(script.declaresScriptMember("joinAll", callOf("joinAll", spread)))
        assertFalse(script.declaresScriptMember("joinAll", callOf("joinAll", spread, closure)))
        assertFalse(script.declaresScriptMember("joinAll", callOf("joinAll", spread, mapArg)))
    }

    private fun ClassNode.addStubMethod(name: String, vararg params: Parameter) {
        addMethod(name, 1, ClassHelper.OBJECT_TYPE, params, ClassNode.EMPTY_ARRAY, BlockStatement())
    }

    private fun callOf(name: String, vararg args: Expression): MethodCallExpression =
        MethodCallExpression(VariableExpression("this"), name, ArgumentListExpression(args.toList()))

    private fun classify(code: String, methodName: String, compilePhase: Int = Phases.CONVERSION): ScriptCallDispatch {
        val result = GroovyParserFacade().parse(ParseRequest(uri, code, compilePhase = compilePhase))
        val call = result.astModel.getAllNodes()
            .filterIsInstance<MethodCallExpression>()
            .first { it.methodAsString == methodName }
        return classifyScriptCall(call, result.astModel, uri, stepReceivers)
    }
}
