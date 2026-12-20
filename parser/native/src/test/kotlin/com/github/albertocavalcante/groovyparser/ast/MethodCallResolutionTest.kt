// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class MethodCallResolutionTest {

    private val parserFacade = GroovyParserFacade()

    private fun parse(name: String, code: String, phase: Int = Phases.CANONICALIZATION): Pair<URI, ParseResult> {
        val uri = URI.create("file:///$name.groovy")
        return uri to parserFacade.parse(ParseRequest(uri, code, compilePhase = phase))
    }

    private fun ParseResult.declaredMethod(className: String, methodName: String): MethodNode {
        val module = assertNotNull(ast)
        return module.classes.single { it.nameWithoutPackage == className }
            .getDeclaredMethods(methodName)
            .single()
    }

    private fun ParseResult.callsNamed(uri: URI, methodName: String): List<MethodCallExpression> =
        astModel.getNodes(uri)
            .filterIsInstance<MethodCallExpression>()
            .filter { it.methodAsString == methodName }
            .sortedBy { it.lineNumber }

    @Test
    fun `resolveToDefinition resolves explicit this and implicit-this calls to the enclosing class`(): Unit = runTest {
        val code = """
            class A {
                void helper() {}
                void callA() {
                    this.helper()
                    helper()
                }
            }
            class B {
                void helper() {}
                void callB() {
                    this.helper()
                    helper()
                }
            }
        """.trimIndent()
        val (uri, parsed) = parse("MultiClassCalls", code)
        val helperA = parsed.declaredMethod("A", "helper")
        val helperB = parsed.declaredMethod("B", "helper")
        val calls = parsed.callsNamed(uri, "helper")
        assertEquals(4, calls.size)

        val resolved = calls.map { it.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false) }
        assertSame(helperA, resolved[0], "this.helper() in A.callA() should resolve to A.helper")
        assertSame(helperA, resolved[1], "helper() in A.callA() should resolve to A.helper")
        assertSame(helperB, resolved[2], "this.helper() in B.callB() should resolve to B.helper")
        assertSame(helperB, resolved[3], "helper() in B.callB() should resolve to B.helper")
    }

    @Test
    fun `resolveToDefinition resolves inherited self-calls to superclass or interface method`(): Unit = runTest {
        val code = """
            interface Contract {
                void runTask()
            }
            class Base {
                void helper() {}
            }
            class Child extends Base implements Contract {
                void callInherited() {
                    this.helper()
                    helper()
                    this.runTask()
                    runTask()
                }
            }
        """.trimIndent()
        val (uri, parsed) = parse("InheritedCalls", code)
        val baseHelper = parsed.declaredMethod("Base", "helper")
        val contractRunTask = parsed.declaredMethod("Contract", "runTask")
        val helperCalls = parsed.callsNamed(uri, "helper")
        val runTaskCalls = parsed.callsNamed(uri, "runTask")
        assertEquals(2, helperCalls.size)
        assertEquals(2, runTaskCalls.size)

        helperCalls.forEach { call ->
            assertSame(baseHelper, call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
        }
        runTaskCalls.forEach { call ->
            assertSame(contractRunTask, call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
        }
    }

    @Test
    fun `resolveToDefinition resolves overriding self-calls to subclass and super calls to superclass`(): Unit =
        runTest {
            val code = """
                class Base {
                    void helper() {}
                }
                class Child extends Base {
                    void helper() {}
                    void callChild() {
                        this.helper()
                        helper()
                        super.helper()
                    }
                }
            """.trimIndent()
            val (uri, parsed) = parse("OverrideCalls", code)
            val baseHelper = parsed.declaredMethod("Base", "helper")
            val childHelper = parsed.declaredMethod("Child", "helper")
            val calls = parsed.callsNamed(uri, "helper")
            assertEquals(3, calls.size)

            assertSame(childHelper, calls[0].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
            assertSame(childHelper, calls[1].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
            assertSame(baseHelper, calls[2].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
        }

    @Test
    fun `resolveToDefinition does not resolve self-call in unrelated class to another class method`(): Unit = runTest {
        val code = """
            class A {
                void helper() {}
            }
            class B {
                void callMissing() {
                    this.helper()
                    helper()
                }
            }
        """.trimIndent()
        val (uri, parsed) = parse("UnrelatedSelfCalls", code)
        val calls = parsed.callsNamed(uri, "helper")
        assertEquals(2, calls.size)

        calls.forEach { call ->
            val resolved = call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false) as? MethodNode
            assertNull(resolved, "Unrelated class self-call must not resolve to A.helper")
        }
    }

    @Test
    fun `resolveToDefinition resolves implicit-this call in inner class to overriding outer class method`(): Unit =
        runTest {
            val baseDecl = "class Base {\n    void helper() {}\n}"
            val outerDecl = """
                class Outer extends Base {
                    void helper() {}
                    class Inner {
                        void callOuter() {
                            helper()
                        }
                    }
                }
            """.trimIndent()

            for ((name, code) in listOf(
                "BaseFirst" to "$baseDecl\n$outerDecl",
                "OuterFirst" to "$outerDecl\n$baseDecl",
            )) {
                val (uri, parsed) = parse(name, code)
                val baseHelper = parsed.declaredMethod("Base", "helper")
                val outerHelper = parsed.declaredMethod("Outer", "helper")
                val call = parsed.callsNamed(uri, "helper").single()

                assertSame(
                    outerHelper,
                    call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
                    "helper() in Inner ($name) should resolve to Outer.helper rather than Base.helper",
                )
                assertSame(
                    outerHelper,
                    resolveMethodCall(call, listOf(baseHelper, outerHelper), parsed.astModel),
                    "resolveMethodCall ($name) should prefer Outer.helper over Base.helper regardless of order",
                )
            }
        }

    @Test
    fun `resolveToDefinition skips subclass overload with incompatible arity and resolves inherited method`(): Unit =
        runTest {
            val baseDecl = "class Base {\n    void helper() {}\n}"
            val childDecl = """
                class Child extends Base {
                    void helper(int x) {}
                    void callBoth() {
                        this.helper()
                        helper()
                        this.helper(1)
                        helper(1)
                    }
                }
            """.trimIndent()

            val variants = listOf("BaseFirst" to "$baseDecl\n$childDecl", "ChildFirst" to "$childDecl\n$baseDecl")
            for ((name, code) in variants) {
                val (uri, parsed) = parse("Arity$name", code)
                val baseHelper = parsed.declaredMethod("Base", "helper")
                val childHelper = parsed.declaredMethod("Child", "helper")
                val calls = parsed.callsNamed(uri, "helper")
                assertEquals(4, calls.size)

                assertSame(
                    baseHelper,
                    calls[0].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
                    "$name: this.helper() should resolve to Base.helper()",
                )
                assertSame(
                    baseHelper,
                    calls[1].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
                    "$name: helper() should resolve to Base.helper()",
                )
                assertSame(
                    childHelper,
                    calls[2].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
                    "$name: this.helper(1) should resolve to Child.helper(int)",
                )
                assertSame(
                    childHelper,
                    calls[3].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
                    "$name: helper(1) should resolve to Child.helper(int)",
                )
            }
        }

    @Test
    fun `resolveToDefinition handles default params, varargs, and named-argument calls`(): Unit = runTest {
        val code = """
            class Base {
                void defaulted() {}
                void varied(int x) {}
                void mapped() {}
            }
            class Child extends Base {
                void defaulted(int x = 1) {}
                void varied(String... xs) {}
                void mapped(Map opts) {}
                void run() {
                    this.defaulted()
                    this.varied(1)
                    this.mapped(a: 1)
                    this.mapped()
                }
            }
        """.trimIndent()
        val (uri, parsed) = parse("DefaultVarargNamed", code)
        val calls = parsed.astModel.getNodes(uri).filterIsInstance<MethodCallExpression>().sortedBy { it.lineNumber }
        assertEquals(4, calls.size)

        assertSame(
            parsed.declaredMethod("Child", "defaulted"),
            calls[0].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "default-valued parameter accepts 0 arguments",
        )
        assertSame(
            parsed.declaredMethod("Child", "varied"),
            calls[1].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "varargs parameter accepts 1 argument",
        )
        assertSame(
            parsed.declaredMethod("Child", "mapped"),
            calls[2].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "named-argument call passes a single Map argument",
        )
        assertSame(
            parsed.declaredMethod("Base", "mapped"),
            calls[3].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "zero-argument call skips Child.mapped(Map) and resolves to Base.mapped()",
        )
    }

    @Test
    fun `resolveToDefinition declines same-rank overload tie`(): Unit = runTest {
        val code = """
            class Ambiguous {
                void helper(String s) {}
                void helper(Integer i) {}
                void run(x) { this.helper(x) }
            }
        """.trimIndent()
        val (uri, parsed) = parse("SameRankTie", code)
        val call = parsed.callsNamed(uri, "helper").single()

        assertNull(
            call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "Same-rank overload tie must not arbitrarily pick one overload",
        )
    }

    @Test
    fun `resolveToDefinition ranks subinterface over superinterface regardless of candidate order`(): Unit = runTest {
        val parentDecl = "interface Parent {\n    void helper()\n}"
        val childDecl = "interface ChildContract extends Parent {\n    void helper()\n}"
        val implDecl = """
            abstract class Impl implements ChildContract {
                void call() {
                    this.helper()
                    helper()
                }
            }
        """.trimIndent()
        val variants = listOf(
            "ParentFirst" to "$parentDecl\n$childDecl\n$implDecl",
            "ChildFirst" to "$childDecl\n$parentDecl\n$implDecl",
        )

        for ((name, code) in variants) {
            val (uri, parsed) = parse("Subinterface$name", code)
            val parentHelper = parsed.declaredMethod("Parent", "helper")
            val childHelper = parsed.declaredMethod("ChildContract", "helper")
            val calls = parsed.callsNamed(uri, "helper")
            assertEquals(2, calls.size)

            calls.forEach { call ->
                assertSame(
                    childHelper,
                    call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
                    "$name: should resolve to ChildContract.helper",
                )
                assertSame(
                    childHelper,
                    resolveMethodCall(call, listOf(parentHelper, childHelper), parsed.astModel),
                    "$name: [parent, child] should pick ChildContract.helper",
                )
                assertSame(
                    childHelper,
                    resolveMethodCall(call, listOf(childHelper, parentHelper), parsed.astModel),
                    "$name: [child, parent] should pick ChildContract.helper",
                )
            }
        }
    }

    @Test
    fun `resolveToDefinition ranks inner class interface method ahead of outer class method`(): Unit = runTest {
        val contractDecl = "interface Contract {\n    void helper()\n}"
        val outerDecl = """
            class Outer {
                void helper() {}
                abstract class Inner implements Contract {
                    void call() { helper() }
                }
            }
        """.trimIndent()
        val variants = listOf(
            "OuterFirst" to "$outerDecl\n$contractDecl",
            "ContractFirst" to "$contractDecl\n$outerDecl",
        )

        for ((name, code) in variants) {
            val (uri, parsed) = parse("InnerInterface$name", code)
            val outerHelper = parsed.declaredMethod("Outer", "helper")
            val contractHelper = parsed.declaredMethod("Contract", "helper")
            val call = parsed.callsNamed(uri, "helper").single()

            assertSame(
                contractHelper,
                call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
                "$name: Inner's interface method must outrank Outer's method",
            )
            assertSame(
                contractHelper,
                resolveMethodCall(call, listOf(outerHelper, contractHelper), parsed.astModel),
                "$name: [outer, contract] must pick Contract.helper",
            )
        }
    }

    @Test
    fun `resolveToDefinition declines unresolved diamond interface tie`(): Unit = runTest {
        val code = """
            interface Left {
                void helper()
            }
            interface Right {
                void helper()
            }
            abstract class Impl implements Left, Right {
                void call() { this.helper() }
            }
        """.trimIndent()
        val (uri, parsed) = parse("DiamondTie", code)
        val call = parsed.callsNamed(uri, "helper").single()

        assertNull(
            call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "Unresolved diamond interface tie must return null",
        )
    }

    @Test
    fun `resolveToDefinition resolves trait method calls with and without parameters`(): Unit = runTest {
        val code = """
            trait T {
                String greet() { "hi" }
                String greet(String name) { "hi " + name }
                String callOwn() { greet() }
            }
            class C implements T {}
            def a = new C().greet()
            def b = new C().greet("world")
        """.trimIndent()
        val (uri, parsed) = parse("TraitMethods", code)
        val calls = parsed.callsNamed(uri, "greet")
        assertEquals(3, calls.size)

        val resolvedOwn = calls[0].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false)
            as? MethodNode
        val resolvedZero = calls[1].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false)
            as? MethodNode
        val resolvedOne = calls[2].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false)
            as? MethodNode
        assertNotNull(resolvedOwn, "self-call inside trait should resolve")
        assertNotNull(resolvedZero, "0-arg trait call should resolve")
        assertNotNull(resolvedOne, "1-arg trait call should resolve")
        assertEquals(2, resolvedOwn.lineNumber)
        assertEquals(2, resolvedZero.lineNumber)
        assertEquals(3, resolvedOne.lineNumber)

        val zeroCandidates = parsed.symbolTable.registry.findMethodDeclarations(uri, "greet")
            .filter { it.lineNumber == 2 }
        val traitDeclaration = zeroCandidates.single { it.declaringClass?.name?.endsWith("\$Trait\$Helper") == false }
        assertSame(traitDeclaration, resolveMethodCall(calls[1], zeroCandidates, parsed.astModel))
        assertSame(traitDeclaration, resolveMethodCall(calls[1], zeroCandidates.reversed(), parsed.astModel))
    }
}
