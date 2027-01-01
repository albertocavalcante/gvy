// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.displayArguments
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.displayCallOperator
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.displayConstructorArguments
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.displayReceiver
import com.github.albertocavalcante.gvy.semantics.native.ClasspathTypeLookup
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.NamedArgumentListExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** A call echoed in hover reads as Groovy source: a string argument keeps its quotes (#2645). */
class MethodCallDisplayFormatterTest {
    @Test
    fun `a string constant is quoted and other constants are not`() {
        assertEquals("'Rex'", ConstantExpression("Rex").displayArgument())
        assertEquals("''", ConstantExpression("").displayArgument())
        assertEquals("1", ConstantExpression(1).displayArgument())
        assertEquals("true", ConstantExpression(true).displayArgument())
        assertEquals("null", ConstantExpression(null).displayArgument())
    }

    @Test
    fun `a quote or backslash inside a string is escaped`() {
        assertEquals("""'it\'s'""", ConstantExpression("it's").displayArgument())
        assertEquals("""'a\\b'""", ConstantExpression("a\\b").displayArgument())
        assertEquals("""'one\ntwo'""", ConstantExpression("one\ntwo").displayArgument())
    }

    @Test
    fun `a GString is shown in double quotes`() {
        val gstring = GStringExpression(
            "n=\$count",
            listOf(ConstantExpression("n="), ConstantExpression("")),
            listOf(VariableExpression("count")),
        )

        assertEquals("\"n=\${count}\"", gstring.displayArgument())
    }

    @Test
    fun `call arguments, named arguments, map arguments and a literal receiver keep their quotes`() {
        val call = MethodCallExpression(
            ConstantExpression("abc"),
            "padLeft",
            ArgumentListExpression(ConstantExpression(5), ConstantExpression("!")),
        ).apply { isImplicitThis = false }
        val named = ConstructorCallExpression(
            ClassHelper.make("demo.Sq"),
            TupleExpression(NamedArgumentListExpression(listOf(entry("side", "two")))),
        )
        val mapArgument = MethodCallExpression(
            VariableExpression("this"),
            "configure",
            ArgumentListExpression(MapExpression(listOf(entry("mode", "fast"))), MapExpression()),
        )
        val positional = ConstructorCallExpression(
            ClassHelper.make("demo.Dog"),
            ArgumentListExpression(ConstantExpression("Rex")),
        )

        assertEquals("5, '!'", call.displayArguments())
        assertEquals("'abc'", call.displayReceiver())
        assertEquals("side: 'two'", displayConstructorArguments(named))
        assertEquals("'Rex'", displayConstructorArguments(positional))
        assertEquals("[mode: 'fast'], [:]", mapArgument.displayArguments())
    }

    @Test
    fun `parsed calls read as their source`() {
        val shown = argumentsOf(
            "log 'Rex', \"n=\${count} \\\"q\\\" \\\$5\", ['x', []], " +
                "[a: [], 'my key': '[]', (k): 1, (a + b): 2, 3: [:]]\n" +
                "configure(mode: 'fast', 2)\n" +
                "note '''one\ntwo'''\n",
        )

        assertEquals(
            listOf(
                // A method call's named arguments reach the formatter as a map.
                "'Rex', \"n=\${count} \\\"q\\\" \\\$5\", ['x', []], " +
                    "[a: [], 'my key': '[]', (k): 1, (a + b): 2, 3: [:]]",
                "[mode: 'fast'], 2",
                "'one\\ntwo'",
            ),
            shown,
        )
    }

    @Test
    fun `calls and member accesses nested in an argument read as their source`() {
        val shown = argumentsOf(
            "log(bar('x'), new Dog('Rex', 2), dog?.name, dogs*.name, dog.@name)\n" +
                "log(a.b('x').c(), names.collect { it }.size(), Dog.of('Rex'), this.helper(1))\n" +
                "log(dogs*.speak('!'), dog?.speak(), Dog, dog.owner.name)\n",
        )

        assertEquals(
            listOf(
                "bar('x'), new Dog('Rex', 2), dog?.name, dogs*.name, dog.@name",
                "a.b('x').c(), names.collect({ ... }).size(), Dog.of('Rex'), this.helper(1)",
                "dogs*.speak('!'), dog?.speak(), Dog, dog.owner.name",
            ),
            shown,
        )
    }

    @Test
    fun `shapes the compiler builds after resolution read as their source`() {
        val dog = ClassHelper.make("demo.Dog")
        val rex = ArgumentListExpression(ConstantExpression("Rex"))
        val listOfString = ClassHelper.make(ArrayList::class.java).plainNodeReference.apply {
            setGenericsTypes(arrayOf(GenericsType(ClassHelper.STRING_TYPE)))
        }
        val implicitProperty = PropertyExpression(VariableExpression("this"), "owner").apply { isImplicitThis = true }

        assertEquals("Dog.of('Rex')", StaticMethodCallExpression(dog, "of", rex).displayArgument())
        assertEquals("Dog", ClassExpression(dog).displayArgument())
        assertEquals("super('Rex')", ConstructorCallExpression(ClassNode.SUPER, rex).displayArgument())
        assertEquals("this('Rex')", ConstructorCallExpression(ClassNode.THIS, rex).displayArgument())
        assertEquals(
            "new ArrayList<String>()",
            ConstructorCallExpression(listOfString, ArgumentListExpression()).displayArgument(),
        )
        assertEquals("owner", implicitProperty.displayArgument(), "a property the compiler prefixed with this")
    }

    @Test
    fun `a member name that is not an identifier keeps its quotes`() {
        val shown = argumentsOf("log(dog.'my-prop', obj.'do-it'(1), dog.\"a b\", dog.plain, obj.\"\${name}\"(2))\n")

        assertEquals(listOf("dog.'my-prop', obj.'do-it'(1), dog.'a b', dog.plain, obj.\"\${name}\"(2)"), shown)
    }

    @Test
    fun `parsed spread-safe method call renders spread operator rather than safe navigation`() {
        val unit = CompilationUnit()
        val source = unit.addSource("Spread.groovy", "dogs*.speak('!')\n")
        unit.compile(Phases.CONVERSION)
        val stmt = source.ast.statementBlock.statements.single() as ExpressionStatement
        val call = stmt.expression as MethodCallExpression

        assertEquals("*.", call.displayCallOperator())
        val model = HoverContentGenerator(GroovySemantics(ClasspathTypeLookup.jre())).generateHoverModel(call)
        assertEquals("dogs*.speak('!')", model?.signature?.code)
    }

    /** The arguments of each top-level call statement in [script], as the parser builds them. */
    private fun argumentsOf(script: String): List<String> {
        val unit = CompilationUnit()
        val source = unit.addSource("Calls.groovy", script)
        unit.compile(Phases.CONVERSION)
        return source.ast.statementBlock.statements
            .map { ((it as ExpressionStatement).expression as MethodCallExpression).displayArguments() }
    }

    private fun entry(key: String, value: String) =
        MapEntryExpression(ConstantExpression(key), ConstantExpression(value))
}
