// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.source.DocumentVersion
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HoverGroovyCoreEdgeCasesTest {
    @TempDir
    lateinit var workspace: Path

    // -------------------------------------------------------------------------
    // Gap 1: GDK self substitution (dynamic & @CompileStatic), varargs, EnumSet, bridge exclusion
    // -------------------------------------------------------------------------

    @Test
    fun `substitutes GDK self generics, varargs, bounded EnumSet, and excludes synthetic bridge overloads`(): Unit =
        runBlocking {
            val source = """
                import groovy.transform.CompileStatic
                import java.util.Arrays
                import java.util.EnumSet
                class Order {}
                enum Color { RED, BLUE }
                class DynamicUse {
                    void run(List<Order> orders, Color color) {
                        orders.findAll { it != null }
                        Arrays.asList('a', 'b')
                        EnumSet.of(color)
                        'a'.compareTo('b')
                    }
                }
                @CompileStatic
                class StaticUse {
                    void run(List<Order> orders) {
                        orders.findAll { it != null }
                    }
                }
            """.trimIndent()

            val dynamicGdk = hoverMarkdown(source, "orders.findAll", "findAll", occurrence = 0)
            assertContains(dynamicGdk, "Order", message = "Expected Order in dynamic GDK hover:\n$dynamicGdk")
            assertContains(dynamicGdk, "GDK")

            val staticGdk = hoverMarkdown(source, "orders.findAll", "findAll", occurrence = 1)
            assertContains(staticGdk, "Order", message = "Expected Order in @CompileStatic GDK hover:\n$staticGdk")

            val varargsCall = hoverMarkdown(source, "Arrays.asList", "asList")
            assertContains(varargsCall, "List<String>")

            val enumSetCall = hoverMarkdown(source, "EnumSet.of", "of")
            assertContains(enumSetCall, "EnumSet<Color>")

            val compareCall = hoverMarkdown(source, "'a'.compareTo('b')", "compareTo")
            assertFalse(
                "overload" in compareCall,
                "Synthetic bridge compareTo(Object) must not add overload tag:\n$compareCall",
            )
        }

    // -------------------------------------------------------------------------
    // Gap 2: Constant folding Groovy semantics on hover
    // -------------------------------------------------------------------------

    @Test
    fun `renders accurate BigDecimal, negative byte, char cast, and declines dynamic receiver folding`(): Unit =
        runBlocking {
            val source = """
                class ConstEdge {
                    static final Object unknown = null
                    static final BigDecimal SUM = 0.1 + 0.2
                    static final BigDecimal HALF = 1 / 2
                    static final byte MIN_B = -128
                    static final int CHAR_A = (int) 'A'
                    static final int X = 42
                    static final int UNSAFE = unknown.X
                }
            """.trimIndent()

            assertContains(hoverMarkdown(source, "BigDecimal SUM", "SUM"), "= 0.3")
            assertContains(hoverMarkdown(source, "BigDecimal HALF", "HALF"), "= 0.5")
            val negByte = hoverMarkdown(source, "byte MIN_B", "MIN_B")
            assertContains(negByte, "= -128")
            assertFalse("0x" in negByte, "Negative byte must not show 32-bit hex:\n$negByte")
            assertContains(hoverMarkdown(source, "int CHAR_A", "CHAR_A"), "= 65 (0x41)")
            val unsafe = hoverMarkdown(source, "int UNSAFE", "UNSAFE")
            assertFalse("= 42" in unsafe, "Dynamic receiver property must not fold to owner X:\n$unsafe")
        }

    // -------------------------------------------------------------------------
    // Gap 3: Trait classification, Closeable dedup, ordinary casts, custom withTraits
    // -------------------------------------------------------------------------

    @Test
    fun `does not misclassify custom Trait annotation, ordinary casts, or custom withTraits`(): Unit = runBlocking {
        val source = """
            package com.example
            @interface Trait {}
            @com.example.Trait
            class PlainAnnotated {}
            trait TraitA {}
            trait TraitB {}
            class Base {}
            class CustomHost {
                Object withTraits(Object... args) { this }
            }
            class Use {
                void run(Base base, CustomHost host) {
                    def plain = base as String
                    def custom = host.withTraits(TraitA)
                    def chained = (base as TraitA) as TraitB
                    println plain
                    println chained
                }
            }
        """.trimIndent()

        val plainAnnotated = hoverMarkdown(source, "class PlainAnnotated", "PlainAnnotated")
        assertContains(plainAnnotated, "class PlainAnnotated")
        assertFalse("trait PlainAnnotated" in plainAnnotated, plainAnnotated)

        val plainCast = hoverMarkdown(source, "def plain", "plain")
        assertFalse("Base as String" in plainCast, plainCast)

        val customWithTraits = hoverMarkdown(source, "host.withTraits", "withTraits")
        assertContains(customWithTraits, "Object withTraits")
        assertFalse("CustomHost as TraitA" in customWithTraits, customWithTraits)

        val chainedVar = hoverMarkdown(source, "println chained", "chained")
        assertContains(chainedVar, "Base as TraitA, TraitB")
    }

    // -------------------------------------------------------------------------
    // Gap 4: Wildcard & duplicate-underscore destructuring
    // -------------------------------------------------------------------------

    @Test
    fun `renders clean wildcard destructuring, duplicate underscore, and compact def (a, b) signature`(): Unit =
        runBlocking {
            val source = """
                import groovy.lang.Tuple2
                class Use {
                    void run(
                        Tuple2<String, ?> wildPair,
                        List<?> wildList
                    ) {
                        def (w0, w1) = wildPair
                        def (u0) = wildList
                        def (int explicitA, String explicitB) = wildPair
                        println w1
                    }
                }
            """.trimIndent()

            val w1Hover = hoverMarkdown(source, "def (w0, w1)", "w1")
            assertFalse("? w1" in w1Hover, "Wildcard must never produce invalid '? w1':\n$w1Hover")
            assertContains(w1Hover, "def w1")

            val u0Hover = hoverMarkdown(source, "def (u0)", "u0")
            assertFalse("? u0" in u0Hover, "Wildcard must never produce invalid '? u0':\n$u0Hover")

            val explicitType = hoverMarkdown(source, "int explicitA", "String")
            assertContains(explicitType, "class String")

            val dupSource = """
                import groovy.lang.Tuple4
                class Dup {
                    void run(Tuple4<String, Integer, Boolean, Double> t4) {
                        def (a, _, c, _) = t4
                    }
                }
            """.trimIndent()
            val dupLine = dupSource.lines().indexOfFirst { "def (a, _, c, _)" in it }
            val secondUnderscoreCol = dupSource.lines()[dupLine].lastIndexOf('_')
            val secondUnderscore = assertNotNull(
                hoverAt(dupSource, Position(dupLine, secondUnderscoreCol + 1), allowCompileDiagnostics = true),
            ).contents.right.value
            assertContains(secondUnderscore, "Double _")
            assertContains(secondUnderscore, "element 3")
        }

    // -------------------------------------------------------------------------
    // Gap 5: Private this() ctor, anonymous generic subclass, explicit Map ctor, setter-only map-ctor
    // -------------------------------------------------------------------------

    @Test
    fun `resolves private this ctor, anonymous generic ctor, setter map ctor, and explicit Map ctor`(): Unit =
        runBlocking {
            val source = """
                class Service {
                    private Service(int internalId) {}
                    Service() { this(42) }
                }
                class ExplicitMap {
                    String host
                    ExplicitMap(Map config) {}
                }
                class SetterBean {
                    private String v
                    static String IGNORED
                    void setTitle(String title) { v = title }
                }
                class Use {
                    void run() {
                        def anon = new ArrayList<String>(10) {}
                        def exp = new ExplicitMap(host: 'localhost')
                        def bean = new SetterBean(title: 'hi', IGNORED: 'x')
                    }
                }
            """.trimIndent()

            val thisCtor = hoverMarkdown(source, "this(42)", "this")
            assertContains(thisCtor, "Service(int internalId)")

            val anonCtor = hoverMarkdown(source, "new ArrayList<String>(10)", "ArrayList")
            assertContains(anonCtor, "anonymous class")

            val explicitMap = hoverMarkdown(source, "new ExplicitMap(host:", "ExplicitMap")
            assertFalse(
                "Map-style initialization via properties" in explicitMap,
                "Explicit Map constructor must not be described as property map-constructor:\n$explicitMap",
            )

            val setterBean = hoverMarkdown(source, "new SetterBean(title:", "SetterBean")
            assertContains(setterBean, "`title: String`")
            assertFalse("`IGNORED: String`" in setterBean, setterBean)
        }

    // -------------------------------------------------------------------------
    // Gap 6: void (never class void!), explicit Object, multi-catch, type annotations, CRLF
    // -------------------------------------------------------------------------

    @Test
    fun `never renders class void and handles explicit Object, multi-catch, type annotations, and CRLF`(): Unit =
        runBlocking {
            val source = (
                "package com.example.order\n" +
                    "import java.sql.SQLException\n" +
                    "@interface NotNull {}\n" +
                    "class Order {}\n" +
                    "class Demo {\n" +
                    "    com.example.order.Order order\n" +
                    "    void act(Object obj, List<@NotNull Order> items) {\n" +
                    "        if (obj instanceof Order) {}\n" +
                    "        try {\n" +
                    "        } catch (IOException | SQLException e) {\n" +
                    "        }\n" +
                    "    }\n" +
                    "}\n"
                ).replace("\n", "\r\n")

            val voidText = hoverOrNull(source, "void act", "void")?.contents?.right?.value.orEmpty()
            assertFalse("class void" in voidText, "void must NEVER render 'class void':\n$voidText")

            assertTightTypeHover(source, "void act(Object obj", "Object", "class Object")
            assertTightTypeHover(source, "List<@NotNull Order>", "Order", "class Order")
            assertTightTypeHover(source, "com.example.order.Order order", "Order", "class Order")
            assertTightTypeHover(source, "catch (IOException | SQLException", "IOException", "IOException")
            assertTightTypeHover(source, "catch (IOException | SQLException", "SQLException", "SQLException")

            val instanceofText = hoverOrNull(source, "obj instanceof Order", "instanceof")
                ?.contents?.right?.value.orEmpty()
            assertFalse(
                "class Order" in instanceofText,
                "Hovering instanceof keyword must not hijack to RHS class Order:\n$instanceofText",
            )
        }

    private suspend fun assertTightTypeHover(source: String, marker: String, token: String, expectedInCard: String) {
        val lines = source.split("\r\n").let { if (it.size > 1) it else source.lines() }
        val lineIdx = lines.indexOfFirst { marker in it }
        assertTrue(lineIdx >= 0, "Marker '$marker' not found")
        val line = lines[lineIdx]
        val startCol = line.indexOf(token)
        assertTrue(startCol >= 0, "Token '$token' not found in '$line'")
        val hover = assertNotNull(
            hoverAt(source, Position(lineIdx, startCol + 1)),
            "Expected hover for '$token' in '$marker'",
        )
        assertContains(hover.contents.right.value, expectedInCard)
        assertEquals(
            Range(Position(lineIdx, startCol), Position(lineIdx, startCol + token.length)),
            hover.range,
            "Expected tight range for '$token' in '$marker'",
        )
    }

    private suspend fun hoverMarkdown(source: String, lineMarker: String, token: String, occurrence: Int = 0): String {
        val hover = assertNotNull(
            hoverOrNull(source, lineMarker, token, occurrence),
            "Expected hover for '$token' in '$lineMarker'",
        )
        return hover.contents.right.value
    }

    private suspend fun hoverOrNull(source: String, lineMarker: String, token: String, occurrence: Int = 0): Hover? {
        val lines = source.split("\r\n").let { if (it.size > 1) it else source.lines() }
        var seen = 0
        val lineIdx = lines.indexOfFirst { line ->
            if (lineMarker in line) {
                if (seen == occurrence) {
                    true
                } else {
                    seen++
                    false
                }
            } else {
                false
            }
        }
        assertTrue(lineIdx >= 0, "Marker '$lineMarker' (occurrence $occurrence) not found")
        val line = lines[lineIdx]
        val col = line.indexOf(token, line.indexOf(lineMarker))
        assertTrue(col >= 0, "Token '$token' not found in '$line'")
        return hoverAt(source, Position(lineIdx, col + 1))
    }

    private suspend fun hoverAt(source: String, position: Position, allowCompileDiagnostics: Boolean = false): Hover? {
        val uri = workspace.resolve("EdgeCases.groovy").toUri()
        val documents = DocumentProvider().apply { put(uri, source, DocumentVersion.of(1)) }
        val compilation = GroovyCompilationService(documentProvider = documents)
        try {
            compilation.workspaceManager.initializeWorkspace(workspace)
            val compiled = compilation.compile(uri, source)
            if (!allowCompileDiagnostics) {
                assertTrue(compiled.isSuccess, "Expected clean compile: ${compiled.diagnostics}")
            }
            return HoverRequestHandler(compilation, documents).getHover(
                HoverParams(TextDocumentIdentifier(uri.toString()), position),
            )
        } finally {
            compilation.shutdown()
        }
    }
}
