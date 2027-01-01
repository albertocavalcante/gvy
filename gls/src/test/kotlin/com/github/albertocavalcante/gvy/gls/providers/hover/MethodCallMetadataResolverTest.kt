// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.services.ClasspathService
import com.github.albertocavalcante.gvy.gls.services.GdkExtensionMethod
import com.github.albertocavalcante.gvy.gls.services.GroovyGdkProvider
import com.github.albertocavalcante.gvy.gls.services.QualifiedGdkMethod
import com.github.albertocavalcante.gvy.gls.services.ReflectedMethod
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.mockk.every
import io.mockk.mockk
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.SourceUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.lang.reflect.Modifier
import java.time.Duration

class MethodCallMetadataResolverTest {

    private fun mockCall(): MethodCallExpression = mockk {
        every { methodTarget } returns null
        every { getNodeMetaData<Any>("targetMethod") } returns null
        every { isSpreadSafe } returns false
        every { genericsTypes } returns null
    }

    private lateinit var classpathService: ClasspathService
    private lateinit var gdkProvider: GroovyGdkProvider
    private lateinit var semantics: GroovySemantics
    private lateinit var resolver: MethodCallMetadataResolver

    @BeforeEach
    fun setup() {
        classpathService = mockk {
            every { loadClass(any()) } returns null
        }
        gdkProvider = mockk {
            every { getQualifiedMethodsForType(any()) } answers {
                getMethodsForType(firstArg()).map { method ->
                    QualifiedGdkMethod(
                        method,
                        method.parameterTypes.map { type ->
                            when (type) {
                                "String" -> "java.lang.String"
                                "Object" -> "java.lang.Object"
                                else -> type
                            }
                        },
                    )
                }
            }
        }
        semantics = mockk()
        resolver = MethodCallMetadataResolver(classpathService, gdkProvider, semantics)
    }

    @Test
    fun `resolver is instantiated correctly`() {
        // Simple smoke test to verify the resolver can be instantiated
        assertNotNull(resolver)
    }

    @Test
    fun `resolveMethodCall returns null for null method name`() {
        val call = mockCall()
        every { call.methodAsString } returns null

        val result = resolver.resolveMethodCall(call, null)

        assertNull(result)
    }

    @Test
    fun `resolveMethodCall returns null for blank method name`() {
        val call = mockCall()
        every { call.methodAsString } returns ""

        val result = resolver.resolveMethodCall(call, null)

        assertNull(result)
    }

    @Test
    fun `resolveMethodCall returns null for implicit this calls`() {
        val call = mockCall()
        every { call.methodAsString } returns "someMethod"
        every { call.objectExpression } returns mockk()
        every { call.isImplicitThis } returns true

        val result = resolver.resolveMethodCall(call, null)

        assertNull(result)
    }

    @Test
    fun `resolves GDK method with correct metadata`() {
        // Setup: Create a mock method call for "hello".takeAfter("h")
        val call = mockCall()
        val receiver = VariableExpression("hello")
        val args = ArgumentListExpression(listOf(ConstantExpression("h")))

        every { call.methodAsString } returns "takeAfter"
        every { call.objectExpression } returns receiver
        every { call.isImplicitThis } returns false
        every { call.arguments } returns args

        val module = ModuleNode(SourceUnit.create("Test.groovy", ""))
        // Mock semantics to return String type
        every { semantics.resolveType(receiver, module) } returns SemanticType.Known("java.lang.String")

        // Mock GDK provider to return a GDK method
        val gdkMethod = GdkExtensionMethod(
            name = "takeAfter",
            parameterTypes = listOf("String"),
            parameterNames = listOf("prefix"),
            returnType = "String",
            originClass = "org.codehaus.groovy.runtime.StringGroovyMethods",
            doc = "Checks if string starts with prefix",
        )
        every { gdkProvider.getMethodsForType("java.lang.String") } returns listOf(gdkMethod)
        every { classpathService.getMethods(any()) } returns emptyList()

        val result = resolver.resolveMethodCall(call, module)

        assertNotNull(result)
        assertEquals("String takeAfter(String prefix)", result?.signature)
        assertEquals("org.codehaus.groovy.runtime.StringGroovyMethods", result?.declaringClass)
        assertEquals("String", result?.returnType)
        assertNull(result?.documentation)
    }

