// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverClosuresOperatorsTransformsTest {

    private fun parse(source: String, name: String = "Sample.groovy"): ModuleNode {
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = URI.create("file:///$name"),
                content = source,
                compilePhase = Phases.CANONICALIZATION,
            ),
        )
        return assertNotNull(result.ast, "Failed to parse:\n$source")
    }

    private fun semantics(module: ModuleNode): GroovySemantics =
        GroovySemantics(ClasspathTypeLookup.NONE).also { it.inject(module) }

    // -------------------------------------------------------------------------
    // Pillar 1: Closures (@DelegatesTo, it, delegate, owner, thisObject)
    // -------------------------------------------------------------------------

    @Test
    fun `resolves @DelegatesTo class, strategy, owner, and delegate special variables`() {
        val source = """
            import groovy.lang.Closure
            import groovy.lang.DelegatesTo

            class ConfigSpec {
                String host
            }
            class App {
                void configure(@DelegatesTo(value = ConfigSpec, strategy = Closure.DELEGATE_ONLY) Closure body) {}

                void run() {
                    configure {
                        println delegate
                        println owner
                        println thisObject
                    }
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = ClosureHoverContext(module, semantics(module))
        val closures = mutableListOf<ClosureExpression>()
        val vars = mutableMapOf<String, VariableExpression>()
        module.classes.single { it.name == "App" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitClosureExpression(expression: ClosureExpression) {
                    closures += expression
                    super.visitClosureExpression(expression)
                }

                override fun visitVariableExpression(expression: VariableExpression) {
                    if (expression.name in setOf("delegate", "owner", "thisObject")) {
                        vars[expression.name] = expression
                    }
                    super.visitVariableExpression(expression)
                }
            },
        )

        val closure = closures.single()
        val info = analyzeClosure(closure, ctx)
        assertEquals("ConfigSpec", info.delegateType)
        assertEquals(ClosureDelegationStrategy.DELEGATE_ONLY, info.delegationStrategy)
        assertEquals("App", info.ownerType)
        assertEquals("App", info.thisObjectType)

        val delegateInfo = assertNotNull(analyzeClosureSpecialVariable(vars.getValue("delegate"), ctx))
        assertEquals(ClosureSpecialVariableKind.DELEGATE, delegateInfo.kind)
        assertEquals("ConfigSpec", delegateInfo.resolvedType)

        val ownerInfo = assertNotNull(analyzeClosureSpecialVariable(vars.getValue("owner"), ctx))
        assertEquals(ClosureSpecialVariableKind.OWNER, ownerInfo.kind)
        assertEquals("App", ownerInfo.resolvedType)

        val thisObjInfo = assertNotNull(analyzeClosureSpecialVariable(vars.getValue("thisObject"), ctx))
        assertEquals(ClosureSpecialVariableKind.THIS_OBJECT, thisObjInfo.kind)
        assertEquals("App", thisObjInfo.resolvedType)
    }

    @Test
    fun `infers implicit it element type for List, Map, and with receiver delegation`() {
        val source = """
            class Shape {
                double area() { 0d }
            }
            class Svc {
                List<Shape> shapes = []
                Map<String, Integer> scores = [:]

                void run(Shape s) {
                    shapes.each { it.area() }
                    scores.each { k, v -> println k + v }
                    s.with { it.area() }
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = ClosureHoverContext(module, semantics(module))
        val closures = mutableListOf<ClosureExpression>()
        val itVars = mutableListOf<VariableExpression>()
        module.classes.single { it.name == "Svc" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitClosureExpression(expression: ClosureExpression) {
                    closures += expression
                    super.visitClosureExpression(expression)
                }

                override fun visitVariableExpression(expression: VariableExpression) {
                    if (expression.name == "it") itVars += expression
                    super.visitVariableExpression(expression)
                }
            },
        )

        assertEquals(3, closures.size)
        assertEquals("Shape", analyzeClosure(closures[0], ctx).inferredItType)
        assertEquals(listOf("String", "Integer"), analyzeClosure(closures[1], ctx).inferredParamTypes)

        val withInfo = analyzeClosure(closures[2], ctx)
        assertEquals("Shape", withInfo.delegateType)
        assertEquals(ClosureDelegationStrategy.DELEGATE_FIRST, withInfo.delegationStrategy)
        assertEquals("Shape", withInfo.inferredItType)

        val eachIt = assertNotNull(analyzeClosureSpecialVariable(itVars[0], ctx))
        assertEquals("Shape", eachIt.resolvedType)
    }

    // -------------------------------------------------------------------------
    // Pillar 2: Operator-Dispatch Hover & Tight Ranges
    // -------------------------------------------------------------------------

    @Test
    fun `finds operator dispatch hits with tight ranges and does not hijack adjacent member names`() {
        val source = """
            class Money {
                Money plus(Money other) { this }
            }
            class Person {
                String name
            }
            class Demo {
                void run(Money a, Money b, List<String> items, Person p, List<Person> people, String raw) {
                    def sum = a + b
                    def shifted = items << 'x'
                    def eq = a == b
                    def cmp = a <=> b
                    def first = items[0]
                    items[0] = 'y'
                    def has = 'x' in items
                    def coerced = raw as Integer
                    def safe = p?.name
                    def spread = people*.name
                    def elvis = raw ?: 'fallback'
                    def finder = raw =~ /\d+/
                    def exact = raw ==~ /\d+/
                    def rng = 1..<10
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = OperatorHoverContext(module, semantics(module))

        fun hitAt(lineMarker: String, token: String): OperatorHoverHit {
            val lineIdx = source.lines().indexOfFirst { lineMarker in it }
            assertTrue(lineIdx >= 0, "Marker '$lineMarker' not found")
            val line = source.lines()[lineIdx]
            val col = line.indexOf(token, line.indexOf(lineMarker))
            assertTrue(col >= 0, "Token '$token' not found in '$line'")
            val offset = source.lines().take(lineIdx).sumOf { it.length + 1 } + col
            val hit = assertNotNull(
                findOperatorHoverAt(ctx, source, offset, lineIdx + 1),
                "Expected operator hit for '$token' in '$lineMarker'",
            )
            assertEquals(token, source.substring(hit.startOffset, hit.endOffset))
            return hit
        }

        assertContains(hitAt("a + b", "+").signature, "Money plus(Money other)")
        assertContains(hitAt("items << 'x'", "<<").dispatchNote.orEmpty(), "leftShift")
        assertContains(hitAt("a == b", "==").dispatchNote.orEmpty(), "equals")
        assertContains(hitAt("a <=> b", "<=>").dispatchNote.orEmpty(), "compareTo")
        assertContains(hitAt("items[0]", "[").dispatchNote.orEmpty(), "getAt")
        assertContains(hitAt("items[0] = 'y'", "[").dispatchNote.orEmpty(), "putAt")
        assertContains(hitAt("'x' in items", "in").dispatchNote.orEmpty(), "isCase")
        assertContains(hitAt("raw as Integer", "as").dispatchNote.orEmpty(), "asType")
        assertEquals("?.", hitAt("p?.name", "?.").operatorText)
        assertEquals("*.", hitAt("people*.name", "*.").operatorText)
        assertEquals("?:", hitAt("raw ?: 'fallback'", "?:").operatorText)
        assertEquals("=~", hitAt("raw =~ /", "=~").operatorText)
        assertEquals("==~", hitAt("raw ==~ /", "==~").operatorText)
        assertEquals("..<", hitAt("1..<10", "..<").operatorText)

        // Critical UX boundary: cursor on `name` in `p?.name` and `people*.name` MUST return null
        val safeLineIdx = source.lines().indexOfFirst { "p?.name" in it }
        val safeNameCol = source.lines()[safeLineIdx].indexOf("name", source.lines()[safeLineIdx].indexOf("p?.name"))
        val safeNameOffset = source.lines().take(safeLineIdx).sumOf { it.length + 1 } + safeNameCol
        assertNull(findOperatorHoverAt(ctx, source, safeNameOffset, safeLineIdx + 1))

        val spreadLineIdx = source.lines().indexOfFirst { "people*.name" in it }
        val spreadLine = source.lines()[spreadLineIdx]
        val spreadNameCol = spreadLine.indexOf("name", spreadLine.indexOf("people*.name"))
        val spreadNameOffset = source.lines().take(spreadLineIdx).sumOf { it.length + 1 } + spreadNameCol
        assertNull(findOperatorHoverAt(ctx, source, spreadNameOffset, spreadLineIdx + 1))
    }

    // -------------------------------------------------------------------------
    // Pillar 3: Star-Import Usage Counts
    // -------------------------------------------------------------------------

    @Test
    fun `counts unique sorted symbols for package and static star imports`() {
        val source = """
            import java.util.*
            import java.nio.file.*
            import static java.lang.Math.*

            class Demo {
                void run() {
                    UUID id = UUID.randomUUID()
                    ArrayList<String> list = new ArrayList<>()
                    double r = abs(PI) + cos(E)
                }
            }
        """.trimIndent()

        val module = parse(source)
        val utilStar = module.starImports.single { it.packageName == "java.util." }
        val nioStar = module.starImports.single { it.packageName == "java.nio.file." }
        val mathStaticStar = module.staticStarImports.values.single()

        assertEquals(listOf("ArrayList", "UUID"), analyzeStarImportUsage(utilStar, module, source)?.usedSymbols)
        assertEquals(emptyList(), analyzeStarImportUsage(nioStar, module, source)?.usedSymbols)
        assertEquals(
            listOf("E", "PI", "abs", "cos"),
            analyzeStarImportUsage(mathStaticStar, module, source)?.usedSymbols,
        )
    }

    // -------------------------------------------------------------------------
    // Pillar 4: AST-Transform Generates & Annotation Meta-Info
    // -------------------------------------------------------------------------

    @Test
    fun `extracts Generates by exact FQN and annotation Target, Retention, and member defaults`() {
        val source = """
            package com.acme

            import java.lang.annotation.ElementType
            import java.lang.annotation.Retention
            import java.lang.annotation.RetentionPolicy
            import java.lang.annotation.Target
            import groovy.util.logging.Slf4j as GroovySlf4j

            @Target([ElementType.TYPE, ElementType.METHOD])
            @Retention(RetentionPolicy.RUNTIME)
            @interface Slf4j {
                String value() default 'custom'
                int level() default 2
            }

            @Slf4j
            class UsesCustom {}

            @GroovySlf4j
            class UsesGroovy {}
        """.trimIndent()

        val module = parse(source)
        val customAnnDef = module.classes.single { it.name == "com.acme.Slf4j" }
        val customUsage = module.classes.single { it.name == "com.acme.UsesCustom" }.annotations.single()
        val groovyUsage = module.classes.single { it.name == "com.acme.UsesGroovy" }.annotations.single()

        val customDefMeta = analyzeAnnotationDefinition(customAnnDef)
        assertNull(customDefMeta.generates, "Custom com.acme.Slf4j must NOT match groovy.util.logging.Slf4j")
        assertEquals(listOf("TYPE", "METHOD"), customDefMeta.targets)
        assertEquals("RUNTIME", customDefMeta.retention)
        assertEquals(
            listOf(
                AnnotationMemberDefault("value", "String", "'custom'"),
                AnnotationMemberDefault("level", "int", "2"),
            ),
            customDefMeta.memberDefaults,
        )

        val customUsageMeta = analyzeAnnotationUsage(customUsage, moduleNode = module)
        assertNull(customUsageMeta.generates)
        assertEquals("RUNTIME", customUsageMeta.retention)

        val groovyUsageMeta = analyzeAnnotationUsage(groovyUsage, moduleNode = module)
        assertContains(assertNotNull(groovyUsageMeta.generates), "org.slf4j.Logger")
    }

    // -------------------------------------------------------------------------
    // Pillar 5B: Jenkins Workspace env/params Analysis
    // -------------------------------------------------------------------------

    @Test
    fun `resolves scoped Jenkins environment and parameters without leaking password defaults`() {
        val source = """
            pipeline {
                environment {
                    APP = 'checkout'
                    TOKEN = credentials('api-token-id')
                }
                parameters {
                    string(name: 'TARGET', defaultValue: 'staging', description: 'Deploy target')
                    choice(name: 'REGION', choices: ['us-east', 'eu-west'], description: 'AWS region')
                    password(name: 'API_SECRET', defaultValue: 'TOP_SECRET_VALUE', description: 'Secret key')
                }
                stages {
                    stage('Build') {
                        environment {
                            APP = 'checkout-build'
                        }
                        steps {
                            echo env.APP
                            echo env['TOKEN']
                            echo params.TARGET
                            echo params['API_SECRET']
                        }
                    }
                    stage('Test') {
                        steps {
                            echo env.APP
                        }
                    }
                }
            }
        """.trimIndent()

        val module = parse(source, "Jenkinsfile")
        val hits = mutableListOf<JenkinsWorkspaceSymbolHit>()
        module.statementBlock.visit(
            object : CodeVisitorSupport() {
                override fun visitPropertyExpression(expression: PropertyExpression) {
                    resolveJenkinsWorkspaceEnvOrParam(expression, module, source)?.let(hits::add)
                    super.visitPropertyExpression(expression)
                }

                override fun visitBinaryExpression(expression: BinaryExpression) {
                    resolveJenkinsWorkspaceEnvOrParam(expression, module, source)?.let(hits::add)
                    super.visitBinaryExpression(expression)
                }
            },
        )

        assertEquals(5, hits.size)
        val buildApp = hits[0] as JenkinsWorkspaceSymbolHit.Env
        assertEquals("'checkout-build'", buildApp.declaration.displayValue)
        assertEquals("stage('Build')", buildApp.declaration.scope)

        val tokenHit = hits[1] as JenkinsWorkspaceSymbolHit.Env
        assertTrue(tokenHit.declaration.isCredentials)
        assertEquals("credentials('api-token-id')", tokenHit.declaration.displayValue)

        val targetParam = hits[2] as JenkinsWorkspaceSymbolHit.Param
        assertEquals("String", targetParam.declaration.displayType)
        assertEquals("'staging'", targetParam.declaration.defaultValue)
        assertEquals("Deploy target", targetParam.declaration.description)

        val secretParam = hits[3] as JenkinsWorkspaceSymbolHit.Param
        assertTrue(secretParam.declaration.isSecret)
        assertNull(secretParam.declaration.defaultValue)
        assertFalse(secretParam.toString().contains("TOP_SECRET_VALUE"))

        val testApp = hits[4] as JenkinsWorkspaceSymbolHit.Env
        assertEquals("'checkout'", testApp.declaration.displayValue)
        assertEquals("pipeline", testApp.declaration.scope)
    }

    @Test
    fun `resolves Java SAM wildcards, UnaryOperator superinterface, and FromString generic options`() {
        val source = """
            import groovy.transform.stc.ClosureParams
            import groovy.transform.stc.FromString
            import java.util.stream.Stream

            class Order {}
            class Box<K, V> {
                void walk(@ClosureParams(value = FromString, options = ['java.util.Map.Entry<K, V>, int']) Closure c) {}
            }
            class Demo {
                void run(List<String> names, Stream<Order> stream, List<Order> orders, Box<String, Integer> box) {
                    names.forEach { it.toUpperCase() }
                    stream.filter { it != null }
                    names.replaceAll { it.trim() }
                    orders.eachWithIndex { elem, idx -> println elem }
                    orders.inject(0) { acc, elem -> acc + 1 }
                    box.walk { entry, i -> println entry }
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = ClosureHoverContext(module, semantics(module))
        val closures = mutableListOf<ClosureExpression>()
        module.classes.single { it.name == "Demo" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitClosureExpression(expression: ClosureExpression) {
                    closures += expression
                    super.visitClosureExpression(expression)
                }
            },
        )

        assertEquals(6, closures.size)
        assertEquals("String", analyzeClosure(closures[0], ctx).inferredItType)
        assertEquals("Order", analyzeClosure(closures[1], ctx).inferredItType)
        assertEquals("String", analyzeClosure(closures[2], ctx).inferredItType)
        assertEquals(listOf("Order", "int"), analyzeClosure(closures[3], ctx).inferredParamTypes)
        assertEquals(listOf("int", "Order"), analyzeClosure(closures[4], ctx).inferredParamTypes)
        assertEquals(listOf("Map.Entry<String, Integer>", "int"), analyzeClosure(closures[5], ctx).inferredParamTypes)
    }

    @Test
    fun `resolves inherited SAM interface with renamed type parameter`() {
        val source = """
            import java.util.function.Predicate

            class Order {}
            interface CustomPredicate<A> extends Predicate<A> {}
            class Repo<E> {
                void select(CustomPredicate<E> matcher) {}
            }
            class Demo {
                void run(Repo<Order> repo) {
                    repo.select { it != null }
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = ClosureHoverContext(module, semantics(module))
        val closures = mutableListOf<ClosureExpression>()
        module.classes.single { it.name == "Demo" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitClosureExpression(expression: ClosureExpression) {
                    closures += expression
                    super.visitClosureExpression(expression)
                }
            },
        )

        assertEquals("Order", analyzeClosure(closures.single(), ctx).inferredItType)
    }

    @Test
    fun `preserves resolved user class named Target in @DelegatesTo and respects custom with method`() {
        val source = """
            package com.example

            import groovy.lang.Closure
            import groovy.lang.DelegatesTo

            class Target { String label }
            class CustomHost {
                void configure(@DelegatesTo(value = Target, strategy = Closure.DELEGATE_FIRST) Closure body) {}
                void with(Closure body) {}

                void run() {
                    configure { println delegate }
                    with { println delegate }
                }
            }
        """.trimIndent()

        val module = parse(source)
        val ctx = ClosureHoverContext(module, semantics(module))
        val closures = mutableListOf<ClosureExpression>()
        module.classes.single { it.name == "com.example.CustomHost" }.methods.single { it.name == "run" }.code.visit(
            object : CodeVisitorSupport() {
                override fun visitClosureExpression(expression: ClosureExpression) {
                    closures += expression
                    super.visitClosureExpression(expression)
                }
            },
        )

        assertEquals(2, closures.size)
        val delegatesToTarget = analyzeClosure(closures[0], ctx)
        assertEquals("Target", delegatesToTarget.delegateType)
        assertEquals(ClosureDelegationStrategy.DELEGATE_FIRST, delegatesToTarget.delegationStrategy)

        val customWith = analyzeClosure(closures[1], ctx)
        assertEquals(ClosureDelegationStrategy.OWNER_FIRST, customWith.delegationStrategy)
        assertNull(customWith.delegatesToSource)
        assertNull(customWith.inferredItType, "Custom with(Closure) must not infer receiver type for `it`")
        assertTrue(customWith.inferredParamTypes.isEmpty(), "Custom with(Closure) must not use GDK fallback")
    }

    @Test
    fun `selects overloaded operator by RHS type, uses compareTo for Comparable ==, and handles a!in`() {
        val source = """
            class Money {
                Money plus(Money other) { this }
                Money plus(int cents) { this }
            }
            class NonComparable {}
            class Demo {
                void run(
                    Money m1, Money m2, BigDecimal d1, BigDecimal d2, NonComparable n1, NonComparable n2, List xs
                ) {
                    def addedMoney = m1 + m2
                    def addedInt = m1 + 5
                    def decEq = d1 == d2
                    def objEq = n1 == n2
                    def absent = m1!in xs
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

        assertContains(hitAt("m1 + m2", "+").signature, "Money plus(Money other)")
        assertContains(hitAt("m1 + 5", "+").signature, "Money plus(int cents)")

        val decEq = hitAt("d1 == d2", "==")
        assertContains(decEq.dispatchNote.orEmpty(), "compareTo == 0")
        assertContains(decEq.signature, "compareTo")

        val objEq = hitAt("n1 == n2", "==")
        assertContains(objEq.dispatchNote.orEmpty(), "equals")

        val notIn = hitAt("m1!in xs", "!in")
        assertContains(notIn.dispatchNote.orEmpty(), "isCase")
    }

    @Test
    fun `counts static star imports in annotations, skips local def shadowing, handles for-loop and array types`() {
        val source = """
            package com.demo

            import com.demo.*
            import java.util.*
            import static java.lang.Math.*
            import static java.lang.annotation.ElementType.*
            import java.lang.annotation.Target

            class Sibling {}

            @Target([TYPE, METHOD])
            @interface MyTag {}

            class Demo {
                void run(List<UUID> ids) {
                    Sibling s = new Sibling()
                    def PI = 3
                    for (UUID id : ids) {
                        println id
                    }
                    def arr = new ArrayList[2]
                }
            }
        """.trimIndent()

        val module = parse(source)
        val samePkgStar = module.starImports.single { it.packageName == "com.demo." }
        val utilStar = module.starImports.single { it.packageName == "java.util." }
        val mathStar = module.staticStarImports.values.single { it.className == "java.lang.Math" }
        val elemTypeStar = module.staticStarImports.values.single { it.className == "java.lang.annotation.ElementType" }

        assertEquals(emptyList(), analyzeStarImportUsage(samePkgStar, module, source)?.usedSymbols)
        assertEquals(listOf("ArrayList", "List", "UUID"), analyzeStarImportUsage(utilStar, module, source)?.usedSymbols)
        assertEquals(emptyList(), analyzeStarImportUsage(mathStar, module, source)?.usedSymbols)
        assertEquals(listOf("METHOD", "TYPE"), analyzeStarImportUsage(elemTypeStar, module, source)?.usedSymbols)
    }

    @Test
    fun `does not match shadowed local env variable against pipeline environment`() {
        val source = """
            pipeline {
                environment {
                    APP = 'pipeline-app'
                }
                stages {
                    stage('Build') {
                        steps {
                            script {
                                def env = [APP: 'local']
                                echo env.APP
                            }
                        }
                    }
                }
            }
        """.trimIndent()

        val module = parse(source, "Jenkinsfile")
        val hits = mutableListOf<JenkinsWorkspaceSymbolHit>()
        module.statementBlock.visit(
            object : CodeVisitorSupport() {
                override fun visitPropertyExpression(expression: PropertyExpression) {
                    resolveJenkinsWorkspaceEnvOrParam(expression, module, source)?.let(hits::add)
                    super.visitPropertyExpression(expression)
                }
            },
        )
        assertTrue(hits.isEmpty(), "Local `def env` must shadow pipeline environment: $hits")
    }
}
