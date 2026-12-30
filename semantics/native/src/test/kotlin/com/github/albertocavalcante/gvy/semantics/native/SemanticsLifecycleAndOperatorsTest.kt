// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import arrow.core.Either
import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.resolution.typesolvers.ReflectionTypeSolver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.TypeConstants
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class SemanticsLifecycleAndOperatorsTest {

    private fun parse(code: String) =
        checkNotNull(GroovyParserFacade().parse(ParseRequest(URI.create("file:///Sample.groovy"), code)).ast)

    @Test
    fun `resolveTypeResult succeeds after inject`() {
        val module = parse("def x = \"hello\"")
        val semantics = GroovySemantics(ReflectionTypeSolver())
        semantics.inject(module)

        val stmt = module.statementBlock.statements.single() as ExpressionStatement
        val result = semantics.resolveTypeResult(stmt.expression, module)
        assertTrue(result is Either.Right, "Expected Right after inject, got: $result")
        assertEquals(TypeConstants.STRING, result.getOrNull())
    }

    @Test
    fun `NativeCalculators resolves GStringExpression to GString`() {
        val module = parse("def name = 'world'\n\"hi \$name\"")
        val semantics = GroovySemantics(ReflectionTypeSolver())
        val gstring = (module.statementBlock.statements[1] as ExpressionStatement).expression as GStringExpression

        assertEquals(TypeConstants.GSTRING, semantics.resolveType(gstring, module))
    }

    @Test
    fun `DeclarationExpressionAdapter preserves explicit Object and handles uninitialized def`() {
        val module = parse("Object obj = 'text'\ndef unassigned\n")
        val semantics = GroovySemantics(ReflectionTypeSolver())
        val declObj = (module.statementBlock.statements[0] as ExpressionStatement).expression as DeclarationExpression
        val declDef = (module.statementBlock.statements[1] as ExpressionStatement).expression as DeclarationExpression

        val objType = semantics.resolveType(declObj, module)
        assertTrue(
            objType == TypeConstants.OBJECT || objType == SemanticType.Known("Object"),
            "Expected declared Object type rather than RHS String, got: $objType",
        )
        assertEquals(SemanticType.Dynamic(), semantics.resolveType(declDef, module))
    }

    @Test
    fun `ListExpressionCalculator does not misclassify TupleExpression as ArrayList`() {
        val module = parse("def x = 1")
        val semantics = GroovySemantics(ReflectionTypeSolver())
        val tuple = TupleExpression()

        val result = semantics.resolveTypeResult(tuple, module)
        assertTrue(result is Either.Left, "TupleExpression should not resolve as ArrayList, got: $result")
    }
}
