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

class HoverGroovyCoreSuperpowersTest {
    @TempDir
    lateinit var workspace: Path

    // -------------------------------------------------------------------------
    // Deliverable 1: Generic Substitution, +N overloads, Ambiguous/Dynamic Candidates
    // -------------------------------------------------------------------------

    @Test
    fun `substitutes receiver and method generics on workspace and JDK method calls`(): Unit = runBlocking {
        val source = """
            class Box<T> {
                T get(int index) { null }
                static <R> R wrap(R value) { value }
            }
            class ExtremelyLongDomainModelIdentifierName {}
            class Use {
                void run(Box<String> box, List<String> names, ExtremelyLongDomainModelIdentifierName huge) {
                    box.get(0)
                    names.get(0)
                    Box.wrap('ok')
                    Box.wrap(huge)
                }
            }
        """.trimIndent()

        assertContains(hoverMarkdown(source, "box.get(0)", "get"), "String get(int index)")
        assertContains(hoverMarkdown(source, "names.get(0)", "get"), "String get(int")
        assertContains(hoverMarkdown(source, "Box.wrap('ok')", "wrap"), "static String wrap(String value)")
        val capped = hoverMarkdown(source, "Box.wrap(huge)", "wrap")
        assertContains(capped, "static <R> R wrap(R value)")
    }

    @Test
    fun `surfaces +N overloads provenance tag and top candidates on ambiguous or dynamic calls`(): Unit = runBlocking {
        val source = """
            class Formatter {
                String render(String value) { value }
                String render(int value) { value.toString() }
                String render(String prefix, int value) { prefix + value }
            }
            class Use {
                void run(Formatter fmt, def unknown) {
                    fmt.render('hi')
                    fmt.render(unknown)
                }
            }
        """.trimIndent()

        val resolved = hoverMarkdown(source, "fmt.render('hi')", "render")
        assertContains(resolved, "Formatter · +2 overloads")
        assertContains(resolved, "String render(String value)")

        val dynamic = hoverMarkdown(source, "fmt.render(unknown)", "render")
        assertContains(dynamic, "dynamic")
        assertContains(dynamic, "**Candidates:**")
        assertContains(dynamic, "String render(String value)")
        assertContains(dynamic, "String render(int value)")
    }

    // -------------------------------------------------------------------------
    // Deliverable 2: static final Constant Evaluation
    // -------------------------------------------------------------------------

    @Test
    fun `evaluates static final constants on declarations and property references`(): Unit = runBlocking {
        val source = """
            class Flags {
                static final int SMALL = 5
                static final int MASK = 0xff
                static final int SHIFTED = 1 << 8
                static final String LABEL = 'v' + '1'
            }
            class Use {
                void run() {
                    println Flags.SMALL
                    println Flags.MASK
                    println Flags.SHIFTED
                    println Flags.LABEL
                    println Byte.MAX_VALUE
                }
            }
        """.trimIndent()

        assertContains(hoverMarkdown(source, "static final int SMALL", "SMALL"), "static final int SMALL = 5")
        assertContains(hoverMarkdown(source, "static final int MASK", "MASK"), "static final int MASK = 255 (0xff)")
        assertContains(
            hoverMarkdown(source, "static final int SHIFTED", "SHIFTED"),
            "static final int SHIFTED = 256 (0x100)",
        )
        assertContains(hoverMarkdown(source, "static final String LABEL", "LABEL"), "static final String LABEL = 'v1'")

        assertContains(hoverMarkdown(source, "Flags.SMALL", "SMALL"), "static final int SMALL = 5")
        assertContains(hoverMarkdown(source, "Flags.MASK", "MASK"), "static final int MASK = 255 (0xff)")
        assertContains(hoverMarkdown(source, "Flags.SHIFTED", "SHIFTED"), "static final int SHIFTED = 256 (0x100)")
        assertContains(hoverMarkdown(source, "Flags.LABEL", "LABEL"), "static final String LABEL = 'v1'")
        assertContains(hoverMarkdown(source, "Byte.MAX_VALUE", "MAX_VALUE"), "127 (0x7f)")
    }

    // -------------------------------------------------------------------------
    // Deliverable 3: Traits, Transitive Notable Interfaces, Composite Traits
    // -------------------------------------------------------------------------

