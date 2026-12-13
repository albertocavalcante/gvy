// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.EmptyStatement
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ReceiverTest {
    private fun call(target: Expression, implicit: Boolean = false) =
        MethodCallExpression(target, "read", ArgumentListExpression.EMPTY_ARGUMENTS).apply {
            isImplicitThis = implicit
        }

    @Test
    fun `only scalar primitive instances use a wrapper for method lookup`() {
        val int = QualifiedClassName("int")
        val array = QualifiedClassName("int[]")

        assertEquals(QualifiedClassName("java.lang.Integer"), Receiver.Resolved(int).memberOwner)
        assertEquals(array, Receiver.Resolved(array).memberOwner)
        assertEquals(int, Receiver.Resolved(int, isStatic = true).memberOwner)
    }

    @Test
    fun `a field initializer carries its own static context`() {
        val owner = ClassHelper.makeWithoutCaching("p.Use")
        val type = QualifiedClassName("p.Use")
        val field = owner.addField("value", Modifier.STATIC, ClassHelper.OBJECT_TYPE, null)
        val implicit = call(VariableExpression.THIS_EXPRESSION, implicit = true)
        val explicit = call(VariableExpression.THIS_EXPRESSION)

        assertEquals(Receiver.ImplicitThis(type, isStatic = true), receiverOf(implicit, { field }) { error("infer") })
        assertEquals(Receiver.Resolved(type, isStatic = true), receiverOf(explicit, { field }) { error("infer") })
    }

    @Test
    fun `static dispatch follows the enclosing method for both forms of this`() {
        val owner = ClassHelper.makeWithoutCaching("p.Use")
        val method = owner.addMethod(
            "go",
            Modifier.STATIC,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            emptyArray(),
            EmptyStatement.INSTANCE,
        )
        val type = QualifiedClassName("p.Use")
        fun resolve(implicit: Boolean) = receiverOf(call(VariableExpression.THIS_EXPRESSION, implicit), { method }) {
            error("unexpected inference")
        }

        assertEquals(Receiver.Resolved(type, isStatic = true), resolve(false))
        assertEquals(Receiver.ImplicitThis(type, isStatic = true), resolve(true))
    }

    @Test
    fun `explicit this and super bypass closure delegation`() {
        val base = ClassHelper.makeWithoutCaching("p.Base")
        val owner = ClassHelper.makeWithoutCaching("p.Use").apply { superClass = base }
        val closure = ClosureExpression(null, EmptyStatement.INSTANCE)
        fun resolve(target: VariableExpression) =
            receiverOf(call(target), { if (it === closure) owner else closure }) { error("unexpected inference") }

        assertEquals(Receiver.Resolved(QualifiedClassName("p.Use")), resolve(VariableExpression.THIS_EXPRESSION))
        assertEquals(Receiver.Resolved(QualifiedClassName("p.Base")), resolve(VariableExpression.SUPER_EXPRESSION))
    }

    @Test
    fun `a script method can identify its owner without a tracked class parent`() {
        val owner = ClassHelper.makeWithoutCaching("ScriptOnly")
        val method = owner.addMethod(
            "run",
            0,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            emptyArray(),
            EmptyStatement.INSTANCE,
        )
        val call = call(VariableExpression.THIS_EXPRESSION, implicit = true)
        val receiver = receiverOf(call, { if (it === call) method else null }) { error("unexpected inference") }
        assertEquals(Receiver.ImplicitThis(QualifiedClassName("ScriptOnly")), receiver)
    }

    @Test
    fun `spread calls cannot navigate to a method on the collection`() {
        val call = call(VariableExpression("items")).apply { isSpreadSafe = true }
        val receiver = receiverOf(call, { null }) { SemanticType.Known("java.util.ArrayList") }
        assertIs<Receiver.Unknown>(receiver)
    }

    @Test
    fun `static calls need neither inference nor parents`() {
        val call = call(ClassExpression(ClassHelper.STRING_TYPE))
        val receiver = receiverOf(call, { error("unexpected parent") }) { error("unexpected inference") }
        assertEquals(Receiver.Resolved(QualifiedClassName("java.lang.String"), isStatic = true), receiver)
    }

    @Test
    fun `implicit dispatch stops at the nearest closure or class`() {
        val call = call(VariableExpression.THIS_EXPRESSION, implicit = true)
        val owner = ClassHelper.makeWithoutCaching("p.Use")
        val closure = ClosureExpression(null, EmptyStatement.INSTANCE)
        val direct = receiverOf(call, { owner }) { error("unexpected inference") }
        assertEquals(Receiver.ImplicitThis(QualifiedClassName("p.Use")), direct)
        val nested = receiverOf(call, { if (it === call) closure else owner }) { error("unexpected inference") }
        assertEquals(Receiver.OwnerOrDelegate, nested)
        assertIs<Receiver.Unknown>(receiverOf(call, { null }) { error("unexpected inference") })
        assertIs<Receiver.Unknown>(receiverOf(call, { it }) { error("unexpected inference") })
    }

    @Test
    fun `classpath lookup keeps the package and erases generic arguments`() {
        val type = SemanticType.Known("p.Box", listOf(SemanticType.Known("java.lang.String")))
        assertEquals(Receiver.Resolved(QualifiedClassName("p.Box")), infer(type))
        assertEquals(Receiver.Resolved(QualifiedClassName("p.Box[]")), infer(SemanticType.Array(type)))
        assertEquals(Receiver.Resolved(QualifiedClassName("int")), infer(TypeConstants.INT))
    }

    @Test
    fun `diagnostics and ambiguous types never become lookup names`() {
        assertEquals(Receiver.Unknown("missing"), infer(SemanticType.Unknown("missing")))
        assertEquals(
            Receiver.Unknown("unresolved variable: this"),
            infer(SemanticType.Dynamic("unresolved variable: this")),
        )
        assertIs<Receiver.Unknown>(infer(SemanticType.Dynamic()))
        assertIs<Receiver.Unknown>(infer(SemanticType.Null))
        assertIs<Receiver.Unknown>(infer(SemanticType.Array(SemanticType.Dynamic())))
        assertIs<Receiver.Unknown>(infer(SemanticType.Union(setOf(TypeConstants.INT, TypeConstants.LONG))))
    }

    @Test
    fun `receiver lookup stops beyond the JVM array dimension limit`() {
        var type: SemanticType = TypeConstants.INT
        repeat(255) { type = SemanticType.Array(type) }
        assertIs<Receiver.Resolved>(infer(type))
        assertIs<Receiver.Unknown>(infer(SemanticType.Array(type)))
    }

    private fun infer(type: SemanticType) =
        receiverOf(call(VariableExpression("box")), { error("unexpected parent") }) { type }
}
