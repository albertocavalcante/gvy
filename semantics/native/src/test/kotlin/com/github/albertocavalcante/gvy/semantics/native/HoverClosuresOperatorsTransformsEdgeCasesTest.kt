// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class HoverClosuresOperatorsTransformsEdgeCasesTest {

    private fun parse(
        source: String,
        name: String = "Sample.groovy",
        phase: Int = Phases.CANONICALIZATION,
    ): ModuleNode {
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = URI.create("file:///$name"),
                content = source,
                compilePhase = phase,
            ),
        )
        return assertNotNull(result.ast, "Failed to parse:\n$source")
    }

    private fun semantics(module: ModuleNode): GroovySemantics =
        GroovySemantics(ClasspathTypeLookup.NONE).also { it.inject(module) }

    private fun collectClosures(module: ModuleNode): List<ClosureExpression> {
        val found = mutableListOf<ClosureExpression>()
        val visitor = object : CodeVisitorSupport() {
            override fun visitClosureExpression(expression: ClosureExpression) {
                found += expression
                super.visitClosureExpression(expression)
            }
        }
        module.statementBlock?.visit(visitor)
        module.classes.forEach { cls ->
            cls.fields.forEach { it.initialExpression?.visit(visitor) }
            cls.methods.forEach { it.code?.visit(visitor) }
        }
        return found
    }

    @Test
    fun `terminates cleanly on cyclic class hierarchies across operators, closures, and Jenkinsfiles`() {
        val opAndClosureSource = """
            class A extends B {}
            class B extends A {}
            class Driver {
                void run(A a, B b) {
                    def sum = a + b
                    a.configure { it }
                }
            }
        """.trimIndent()
        val module = parse(opAndClosureSource)
        val classA = module.classes.single { it.name == "A" }
        val classB = module.classes.single { it.name == "B" }
        assertEquals("B", classA.superClass?.name)
        assertEquals("A", classB.superClass?.name)

        val opCtx = OperatorHoverContext(module, semantics(module))
        val plusLine = opAndClosureSource.lines().indexOfFirst { "a + b" in it }
        val plusCol = opAndClosureSource.lines()[plusLine].indexOf("+")
        val plusOffset = opAndClosureSource.lines().take(plusLine).sumOf { it.length + 1 } + plusCol
        val opHit = findOperatorHoverAt(opCtx, opAndClosureSource, plusOffset, plusLine + 1)
        assertNotNull(opHit)
        assertEquals("+", opHit.operatorText)

        val closures = collectClosures(module)
        val closureInfo = analyzeClosure(closures.single(), ClosureHoverContext(module, semantics(module)))
        assertEquals("Driver", closureInfo.ownerType)

        val jenkinsSource = """
            class CycleA extends CycleB {}
            class CycleB extends CycleA {}
            pipeline {
                environment {
                    APP = 'demo'
                }
                stages {
                    stage('Build') {
                        steps {
                            echo env.APP
                        }
                    }
                }
            }
        """.trimIndent()
        val jModule = parse(jenkinsSource, "Jenkinsfile")
        val props = mutableListOf<PropertyExpression>()
        jModule.statementBlock.visit(
            object : CodeVisitorSupport() {
                override fun visitPropertyExpression(expression: PropertyExpression) {
                    props += expression
                    super.visitPropertyExpression(expression)
                }
            },
        )
        val envProp = props.single { it.propertyAsString == "APP" }
        val envHit = resolveJenkinsWorkspaceEnvOrParam(envProp, jModule, jenkinsSource)
            as? JenkinsWorkspaceSymbolHit.Env
        assertEquals("'demo'", assertNotNull(envHit).declaration.displayValue)
    }

    @Test
    fun `resolves MapEntryOrKeyValue with index=true and SimpleType multi-option parameter lists`() {
        val source = """
            import groovy.transform.stc.ClosureParams
            import groovy.transform.stc.MapEntryOrKeyValue
            import groovy.transform.stc.SimpleType

            class Helpers {
                static <K, V> void walkMap(
                    String label,
                    Map<K, V> entries,
                    @ClosureParams(value = MapEntryOrKeyValue, options = ['argNum=1,index=true']) Closure body
                ) {}

                static void pair(
                    @ClosureParams(value = SimpleType, options = ['java.lang.String', 'java.lang.Integer'])
                    Closure body
                ) {}

                void run(Map<String, Long> counts) {
                    walkMap('x', counts) { entry, i -> }
                    walkMap('x', counts) { k, v, i -> }
                    pair { s, n -> }
                    counts.eachWithIndex { entry, i -> }
                    counts.eachWithIndex { k, v, i -> }
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = ClosureHoverContext(module, semantics(module))
        val closures = collectClosures(module)
        assertEquals(5, closures.size)

        assertEquals(listOf("Map.Entry<String, Long>", "int"), analyzeClosure(closures[0], ctx).inferredParamTypes)
        assertEquals(listOf("String", "Long", "int"), analyzeClosure(closures[1], ctx).inferredParamTypes)
        assertEquals(listOf("String", "Integer"), analyzeClosure(closures[2], ctx).inferredParamTypes)
        assertEquals(listOf("Map.Entry<String, Long>", "int"), analyzeClosure(closures[3], ctx).inferredParamTypes)
        assertEquals(listOf("String", "Long", "int"), analyzeClosure(closures[4], ctx).inferredParamTypes)
    }

    @Test
    fun `reports Class owner and thisObject in static methods while keeping Closure owner for nested closures`() {
        val source = """
            class Demo {
                static void run() {
                    def outer = {
                        println owner
                        def inner = { println owner }
                    }
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = ClosureHoverContext(module, semantics(module))
        val closures = collectClosures(module)
        assertEquals(2, closures.size)

        val outer = analyzeClosure(closures[0], ctx)
        assertEquals("Class<Demo>", outer.ownerType)
        assertEquals("Class<Demo>", outer.thisObjectType)
        assertEquals("Class<Demo>", outer.delegateType)

        val inner = analyzeClosure(closures[1], ctx)
        assertEquals("Closure", inner.ownerType)
        assertEquals("Class<Demo>", inner.thisObjectType)
    }

    @Test
    fun `rejects incompatible operator overloads and preserves slice return type on List subscript`() {
        val source = """
            class Money {
                Money plus(Money other) { this }
            }
            class Demo {
                void run(Money money, List<String> items) {
                    def bad = money + new Object()
                    def single = items[0]
                    def sliceRange = items[0..2]
                    def sliceList = items[[0, 2]]
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = OperatorHoverContext(module, semantics(module))

        fun hitAt(lineMarker: String, op: String): OperatorHoverHit {
            val lineIdx = source.lines().indexOfFirst { lineMarker in it }
            val col = source.lines()[lineIdx].indexOf(op, source.lines()[lineIdx].indexOf(lineMarker))
            val offset = source.lines().take(lineIdx).sumOf { it.length + 1 } + col
            return assertNotNull(findOperatorHoverAt(ctx, source, offset, lineIdx + 1))
        }

        val badPlus = hitAt("money + new Object()", "+")
        assertFalse(
            badPlus.signature.contains("plus(Money"),
            "Incompatible overload should not be selected: ${badPlus.signature}",
        )
        assertContains(badPlus.signature, "plus(Object)")

        assertEquals("String getAt(int)", hitAt("items[0]", "[").signature)
        assertContains(hitAt("items[0..2]", "[").signature, "List<String> getAt(")
        assertContains(hitAt("items[[0, 2]]", "[").signature, "List<String> getAt(")
    }

    @Test
    fun `counts package star-import symbols initialized in Groovy class properties`() {
        val source = """
            import java.util.concurrent.atomic.*

            class Demo {
                def counter = new AtomicInteger()
            }
        """.trimIndent()

        val module = parse(source)
        val star = module.starImports.single { it.packageName == "java.util.concurrent.atomic." }
        assertEquals(listOf("AtomicInteger"), analyzeStarImportUsage(star, module, source)?.usedSymbols)
    }

    @Test
    fun `ignores non-declarative helper environment blocks outside declarative pipeline`() {
        val source = """
            class Client {
                void environment(Closure body) {}
            }
            def helper(Client client) {
                client.environment {
                    APP = 'hijacked'
                }
            }
            pipeline {
                environment {
                    APP = 'pipeline-app'
                }
                stages {
                    stage('Build') {
                        steps {
                            echo env.APP
                        }
                    }
                }
            }
        """.trimIndent()

        val module = parse(source, "Jenkinsfile")
        val props = mutableListOf<PropertyExpression>()
        module.statementBlock.visit(
            object : CodeVisitorSupport() {
                override fun visitPropertyExpression(expression: PropertyExpression) {
                    props += expression
                    super.visitPropertyExpression(expression)
                }
            },
        )
        val appProp = props.single { it.propertyAsString == "APP" }
        val hit = resolveJenkinsWorkspaceEnvOrParam(appProp, module, source) as? JenkinsWorkspaceSymbolHit.Env
        assertEquals("'pipeline-app'", assertNotNull(hit).declaration.displayValue)
        assertEquals("pipeline", hit.declaration.scope)
    }

    @Test
    fun `omits copyWith by default on Immutable and RecordType, honors copyWith=true, and matches Builder FQN`() {
        val source = """
            import groovy.transform.Immutable
            import groovy.transform.RecordType
            import groovy.transform.builder.Builder

            @Immutable
            class PlainImm { String name }

            @Immutable(copyWith = true)
            class CopyImm { String name }

            @RecordType
            class PlainRec { String name }

            @Builder
            class Built { String name }
        """.trimIndent()

        val module = parse(source, phase = Phases.CONVERSION)
        fun annOf(className: String) = module.classes.single { it.name == className }.annotations.single()

        val plainImm = analyzeAnnotationUsage(annOf("PlainImm"), moduleNode = module)
        assertNotNull(plainImm.generates)
        assertFalse(plainImm.generates.contains("copyWith"), "Default @Immutable must not claim copyWith()")

        val copyImm = analyzeAnnotationUsage(annOf("CopyImm"), moduleNode = module)
        assertContains(assertNotNull(copyImm.generates), "copyWith()")

        val plainRec = analyzeAnnotationUsage(annOf("PlainRec"), moduleNode = module)
        assertNotNull(plainRec.generates)
        assertFalse(plainRec.generates.contains("copyWith"), "Default @RecordType must not claim copyWith()")

        val built = analyzeAnnotationUsage(annOf("Built"), moduleNode = module)
        assertEquals("groovy.transform.builder.Builder", built.fqn)
        assertContains(assertNotNull(built.generates), "builder()")
    }
}