    @Test
    fun `renders trait prefix, transitive notable interfaces, and composite trait coercions`(): Unit = runBlocking {
        val source = """
            trait Auditable { String audit() { 'ok' } }
            trait Timestamped {}
            interface Managed extends java.io.Closeable {}
            class Base implements Managed, Auditable {}
            class Service extends Base implements Timestamped {}
            class Use {
                void run(Base base) {
                    def coerced = base as Auditable
                    def combined = base.withTraits(Auditable, Timestamped)
                    println coerced
                    println combined
                }
            }
        """.trimIndent()

        val traitHover = hoverMarkdown(source, "trait Auditable", "Auditable")
        assertContains(traitHover, "```groovy\ntrait Auditable\n```")
        assertFalse("interface Auditable" in traitHover, traitHover)

        val serviceHover = hoverMarkdown(source, "class Service", "Service")
        assertContains(serviceHover, "**Traits:**")
        assertContains(serviceHover, "`Timestamped`")
        assertContains(serviceHover, "`Auditable`")
        assertContains(serviceHover, "**Notable:**")
        assertContains(serviceHover, "`Closeable`")

        val coercedVar = hoverMarkdown(source, "def coerced", "coerced")
        assertContains(coercedVar, "Base as Auditable")

        val withTraitsCall = hoverMarkdown(source, "base.withTraits", "withTraits")
        assertContains(withTraitsCall, "Base as Auditable, Timestamped")

        val combinedUse = hoverMarkdown(source, "println combined", "combined")
        assertContains(combinedUse, "Base as Auditable, Timestamped")
    }

    // -------------------------------------------------------------------------
    // Deliverable 4: Multi-Variable Destructuring
    // -------------------------------------------------------------------------

    @Test
    fun `hovers individual destructured variables from Tuple2, List, Array, and Map Entry without unknown`(): Unit =
        runBlocking {
            val source = """
                import groovy.lang.Tuple2
                class Use {
                    void run(
                        Tuple2<String, Integer> pair,
                        List<Double> scores,
                        String[] parts,
                        Map.Entry<String, Long> entry
                    ) {
                        def (p0, p1) = pair
                        def (int explicitA, String explicitB) = pair
                        def (s0, s1) = scores
                        def (a0, a1) = parts
                        def (k, v) = entry
                        println p0
                        println p1
                    }
                }
            """.trimIndent()

            val p0Decl = hoverMarkdown(source, "def (p0, p1)", "p0")
            val p1Decl = hoverMarkdown(source, "def (p0, p1)", "p1")
            val explicitA = hoverMarkdown(source, "int explicitA", "explicitA")
            val s0Decl = hoverMarkdown(source, "def (s0, s1)", "s0")
            val a0Decl = hoverMarkdown(source, "def (a0, a1)", "a0")
            val kDecl = hoverMarkdown(source, "def (k, v)", "k")
            val vDecl = hoverMarkdown(source, "def (k, v)", "v")
            val p0Use = hoverMarkdown(source, "println p0", "p0")

            assertFalse("unknown" in p0Decl, p0Decl)
            assertContains(p0Decl, "String p0")
            assertContains(p0Decl, "element 0")
            assertContains(p1Decl, "Integer p1")
            assertContains(p1Decl, "element 1")
            assertContains(explicitA, "int explicitA")
            assertContains(s0Decl, "Double s0")
            assertContains(a0Decl, "String a0")
            assertContains(kDecl, "String k")
            assertContains(vDecl, "Long v")
            assertContains(p0Use, "String p0")
        }

    // -------------------------------------------------------------------------
    // Deliverable 5: Constructor Class Headers & Groovy Map-Constructors
    // -------------------------------------------------------------------------

    @Test
    fun `renders enclosing class headers, substituted constructors, and Groovy map constructors`(): Unit = runBlocking {
        val source = """
            class Parent {
                Parent(String id) {}
            }
            class Box<T> extends Parent {
                Box(T value) { super('p') }
                Box() { this(null) }
            }
            class Person {
                String name
                int age
            }
            class Use {
                void run() {
                    def box = new Box<String>('hello')
                    def person = new Person(name: 'Ada', age: 30)
                }
            }
        """.trimIndent()

        val boxCtor = hoverMarkdown(source, "new Box<String>", "Box")
        assertContains(boxCtor, "class Box&lt;T&gt; extends Parent")
        assertContains(boxCtor, "Box(String value)")

        val superCtor = hoverMarkdown(source, "super('p')", "super")
        assertContains(superCtor, "class Box&lt;T&gt; extends Parent")
        assertContains(superCtor, "Parent(String id)")

        val mapCtor = hoverMarkdown(source, "new Person(name:", "Person")
        assertContains(mapCtor, "Map-style initialization via properties:")
        assertContains(mapCtor, "`name: String`")
        assertContains(mapCtor, "`age: int`")
    }

