// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.api.DeclaredVarargs
import org.apache.groovy.parser.antlr4.AstBuilder
import org.apache.groovy.parser.antlr4.GroovyParser
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.control.SourceUnit
import org.junit.jupiter.api.Test
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A parsed file must not keep its parse tree and tokens alive through its parameters (#3133). */
class AnalysisParserPluginTest {
    @Test
    fun `the analysis builder leaves no parse state on any parameter`() {
        val parameters = parametersBuiltBy { source -> RecordingAnalysisBuilder(source) }

        assertEquals(EXPECTED_PARAMETERS, parameters.map { it.name }.toSet())
        parameters.forEach { parameter ->
            assertNull(parameter.getNodeMetaData<Any>("_PARAMETER_CONTEXT"), parameter.name)
            assertNull(parameter.getNodeMetaData<Any>("_PARAMETER_MODIFIER_MANAGER"), parameter.name)
        }
    }

    @Test
    fun `only a parameter written with an ellipsis is marked as varargs`() {
        val parameters = parametersBuiltBy { source -> RecordingAnalysisBuilder(source) }

        assertEquals(
            setOf("ctorRest", "methodRest", "closureRest"),
            parameters.filter { it.getNodeMetaData<Any>(DeclaredVarargs) != null }.map { it.name }.toSet(),
        )
    }

    @Test
    fun `the parse tree and tokens are collected while the module is still in use`() {
        val parsed = parse { source, onTree -> ObservedAnalysisBuilder(source, onTree) }

        assertTrue(parsed.tree.isCollected(), "the parse tree is still reachable from the module")
        assertTrue(parsed.token.isCollected(), "the tokens are still reachable from the module")
        Reference.reachabilityFence(parsed.module)
    }

    /** The control for the test above. When this fails, Groovy no longer needs [AnalysisParserPluginFactory]. */
    @Test
    fun `Groovy's own builder keeps the parse tree alive through the module`() {
        val parsed = parse { source, onTree -> ObservedStockBuilder(source, onTree) }

        repeat(GC_ATTEMPTS) { System.gc() }
        assertNotNull(parsed.tree.get())
        assertNotNull(parsed.token.get())
        Reference.reachabilityFence(parsed.module)
    }

    private fun parametersBuiltBy(builder: (SourceUnit) -> RecordingAnalysisBuilder): List<Parameter> {
        val recording = builder(sourceUnit())
        recording.buildAST()
        return recording.seen
    }

    /** Returns only weak references to the parse state, so nothing on the caller's stack holds it. */
    private fun parse(builder: (SourceUnit, (GroovyParser.CompilationUnitContext) -> Unit) -> AstBuilder): Parsed {
        var tree: WeakReference<Any>? = null
        var token: WeakReference<Any>? = null
        val module = builder(sourceUnit()) { root ->
            tree = WeakReference(root)
            token = WeakReference(root.start)
        }.buildAST()
        return Parsed(module, assertNotNull(tree), assertNotNull(token))
    }

    private fun sourceUnit(): SourceUnit = SourceUnit.create("Script.groovy", SOURCE)

    private fun WeakReference<Any>.isCollected(): Boolean {
        repeat(GC_ATTEMPTS) {
            if (get() == null) return true
            System.gc()
            Thread.sleep(GC_PAUSE_MS)
        }
        return get() == null
    }

    private class Parsed(val module: ModuleNode, val tree: WeakReference<Any>, val token: WeakReference<Any>)

    private class RecordingAnalysisBuilder(source: SourceUnit) : AnalysisAstBuilder(source, true, false) {
        val seen = mutableListOf<Parameter>()

        override fun visitFormalParameter(ctx: GroovyParser.FormalParameterContext): Parameter =
            super.visitFormalParameter(ctx).also(seen::add)
    }

    private class ObservedAnalysisBuilder(
        source: SourceUnit,
        private val onTree: (GroovyParser.CompilationUnitContext) -> Unit,
    ) : AnalysisAstBuilder(source, true, false) {
        override fun visitCompilationUnit(ctx: GroovyParser.CompilationUnitContext): ModuleNode {
            onTree(ctx)
            return super.visitCompilationUnit(ctx)
        }
    }

    private class ObservedStockBuilder(
        source: SourceUnit,
        private val onTree: (GroovyParser.CompilationUnitContext) -> Unit,
    ) : AstBuilder(source, true, false) {
        override fun visitCompilationUnit(ctx: GroovyParser.CompilationUnitContext): ModuleNode {
            onTree(ctx)
            return super.visitCompilationUnit(ctx)
        }
    }

    private companion object {
        const val GC_ATTEMPTS = 20
        const val GC_PAUSE_MS = 10L

        /** Parameters in every place source can declare them, annotation members and default values included. */
        val SOURCE = """
            @interface Guard { Class value() }

            record Point(int recordX, int recordY) {}

            trait Named { String label(String traitArg) { traitArg } }

            class Sample {
                def handler = { String fieldArg -> fieldArg }

                { [1].each { int initArg -> initArg } }

                Sample(int ctorFirst, String... ctorRest) {}

                def run(String[] plainArray, String... methodRest) {
                    def first = { int closureFirst, Object... closureRest -> closureFirst }
                    def second = (int lambdaArg) -> lambdaArg
                    new Object() { def inner(int anonymousArg) { anonymousArg } }
                }

                @Guard({ int annotationArg -> annotationArg > 0 })
                def guarded(Closure withDefault = { int defaultArg -> defaultArg }) {}
            }

            def scriptMethod(int scriptArg) { scriptArg }
        """.trimIndent()

        val EXPECTED_PARAMETERS = setOf(
            "recordX", "recordY", "traitArg", "fieldArg", "initArg", "ctorFirst", "ctorRest", "plainArray",
            "methodRest", "closureFirst", "closureRest", "lambdaArg", "anonymousArg", "annotationArg",
            "withDefault", "defaultArg", "scriptArg",
        )
    }
}
