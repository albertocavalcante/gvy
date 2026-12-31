// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.services.ClasspathService
import com.github.albertocavalcante.gvy.gls.services.GdkExtensionMethod
import com.github.albertocavalcante.gvy.gls.services.GroovyGdkProvider
import com.github.albertocavalcante.gvy.gls.services.QualifiedGdkMethod
import com.github.albertocavalcante.gvy.semantics.PrimitiveKind
import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.ClasspathTypeLookup
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.syntax.Token
import org.codehaus.groovy.syntax.Types
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class InferredArrayReceiverHoverTest {
    private val classpath = mockk<ClasspathService> {
        every { getMethods(any()) } returns emptyList()
        every { loadClass(any()) } returns null
    }
    private val gdk = mockk<GroovyGdkProvider> {
        every { getQualifiedMethodsForType(any()) } returns emptyList()
    }

    @Test
    fun `inferred source array retains inherited Object method target`() {
        val element = ClassNode("demo.Element", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val module = ModuleNode(SourceUnit.create("ArrayReceiver.groovy", "")).apply { addClass(element) }
        val resolver = resolverFor(SemanticType.Array(SemanticType.Known(element.name)))

        val metadata = assertNotNull(resolver.resolveMethodCall(call("hashCode"), module))

        assertEquals("java.lang.Object", metadata.declaringClass)
        assertContains(metadata.signature, "int hashCode()")
    }

    @Test
    fun `inferred primitive array retains its GDK receiver identity`() {
        val extension = GdkExtensionMethod("sum", "int", emptyList(), emptyList(), "ArrayGroovyMethods", "Array sum")
        every { gdk.getQualifiedMethodsForType(IntArray::class.java.name) } returns listOf(
            QualifiedGdkMethod(extension, emptyList()),
        )
        val module = ModuleNode(SourceUnit.create("PrimitiveArrayReceiver.groovy", ""))
        val resolver = resolverFor(SemanticType.Array(SemanticType.Primitive(PrimitiveKind.INT)))

        val metadata = assertNotNull(resolver.resolveMethodCall(call("sum"), module))

        assertEquals("ArrayGroovyMethods", metadata.declaringClass)
        assertEquals("int sum()", metadata.signature)
    }

    @Test
    fun `explicit Object locals preserve primitive and array initializer evidence`() {
        val local = VariableExpression("values", ClassHelper.OBJECT_TYPE)
        val initializer = VariableExpression("input")
        val declaration = DeclarationExpression(local, Token.newSymbol(Types.ASSIGN, 1, 15), initializer)
        val model = mockk<GroovyAstModel> {
            every { getAllNodes() } returns listOf(declaration)
            every { getParent(local) } returns declaration
        }
        val call = call("sum")
        (call.objectExpression as VariableExpression).accessedVariable = local
        val module = ModuleNode(SourceUnit.create("ExplicitObjectLocal.groovy", ""))
        val int = SemanticType.Primitive(PrimitiveKind.INT)

        assertEquals(Receiver.Resolved(QualifiedClassName("int")), resolverFor(int).receiverFor(call, module, model))
        val array = resolverFor(SemanticType.Array(int))
        assertEquals(Receiver.Resolved(QualifiedClassName("int[]")), array.receiverFor(call, module, model))
    }

    private fun resolverFor(type: SemanticType): MethodCallMetadataResolver {
        val semantic = spyk(GroovySemantics(ClasspathTypeLookup.jre())) {
            every { resolveType(any(), any()) } returns type
        }
        return MethodCallMetadataResolver(classpath, gdk, semantic)
    }

    private fun call(name: String): MethodCallExpression = MethodCallExpression(
        VariableExpression("values"),
        name,
        ArgumentListExpression.EMPTY_ARGUMENTS,
    ).apply { isImplicitThis = false }
}
