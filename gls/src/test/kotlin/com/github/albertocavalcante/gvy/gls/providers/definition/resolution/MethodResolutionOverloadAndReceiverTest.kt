// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.groovyparser.ast.types.Position
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionResolver
import com.github.albertocavalcante.gvy.gls.services.ClasspathService
import com.github.albertocavalcante.gvy.gls.services.ReflectedMethod
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigator
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.SourceUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class MethodResolutionOverloadAndReceiverTest {

    @Test
    fun `resolves external JDK varargs methods String format Paths get and Arrays asList`(): Unit = runBlocking {
        assertRealJdkResolution(
            source = """
                String.format("%s %s", "a", "b")
            """.trimIndent(),
            methodName = "format",
            expectedClass = "java.lang.String",
        )
        assertRealJdkResolution(
            source = """
                String.format("%s %s %s", "a", "b", "c")
            """.trimIndent(),
            methodName = "format",
            expectedClass = "java.lang.String",
        )
        assertRealJdkResolution(
            source = """
                String.format("single")
            """.trimIndent(),
            methodName = "format",
            expectedClass = "java.lang.String",
        )
        assertRealJdkResolution(
            source = """
                import java.nio.file.Paths
                Paths.get("a", "b", "c")
            """.trimIndent(),
            methodName = "get",
            expectedClass = "java.nio.file.Paths",
        )
        assertRealJdkResolution(
            source = """
                import java.util.Arrays
                Arrays.asList(1, 2, 3)
            """.trimIndent(),
            methodName = "asList",
            expectedClass = "java.util.Arrays",
        )
    }

    @Test
    fun `resolves primitive receiver calls via wrapper memberOwner`(): Unit = runBlocking {
        assertRealJdkResolution(
            source = "1.compareTo(2)",
            methodName = "compareTo",
            expectedClass = "java.lang.Integer",
        )
        assertRealJdkResolution(
            source = "1L.compareTo(2L)",
            methodName = "compareTo",
            expectedClass = "java.lang.Long",
        )
        assertRealJdkResolution(
            source = "true.equals(false)",
            methodName = "equals",
            expectedClass = "java.lang.Boolean",
        )
    }

    @Test
    fun `rejects instance-only method on static call`(): Unit = runBlocking {
        val harness = MockHarness()
        harness.stubMethods(
            "java.lang.String",
            listOf(
                reflected(
                    name = "substring",
                    parameters = listOf("int", "int"),
                    declaringClass = "java.lang.String",
                    isStatic = false,
                ),
            ),
        )
        val call = staticCall("java.lang.String", "substring", argCount = 2)

        val result = harness.resolve(call)

        assertTrue(result.isLeft(), "Static call must not match an instance-only method")
    }

    @Test
    fun `selects static method over same-named instance method for static call`(): Unit = runBlocking {
        val harness = MockHarness()
        harness.stubMethods(
            "com.example.Dual",
            listOf(
                reflected("run", listOf("String"), "com.example.InstanceOwner", isStatic = false),
                reflected("run", listOf("String"), "com.example.StaticOwner", isStatic = true),
            ),
        )
        val call = staticCall("com.example.Dual", "run", argCount = 1)

        val result = harness.resolve(call)

        val binary = assertInstanceOf(DefinitionResolver.DefinitionResult.Binary::class.java, result.getOrNull())
        assertEquals("com.example.StaticOwner#run", binary.name)
    }

    @Test
    fun `prefers non-static method over static method for instance call`(): Unit = runBlocking {
        val harness = MockHarness()
        harness.stubMethods(
            "com.example.Dual",
            listOf(
                reflected("run", listOf("String"), "com.example.StaticOwner", isStatic = true),
                reflected("run", listOf("String"), "com.example.InstanceOwner", isStatic = false),
            ),
        )
        val call = instanceCall("com.example.Dual", "run", argCount = 1)

        val result = harness.resolve(call)

        val binary = assertInstanceOf(DefinitionResolver.DefinitionResult.Binary::class.java, result.getOrNull())
        assertEquals("com.example.InstanceOwner#run", binary.name)
    }

    @Test
    fun `prefers exact arity match over varargs candidate`(): Unit = runBlocking {
        val harness = MockHarness()
        harness.stubMethods(
            "com.example.Overloaded",
            listOf(
                reflected(
                    name = "log",
                    parameters = listOf("String", "Object[]"),
                    declaringClass = "com.example.VarargsOwner",
                    isStatic = true,
                    isVarArgs = true,
                ),
                reflected(
                    name = "log",
                    parameters = listOf("String", "Object", "Object"),
                    declaringClass = "com.example.ExactOwner",
                    isStatic = true,
                    isVarArgs = false,
                ),
            ),
        )
        val call = staticCall("com.example.Overloaded", "log", argCount = 3)

        val result = harness.resolve(call)

        val binary = assertInstanceOf(DefinitionResolver.DefinitionResult.Binary::class.java, result.getOrNull())
        assertEquals("com.example.ExactOwner#log", binary.name)
    }

    @Test
    fun `rejects varargs with too few args and non-varargs array with extra args`(): Unit = runBlocking {
        val harness = MockHarness()
        harness.stubMethods(
            "com.example.Util",
            listOf(
                reflected(
                    name = "format",
                    parameters = listOf("String", "Object[]"),
                    declaringClass = "com.example.Util",
                    isStatic = true,
                    isVarArgs = true,
                ),
                reflected(
                    name = "sort",
                    parameters = listOf("int[]"),
                    declaringClass = "com.example.Util",
                    isStatic = true,
                    isVarArgs = false,
                ),
            ),
        )

        val tooFew = harness.resolve(staticCall("com.example.Util", "format", argCount = 0))
        val nonVarArgs = harness.resolve(staticCall("com.example.Util", "sort", argCount = 3))

        assertTrue(tooFew.isLeft(), "Varargs method requiring 1 fixed arg must reject 0 args")
        assertTrue(nonVarArgs.isLeft(), "Non-varargs array method must reject 3 args")
    }

    private suspend fun assertRealJdkResolution(source: String, methodName: String, expectedClass: String) {
        val service = GroovyCompilationService()
        try {
            val uri = URI.create("file:///test/Sample.groovy")
            assertTrue(service.compile(uri, source).isSuccess, "Compilation should succeed for: $source")
            val call = checkNotNull(service.getAstModel(uri))
                .getAllNodes()
                .filterIsInstance<MethodCallExpression>()
                .first { it.methodAsString == methodName }
            val navigator = mockk<SourceNavigator>()
            coEvery { navigator.navigateToMethodSource(any(), any(), any()) } answers {
                val owner = secondArg<String>()
                SourceNavigator.SourceResult.SourceLocation(
                    uri = URI.create("file:///jdk/src/${owner.substringAfterLast('.')}.java"),
                    className = owner,
                    lineNumber = 42,
                )
            }
            val strategy = MethodResolutionStrategy(service, navigator)
            val context = ResolutionContext(call, uri, Position(0, 0), isMemberTypeUse = false)

            val result = strategy.resolve(context)

            val binary = assertInstanceOf(
                DefinitionResolver.DefinitionResult.Binary::class.java,
                result.getOrNull(),
                "Expected resolution for $source, got $result",
            )
            assertEquals("$expectedClass#$methodName", binary.name)
        } finally {
            service.shutdown()
        }
    }

    private class MockHarness {
        private val compilationService = mockk<GroovyCompilationService>()
        private val classpathService = mockk<ClasspathService>()
        private val sourceNavigator = mockk<SourceNavigator>()
        private val strategy: MethodResolutionStrategy

        init {
            every { compilationService.getAst(any()) } returns ModuleNode(null as SourceUnit?).apply {
                addClass(ClassHelper.makeWithoutCaching("p.Use"))
            }
            every { compilationService.classpathService } returns classpathService
            every { classpathService.getTypeLookup() } returns mockk()
            every { compilationService.getWorkspaceSymbolIndex() } returns null
            every { compilationService.findClasspathClass(any()) } answers {
                val owner = firstArg<String>().replace('.', '/')
                URI.create("jar:file:///lib.jar!/$owner.class")
            }
            coEvery { sourceNavigator.navigateToMethodSource(any(), any(), any()) } answers {
                val owner = secondArg<String>()
                SourceNavigator.SourceResult.SourceLocation(
                    uri = URI.create("file:///src/${owner.substringAfterLast('.')}.java"),
                    className = owner,
                    lineNumber = 10,
                )
            }
            strategy = MethodResolutionStrategy(compilationService, sourceNavigator)
        }

        fun stubMethods(owner: String, methods: List<ReflectedMethod>) {
            every { classpathService.getMethods(owner) } returns methods
        }

        suspend fun resolve(call: MethodCallExpression): ResolutionResult = strategy.resolve(
            ResolutionContext(call, URI.create("file:///Use.groovy"), Position(0, 0), isMemberTypeUse = false),
        )
    }

    private fun reflected(
        name: String,
        parameters: List<String>,
        declaringClass: String,
        isStatic: Boolean,
        isVarArgs: Boolean = false,
    ): ReflectedMethod = ReflectedMethod(
        name = name,
        returnType = "Object",
        parameters = parameters,
        parameterNames = parameters.indices.map { "arg$it" },
        isStatic = isStatic,
        isPublic = true,
        doc = "",
        declaringClass = declaringClass,
        isVarArgs = isVarArgs,
    )

    private fun staticCall(className: String, methodName: String, argCount: Int): MethodCallExpression =
        MethodCallExpression(
            ClassExpression(ClassHelper.makeWithoutCaching(className)),
            methodName,
            ArgumentListExpression((0 until argCount).map { ConstantExpression("a$it") }),
        ).apply {
            isImplicitThis = false
        }

    private fun instanceCall(className: String, methodName: String, argCount: Int): MethodCallExpression =
        MethodCallExpression(
            ConstructorCallExpression(
                ClassHelper.makeWithoutCaching(className),
                ArgumentListExpression.EMPTY_ARGUMENTS,
            ),
            methodName,
            ArgumentListExpression((0 until argCount).map { ConstantExpression("a$it") }),
        ).apply {
            isImplicitThis = false
        }
}