    @Test
    fun `resolves classpath method when GDK not found`() {
        // Setup: Create a mock method call
        val call = mockCall()
        val classExpr = ClassExpression(ClassHelper.make("demo.Factory"))
        val args = ArgumentListExpression(listOf(ConstantExpression(42)))

        every { call.methodAsString } returns "valueOf"
        every { call.objectExpression } returns classExpr
        every { call.isImplicitThis } returns false
        every { call.arguments } returns args

        // Mock GDK provider to return empty (no GDK method)
        every { gdkProvider.getMethodsForType("demo.Factory") } returns emptyList()

        // Mock classpath service to return a method
        val reflectedMethod = ReflectedMethod(
            name = "valueOf",
            parameters = listOf("int"),
            parameterNames = listOf("i"),
            returnType = "String",
            declaringClass = "demo.Factory",
            isStatic = true,
            isPublic = true,
            doc = "Returns the string representation",
        )
        every { classpathService.getMethods("demo.Factory") } returns listOf(reflectedMethod)

        val result = resolver.resolveMethodCall(call, null)

        assertNotNull(result)
        assertEquals("String valueOf(int i)", result?.signature)
        assertEquals("demo.Factory", result?.declaringClass)
    }

    @Test
    fun `matches method by argument count`() {
        // Setup: Create a mock method call with 2 arguments
        val call = mockCall()
        val receiver = VariableExpression("list")
        val args = ArgumentListExpression(listOf(ConstantExpression(0), ConstantExpression("item")))

        every { call.methodAsString } returns "putAt"
        every { call.objectExpression } returns receiver
        every { call.isImplicitThis } returns false
        every { call.arguments } returns args

        val module = ModuleNode(SourceUnit.create("Test.groovy", ""))
        // Mock semantics
        every { semantics.resolveType(receiver, module) } returns SemanticType.Known("java.util.List")

        // Mock GDK provider with overloaded methods
        val addMethod1 = GdkExtensionMethod(
            name = "putAt",
            parameterTypes = listOf("Object"),
            parameterNames = listOf("element"),
            returnType = "boolean",
            originClass = "DefaultGroovyMethods",
            doc = "Adds one element",
        )
        val addMethod2 = GdkExtensionMethod(
            name = "putAt",
            parameterTypes = listOf("int", "Object"),
            parameterNames = listOf("index", "element"),
            returnType = "void",
            originClass = "DefaultGroovyMethods",
            doc = "Adds element at index",
        )
        every { gdkProvider.getMethodsForType("java.util.List") } returns listOf(addMethod1, addMethod2)
        every { classpathService.getMethods(any()) } returns emptyList()

        val result = resolver.resolveMethodCall(call, module)

        // Should match the method with 2 parameters
        assertNotNull(result)
        assertEquals("void putAt(int index, Object element)", result?.signature)
        assertNull(result?.documentation)
    }

    @Test
    fun `returns null when method not found anywhere`() {
        // Setup: Create a mock method call
        val call = mockCall()
        val receiver = VariableExpression("obj")
        val args = ArgumentListExpression(emptyList())

        every { call.methodAsString } returns "unknownMethod"
        every { call.objectExpression } returns receiver
        every { call.isImplicitThis } returns false
        every { call.arguments } returns args

        val module = ModuleNode(SourceUnit.create("Test.groovy", ""))
        // Mock semantics
        every { semantics.resolveType(receiver, module) } returns SemanticType.Known("java.lang.Object")

        // Mock both providers to return empty
        every { gdkProvider.getMethodsForType("java.lang.Object") } returns emptyList()
        every { classpathService.getMethods("java.lang.Object") } returns emptyList()

        val result = resolver.resolveMethodCall(call, module)

        assertNull(result)
    }

    @Test
    fun `a call on a receiver with a cyclic superclass chain terminates`() {
        // `class A extends B {}; class B extends A {}` as Groovy leaves it after reporting "Cycle detected" (#2401)
        val a = ClassNode("demo.A", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        ClassNode("demo.B", Modifier.PUBLIC, a).also { a.superClass = it }
        val call = mockCall()
        every { call.methodAsString } returns "missing"
        every { call.objectExpression } returns VariableExpression("a", a)
        every { call.isImplicitThis } returns false
        every { call.arguments } returns ArgumentListExpression(emptyList())
        every { gdkProvider.getMethodsForType(any()) } returns emptyList()

        val result = assertTimeoutPreemptively(Duration.ofSeconds(TIMEOUT_SECONDS)) {
            resolver.resolveMethodCall(call, null)
        }

        assertNull(result)
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