    // -------------------------------------------------------------------------
    // Deliverable 6: Tight Type-Token Hover Across All Type Positions
    // -------------------------------------------------------------------------

    @Test
    fun `resolves tight single-identifier type-token ranges across all type positions`(): Unit = runBlocking {
        val source = """
                class Order {}
                class BaseService {}
                class Service<T extends Closeable> extends BaseService implements Serializable {
                    Map<String, List<Order>> index
                    String[] fetch(List<Order> items) throws IOException {
                        Order[] arr = new Order[3]
                        List<String> local = new ArrayList<String>()
                        if (items instanceof List) {
                            def c1 = (Order) arr[0]
                            def c2 = arr[0] as Order
                        }
                        try {
                            return null
                        } catch (Exception e) {
                            return null
                        }
                    }
                }
        """.trimIndent()

        suspend fun assertTightTypeHover(marker: String, token: String, expectedInCard: String) {
            val lineIdx = source.lines().indexOfFirst { marker in it }
            val line = source.lines()[lineIdx]
            val markerStart = line.indexOf(marker)
            val startCol = line.indexOf(token, startIndex = markerStart)
            assertTrue(startCol >= 0, "Token '$token' not found in '$line' after '$marker'")
            val hover = hover(source, Position(lineIdx, startCol + 1))
            val markdown = hover.contents.right.value
            assertContains(
                markdown,
                expectedInCard,
                message = "Wrong card for '$token' in '$marker':\n$markdown",
            )
            assertEquals(
                Range(Position(lineIdx, startCol), Position(lineIdx, startCol + token.length)),
                hover.range,
                "Expected tight range for '$token' in '$marker'",
            )
        }

        assertTightTypeHover("extends Closeable", "Closeable", "Closeable")
        assertTightTypeHover("extends BaseService", "BaseService", "class BaseService")
        assertTightTypeHover("implements Serializable", "Serializable", "Serializable")
        assertTightTypeHover("Map<String, List<Order>>", "Map", "Map")
        assertTightTypeHover("Map<String, List<Order>>", "String", "class String")
        assertTightTypeHover("Map<String, List<Order>>", "List", "List")
        assertTightTypeHover("Map<String, List<Order>>", "Order", "class Order")
        assertTightTypeHover("String[] fetch", "String", "class String")
        assertTightTypeHover("List<Order> items", "Order", "class Order")
        assertTightTypeHover("throws IOException", "IOException", "IOException")
        assertTightTypeHover("new Order[3]", "Order", "class Order")
        assertTightTypeHover("List<String> local", "List", "List")
        assertTightTypeHover("new ArrayList<String>()", "String", "class String")
        assertTightTypeHover("instanceof List", "List", "List")
        assertTightTypeHover("(Order) arr[0]", "Order", "class Order")
        assertTightTypeHover("arr[0] as Order", "Order", "class Order")
        assertTightTypeHover("catch (Exception e)", "Exception", "Exception")
    }

    private suspend fun hoverMarkdown(source: String, lineMarker: String, token: String): String {
        val lineIdx = source.lines().indexOfFirst { lineMarker in it }
        assertTrue(lineIdx >= 0, "Marker '$lineMarker' not found")
        val line = source.lines()[lineIdx]
        val markerStart = line.indexOf(lineMarker)
        val col = line.indexOf(token, markerStart)
        assertTrue(col >= 0, "Token '$token' not found in '$line' after '$lineMarker'")
        return hover(source, Position(lineIdx, col + 1)).contents.right.value
    }

    private suspend fun hover(source: String, position: Position): Hover {
        val uri = workspace.resolve("Sample.groovy").toUri()
        val documents = DocumentProvider().apply { put(uri, source, DocumentVersion.of(1)) }
        val compilation = GroovyCompilationService(documentProvider = documents)
        try {
            compilation.workspaceManager.initializeWorkspace(workspace)
            assertTrue(compilation.compile(uri, source).isSuccess)
            val result = HoverRequestHandler(compilation, documents).getHover(
                HoverParams(TextDocumentIdentifier(uri.toString()), position),
            )
            return assertNotNull(result, "Expected hover at $position")
        } finally {
            compilation.shutdown()
        }
    }
}
