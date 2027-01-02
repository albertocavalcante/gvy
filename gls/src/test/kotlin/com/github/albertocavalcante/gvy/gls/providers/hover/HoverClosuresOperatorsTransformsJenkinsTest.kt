// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.config.ModeResolver
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.project.JenkinsCapabilities
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderProfile
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.JenkinsParameterHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.JenkinsStepHoverStrategy
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.jenkins.GlobalVariable
import com.github.albertocavalcante.gvy.jenkins.VarsGlobalVariableProvider
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.gvy.source.DocumentVersion
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverClosuresOperatorsTransformsJenkinsTest {
    @TempDir
    lateinit var workspace: Path

    // -------------------------------------------------------------------------
    // Pillar 1: Closures (@DelegatesTo, it, delegate, owner, thisObject)
    // -------------------------------------------------------------------------

    @Test
    fun `hovers closure, @DelegatesTo strategy, implicit it, delegate, owner, and untyped params`(): Unit =
        runBlocking {
            val source = """
                import groovy.lang.Closure
                import groovy.lang.DelegatesTo

                class Shape {
                    String name
                    double area() { 0d }
                }
                class ConfigSpec {
                    String host
                }
                class Svc {
                    List<Shape> shapes = []

                    void configure(@DelegatesTo(value = ConfigSpec, strategy = Closure.DELEGATE_ONLY) Closure body) {}

                    void run() {
                        shapes.each { it.area() }
                        shapes.each { shape -> shape.area() }
                        configure {
                            println delegate
                            println owner
                        }
                    }
                }
            """.trimIndent()

            val itHover = hoverMarkdown(source, "shapes.each { it.area() }", "it")
            assertContains(itHover, "Shape it")
            assertFalse("Object it" in itHover, itHover)

            val untypedParamHover = hoverMarkdown(source, "shape -> shape.area()", "shape")
            assertContains(untypedParamHover, "Shape shape")

            val closureHover = hoverMarkdown(source, "configure {", "{")
            assertContains(closureHover, "`ConfigSpec` (`DELEGATE_ONLY`)")
            assertContains(closureHover, "**Owner:** `Svc`")

            val delegateHover = hoverMarkdown(source, "println delegate", "delegate")
            assertContains(delegateHover, "ConfigSpec delegate")
            assertContains(delegateHover, "**Strategy:** `DELEGATE_ONLY`")

            val ownerHover = hoverMarkdown(source, "println owner", "owner")
            assertContains(ownerHover, "Svc owner")

            // Minor #10: hovering the closing `}` of a multiline closure must return null (not jump back to `{`).
            val closingLineIdx = source.lines().indexOfFirst { it.trim() == "}" && it.startsWith("        ") }
            assertTrue(closingLineIdx >= 0)
            val closingCol = source.lines()[closingLineIdx].indexOf('}')
            assertNull(hoverOrNull(source, Position(closingLineIdx, closingCol)))
        }

    @Test
    fun `infers SAM wildcards, UnaryOperator, and GDK eachWithIndex and inject closure params end to end`(): Unit =
        runBlocking {
            val source = """
                import java.util.stream.Stream

                class Order {}
                class Use {
                    void run(List<String> names, Stream<Order> stream, List<Order> orders) {
                        names.forEach { it.toUpperCase() }
                        stream.filter { it != null }
                        names.replaceAll { it.trim() }
                        orders.eachWithIndex { elem, idx -> println elem }
                        orders.inject(0) { acc, elem -> acc + 1 }
                    }
                }
            """.trimIndent()

            assertContains(hoverMarkdown(source, "names.forEach { it", "it"), "String it")
            assertContains(hoverMarkdown(source, "stream.filter { it", "it"), "Order it")
            assertContains(hoverMarkdown(source, "names.replaceAll { it", "it"), "String it")
            assertContains(hoverMarkdown(source, "elem, idx ->", "elem"), "Order elem")
            assertContains(hoverMarkdown(source, "elem, idx ->", "idx"), "Integer idx")
            assertContains(hoverMarkdown(source, "acc, elem ->", "elem"), "Order elem")
        }

    @Test
    fun `resolves overloaded binary and workspace @DelegatesTo methods alongside non-closure overloads`(): Unit =
        runBlocking {
            val source = """
                import groovy.lang.Closure
                import groovy.lang.DelegatesTo

                class Config { String url }
                class Builder {
                    void configure(String name) {}
                    void configure(@DelegatesTo(value = Config, strategy = Closure.DELEGATE_FIRST) Closure body) {}
                }
                class Use {
                    void run(Builder b) {
                        b.configure {
                            println delegate
                        }
                    }
                }
            """.trimIndent()

            val delegateHover = hoverMarkdown(source, "println delegate", "delegate")
            assertContains(delegateHover, "Config delegate")
            assertContains(delegateHover, "**Strategy:** `DELEGATE_FIRST`")
        }

    // -------------------------------------------------------------------------
    // Pillar 2: Operator-Dispatch Hover & Tight Ranges + Member UX Boundary
    // -------------------------------------------------------------------------

    @Test
    fun `hovers Groovy operators with tight ranges while preserving member hover on safe and spread access`(): Unit =
        runBlocking {
            val source = """
                class Money {
                    Money plus(Money other) { this }
                }
                class User {
                    String displayName
                }
                class Demo {
                    void run(Money a, Money b, List<String> items, User user, List<User> users, String text) {
                        def sum = a + b
                        def shifted = items << 'x'
                        def eq = a == b
                        def cmp = a <=> b
                        def elem = items[0]
                        items[0] = 'y'
                        def member = 'x' in items
                        def coerced = text as Integer
                        def safeProp = user?.displayName
                        def spreadProp = users*.displayName
                        def elvis = text ?: 'default'
                        def matcher = text =~ /\d+/
                        def fullMatch = text ==~ /\d+/
                        def inclusive = 1..5
                        def exclusive = 1..<5
                    }
                }
            """.trimIndent()

            suspend fun assertOpHover(lineMarker: String, op: String, expectedText: String) {
                val (pos, expectedRange) = locateToken(source, lineMarker, op)
                val result = hover(source, pos)
                val md = result.contents.right.value
                assertContains(md, expectedText, message = "Wrong card for '$op' in '$lineMarker':\n$md")
                assertEquals(expectedRange, result.range, "Range must tightly cover only '$op' in '$lineMarker'")
            }

            assertOpHover("a + b", "+", "Money plus(Money other)")
            assertOpHover("items << 'x'", "<<", "leftShift")
            assertOpHover("a == b", "==", "equals")
            assertOpHover("a <=> b", "<=>", "compareTo")
            assertOpHover("items[0]", "[", "getAt")
            assertOpHover("items[0] = 'y'", "[", "putAt")
            assertOpHover("'x' in items", "in", "isCase")
            assertOpHover("text as Integer", "as", "asType")
            assertOpHover("user?.displayName", "?.", "Safe navigation")
            assertOpHover("users*.displayName", "*.", "Spread-dot")
            assertOpHover("text ?: 'default'", "?:", "Elvis operator")
            assertOpHover("text =~ /", "=~", "Regex find")
            assertOpHover("text ==~ /", "==~", "Regex match")
            assertOpHover("1..5", "..", "Inclusive range")
            assertOpHover("1..<5", "..<", "Half-exclusive range")

            // Critical UX boundary: hovering the member name on `user?.displayName` and `users*.displayName`
            // MUST still hover `displayName`, never the `?.` or `*.` operator.
            val safeMemberHover = hoverMarkdown(source, "user?.displayName", "displayName")
            assertContains(safeMemberHover, "displayName")
            assertFalse("Safe navigation operator" in safeMemberHover, safeMemberHover)

            val spreadMemberHover = hoverMarkdown(source, "users*.displayName", "displayName")
            assertContains(spreadMemberHover, "displayName")
            assertFalse("Spread-dot operator" in spreadMemberHover, spreadMemberHover)
        }

    @Test
    fun `selects overloaded operator by RHS type and dispatches compareTo for Comparable equality`(): Unit =
        runBlocking {
            val source = """
                class Money {
                    Money plus(Money other) { this }
                    Money plus(int cents) { this }
                }
                class Use {
                    void run(Money m1, Money m2, BigDecimal a, BigDecimal b) {
                        def sumMoney = m1 + m2
                        def sumInt = m1 + 5
                        def eq = a == b
                    }
                }
            """.trimIndent()

            assertContains(hoverMarkdown(source, "m1 + m2", "+"), "Money plus(Money other)")
            assertContains(hoverMarkdown(source, "m1 + 5", "+"), "Money plus(int cents)")
            val decEq = hoverMarkdown(source, "a == b", "==")
            assertContains(decEq, "compareTo == 0")
        }

    // -------------------------------------------------------------------------
    // Pillar 3: Star-Import Usage Counts
    // -------------------------------------------------------------------------

    @Test
    fun `displays sorted star-import usage counts, unused cue, and static star usages`(): Unit = runBlocking {
        val source = """
            import java.util.*
            import java.nio.file.*
            import static java.lang.Math.*

            class Demo {
                void run() {
                    UUID id = UUID.randomUUID()
                    ArrayList<String> list = new ArrayList<>()
                    double value = abs(PI)
                }
            }
        """.trimIndent()

        val usedStar = hoverMarkdown(source, "import java.util.*", "*")
        assertContains(usedStar, "*Used in this file (2):* `ArrayList`, `UUID`")

        val unusedStar = hoverMarkdown(source, "import java.nio.file.*", "*")
        assertContains(unusedStar, "*Not used in this file*")

        val staticStar = hoverMarkdown(source, "import static java.lang.Math.*", "*")
        assertContains(staticStar, "*Used in this file (2):* `PI`, `abs`")
    }

    // -------------------------------------------------------------------------
    // Pillar 4: AST-Transform Generates & Annotation Meta-Info
    // -------------------------------------------------------------------------

    @Test
    fun `shows AST-transform Generates by exact FQN and Target, Retention, and member defaults`(): Unit = runBlocking {
        val source = """
            package com.acme

            import groovy.transform.ToString
            import groovy.util.logging.Log as GroovyLog
            import java.lang.annotation.ElementType
            import java.lang.annotation.Retention
            import java.lang.annotation.RetentionPolicy
            import java.lang.annotation.Target

            @Target([ElementType.TYPE, ElementType.METHOD])
            @Retention(RetentionPolicy.RUNTIME)
            @interface Log {
                String value() default 'custom'
                int retries() default 3
            }

            @Log
            class CustomAnnotated {}

            @GroovyLog
            @ToString
            class GroovyAnnotated {
                String name
            }
        """.trimIndent()

        val customDecl = hoverMarkdown(source, "@interface Log", "Log")
        assertContains(customDecl, "**Target:** `TYPE`, `METHOD`")
        assertContains(customDecl, "**Retention:** `RUNTIME`")
        assertContains(customDecl, "**Defaults:** `value = 'custom'`, `retries = 3`")
        assertFalse("**Generates:**" in customDecl, customDecl)

        val customUsage = hoverMarkdown(source, "@Log", "Log")
        assertContains(customUsage, "**Target:** `TYPE`, `METHOD`")
        assertContains(customUsage, "**Retention:** `RUNTIME`")
        assertFalse("**Generates:**" in customUsage, customUsage)

        val groovyLogUsage = hoverMarkdown(source, "@GroovyLog", "GroovyLog")
        assertContains(groovyLogUsage, "**Generates:**")
        assertContains(groovyLogUsage, "java.util.logging.Logger")
        assertContains(groovyLogUsage, "**Retention:** `SOURCE`")

        val toStringUsage = hoverMarkdown(source, "@ToString", "ToString")
        assertContains(toStringUsage, "**Generates:**")
        assertContains(toStringUsage, "toString()")
        assertContains(toStringUsage, "**Target:** `TYPE`")
    }

    // -------------------------------------------------------------------------
    // Pillar 5: Jenkins vars/*.groovy Real call(...) Signatures + Workspace env/params
    // -------------------------------------------------------------------------

    @Test
    fun `surfaces real vars call signatures with overloads alongside txt docs`(): Unit = runBlocking {
        val varsDir = Files.createDirectory(workspace.resolve("vars"))
        Files.writeString(
            varsDir.resolve("deployApp.groovy"),
            """
            void call(String env = 'staging') {
                echo env
            }

            void call(String env, boolean dryRun) {
                echo "${'$'}env ${'$'}dryRun"
            }
            """.trimIndent(),
        )
        Files.writeString(varsDir.resolve("deployApp.txt"), "<p>Deploys the service.</p>")

        val jenkinsfile = "node {\n    deployApp('prod', true)\n}"
        withJenkinsHover(jenkinsfile) { hoverAt ->
            val deployHover = hoverAt("deployApp('prod', true)", "deployApp").contents.right.value
            assertContains(deployHover, "void deployApp(String env, boolean dryRun)")
            assertContains(deployHover, "+1 overload")
            assertContains(deployHover, "void deployApp(String env = 'staging')")
            assertContains(deployHover, "Deploys the service.")
        }
    }

    @Test
    fun `selects vars call overload matching argument types for same-arity calls`(): Unit = runBlocking {
        val varsDir = Files.createDirectory(workspace.resolve("vars"))
        Files.writeString(
            varsDir.resolve("notifyBuild.groovy"),
            """
            void call(String message) {
                echo message
            }

            void call(Map config) {
                echo config.toString()
            }
            """.trimIndent(),
        )

        val jenkinsfile = "node {\n    notifyBuild([urgent: true])\n}"
        withJenkinsHover(jenkinsfile) { hoverAt ->
            val notifyHover = hoverAt("notifyBuild([urgent: true])", "notifyBuild").contents.right.value
            val codeBlock = notifyHover.substringAfter("```groovy\n").substringBefore("\n```")
            assertEquals("void notifyBuild(Map config)", codeBlock)
            assertContains(notifyHover, "+1 overload")
            assertContains(notifyHover, "void notifyBuild(String message)")
        }
    }

    @Test
    fun `surfaces scoped workspace env and params without leaking secrets`(): Unit = runBlocking {
        val jenkinsfile = """
            pipeline {
                environment {
                    APP_NAME = 'checkout'
                    API_TOKEN = credentials('api-token-id')
                }
                parameters {
                    string(name: 'DEPLOY_ENV', defaultValue: 'staging', description: 'Target cluster')
                    choice(name: 'REGION', choices: ['us-east', 'eu-west'], description: 'AWS region')
                    password(name: 'SECRET_KEY', defaultValue: 'DO_NOT_LEAK_ME', description: 'API secret')
                    credentials(name: 'DEPLOY_CRED', defaultValue: 'cred-id', description: 'Deploy credential')
                }
                stages {
                    stage('Deploy') {
                        environment {
                            APP_NAME = 'checkout-deploy'
                        }
                        steps {
                            echo env.APP_NAME
                            echo env['API_TOKEN']
                            echo params.DEPLOY_ENV
                            echo params['REGION']
                            echo params.SECRET_KEY
                            echo params.DEPLOY_CRED
                        }
                    }
                }
            }
        """.trimIndent()

        withJenkinsHover(jenkinsfile) { hoverAt ->
            val envAppMd = hoverAt("echo env.APP_NAME", "APP_NAME").contents.right.value
            assertContains(envAppMd, "String APP_NAME = 'checkout-deploy'")
            assertContains(envAppMd, "**Scope:** `stage('Deploy')`")

            val envToken = hoverAt("echo env['API_TOKEN']", "API_TOKEN").contents.right.value
            assertContains(envToken, "String API_TOKEN = credentials('api-token-id')")
            assertContains(envToken, "credentials binding")

            val paramEnv = hoverAt("echo params.DEPLOY_ENV", "DEPLOY_ENV").contents.right.value
            assertContains(paramEnv, "String DEPLOY_ENV = 'staging'")
            assertContains(paramEnv, "**Kind:** `string`")
            assertContains(paramEnv, "Target cluster")

            val paramRegion = hoverAt("echo params['REGION']", "REGION").contents.right.value
            assertContains(paramRegion, "String REGION = 'us-east'")
            assertContains(paramRegion, "**Choices:** `us-east`, `eu-west`")

            val paramSecret = hoverAt("echo params.SECRET_KEY", "SECRET_KEY").contents.right.value
            assertContains(paramSecret, "Secret SECRET_KEY")
            assertContains(paramSecret, "Masked password parameter")
            assertFalse("DO_NOT_LEAK_ME" in paramSecret, "Password default must NEVER leak:\n$paramSecret")

            val paramCred = hoverAt("echo params.DEPLOY_CRED", "DEPLOY_CRED").contents.right.value
            assertContains(paramCred, "Credentials DEPLOY_CRED")
            assertContains(paramCred, "Masked credentials parameter")
            assertFalse("cred-id" in paramCred, "Credentials default must not leak:\n$paramCred")
        }
    }

    private suspend fun withJenkinsHover(
        jenkinsfile: String,
        block: suspend (suspend (String, String) -> Hover) -> Unit,
    ) {
        val varsProvider = VarsGlobalVariableProvider(workspace)
        val capabilities = TestJenkinsCapabilities(varsProvider.getGlobalVariables())
        val modeResolver = ModeResolver.fromConfig(ServerConfiguration(groovyMode = GroovyMode.JENKINS), capabilities)
        val uri = workspace.resolve("Jenkinsfile").toUri()
        val documents = DocumentProvider().apply { put(uri, jenkinsfile, DocumentVersion.of(1)) }
        val compilation = GroovyCompilationService(documentProvider = documents)
        try {
            compilation.workspaceManager.initializeWorkspace(workspace)
            assertTrue(compilation.compile(uri, jenkinsfile).isSuccess)
            val contentGenerator = HoverContentGenerator(GroovySemantics(compilation.classpathService.getTypeLookup()))
            val strategies = listOf(
                JenkinsStepHoverStrategy(capabilities, modeResolver),
                JenkinsParameterHoverStrategy(capabilities, modeResolver),
            )
            val provider = HoverProvider(compilation, documents, contentGenerator, baseStrategies = strategies)
            block { lineMarker, token ->
                val (pos, _) = locateToken(jenkinsfile, lineMarker, token)
                assertNotNull(
                    provider.provideHover(uri.toString(), pos, HoverRenderProfile.STANDARD_MARKDOWN),
                    "Expected Jenkins hover for '$token' in '$lineMarker'",
                )
            }
        } finally {
            compilation.shutdown()
        }
    }

    private fun locateToken(source: String, lineMarker: String, token: String): Pair<Position, Range> {
        val lineIdx = source.lines().indexOfFirst { lineMarker in it }
        assertTrue(lineIdx >= 0, "Marker '$lineMarker' not found")
        val line = source.lines()[lineIdx]
        val markerStart = line.indexOf(lineMarker)
        val startCol = line.indexOf(token, markerStart)
        assertTrue(startCol >= 0, "Token '$token' not found in '$line' after '$lineMarker'")
        val range = Range(Position(lineIdx, startCol), Position(lineIdx, startCol + token.length))
        return Position(lineIdx, startCol) to range
    }

    private suspend fun hoverMarkdown(source: String, lineMarker: String, token: String): String {
        val (pos, _) = locateToken(source, lineMarker, token)
        return hover(source, pos).contents.right.value
    }

    private suspend fun hover(source: String, position: Position): Hover =
        assertNotNull(hoverOrNull(source, position), "Expected hover at $position")

    private suspend fun hoverOrNull(source: String, position: Position): Hover? {
        val uri = workspace.resolve("Sample.groovy").toUri()
        val documents = DocumentProvider().apply { put(uri, source, DocumentVersion.of(1)) }
        val compilation = GroovyCompilationService(documentProvider = documents)
        return try {
            compilation.workspaceManager.initializeWorkspace(workspace)
            assertTrue(compilation.compile(uri, source).isSuccess)
            HoverRequestHandler(compilation, documents).getHover(
                HoverParams(TextDocumentIdentifier(uri.toString()), position),
            )
        } finally {
            compilation.shutdown()
        }
    }

    private class TestJenkinsCapabilities(private val globals: List<GlobalVariable>) : JenkinsCapabilities {
        override fun isJenkinsFile(uri: URI): Boolean = true
        override fun isGdslFile(uri: URI): Boolean = false
        override fun getGlobalVariables(): List<GlobalVariable> = globals
        override fun getAllMetadata(uri: URI): MergedJenkinsMetadata? = null
        override fun getClasspathForFile(uri: URI, content: String, projectDependencies: List<Path>): List<Path>? = null
        override fun reloadGdsl() = Unit
        override suspend fun awaitInitialization() = Unit
    }
}
