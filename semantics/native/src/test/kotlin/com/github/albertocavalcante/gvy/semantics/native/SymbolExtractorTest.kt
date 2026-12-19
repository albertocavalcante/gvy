// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.resolution.TypeSolver
import com.github.albertocavalcante.groovyparser.resolution.declarations.ResolvedTypeDeclaration
import com.github.albertocavalcante.groovyparser.resolution.model.SymbolReference
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.EmptyExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.syntax.Token
import org.codehaus.groovy.syntax.Types
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.net.URI

class SymbolExtractorTest {

    private val parser = GroovyParserFacade()

    private val stubSolver = object : TypeSolver {
        override var parent: TypeSolver? = null
        override fun tryToSolveType(name: String): SymbolReference<ResolvedTypeDeclaration> = SymbolReference.unsolved()
    }

    private fun parse(code: String): ModuleNode {
        val request = ParseRequest(
            URI.create("file:///Test.groovy"),
            code,
            compilePhase = Phases.CANONICALIZATION,
        )
        val result = parser.parse(request)
        check(result.isSuccessful) { "Parse failed: ${result.diagnostics}" }
        return checkNotNull(result.ast)
    }

    @Test
    fun `extractVariableSymbols without semantics handles untyped and typed tuple destructuring`() {
        val module = parse(
            """
            import java.util.Date

            class Sample {
                def work(def pair) {
                    def (a, b) = [1, 2]
                    def (Date d, String s) = pair
                }
            }
            """.trimIndent(),
        )
        val method = module.classes.first().methods.first { it.name == "work" }

        val symbols = SymbolExtractor.extractVariableSymbols(method)
        val locals = symbols.filter { it.kind == VariableKind.LOCAL_VARIABLE }

        assertEquals(listOf("a", "b", "d", "s"), locals.map { it.name })
        assertEquals("java.lang.Object", locals[0].type)
        assertEquals("java.lang.Object", locals[1].type)
        assertEquals("Date", locals[2].type)
        assertEquals("String", locals[3].type)
    }

    @Test
    fun `extractVariableSymbols with semantics handles untyped and typed tuple destructuring`() {
        val module = parse(
            """
            import java.util.Date

            class Sample {
                def work(def pair) {
                    def (a, b) = [1, "hello"]
                    def (Date d, int count) = pair
                }
            }
            """.trimIndent(),
        )
        val method = module.classes.first().methods.first { it.name == "work" }
        val semantics = GroovySemantics(stubSolver)

        val symbols = SymbolExtractor.extractVariableSymbols(method, semantics, module)
        val locals = symbols.filter { it.kind == VariableKind.LOCAL_VARIABLE }

        assertEquals(listOf("a", "b", "d", "count"), locals.map { it.name })
        assertEquals("int", locals[0].type)
        assertEquals("java.lang.String", locals[1].type)
        assertEquals("Date", locals[2].type)
        assertEquals("int", locals[3].type)
    }

    @Test
    fun `extractVariableSymbols without semantics handles empty and nested tuple declarations`() {
        val assign = Token.newSymbol(Types.ASSIGN, 1, 1)
        val emptySlotDecl = DeclarationExpression(
            TupleExpression(EmptyExpression.INSTANCE),
            assign,
            ConstantExpression(null),
        )
        val clearedTuple = TupleExpression(EmptyExpression.INSTANCE)
        val emptyDecl = DeclarationExpression(clearedTuple, assign, ConstantExpression(null))
        clearedTuple.expressions.clear()
        val nestedDecl = DeclarationExpression(
            TupleExpression(
                VariableExpression("first", ClassHelper.STRING_TYPE),
                EmptyExpression.INSTANCE,
                TupleExpression(VariableExpression("nested", ClassHelper.int_TYPE)),
            ),
            assign,
            ConstantExpression(null),
        )
        val block = BlockStatement(
            listOf(
                ExpressionStatement(emptySlotDecl),
                ExpressionStatement(emptyDecl),
                ExpressionStatement(nestedDecl),
            ),
            null,
        )
        val method = MethodNode(
            "synthetic",
            Modifier.PUBLIC,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            emptyArray(),
            block,
        )

        val locals = SymbolExtractor.extractVariableSymbols(method)

        assertEquals(listOf("first", "nested"), locals.map { it.name })
        assertEquals(listOf("String", "int"), locals.map { it.type })
    }
}
