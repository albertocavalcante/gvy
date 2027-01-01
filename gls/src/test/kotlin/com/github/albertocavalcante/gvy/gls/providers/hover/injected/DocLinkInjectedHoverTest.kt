// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContentGenerator
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverProvider
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallMetadataResolver
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DocLinkInjectedHoverTest {

    private fun createHoverSetup(): Triple<GroovyCompilationService, DocumentProvider, HoverProvider> {
        val documents = DocumentProvider()
        val compilation = GroovyCompilationService(documentProvider = documents)
        val semantics = GroovySemantics(compilation.classpathService.getTypeLookup())
        val resolver = MethodCallMetadataResolver(compilation.classpathService, compilation.gdkProvider, semantics)
        val generator = HoverContentGenerator(semantics, resolver)
        val provider = HoverProvider(compilation, documents, generator)
        return Triple(compilation, documents, provider)
    }

    private suspend fun hoverAt(name: String, code: String, position: Position) = run {
        val (compilation, documents, provider) = createHoverSetup()
        val uri = URI.create("file:///$name.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)
        provider.provideHover(uri.toString(), position)
    }

    @Test
    fun `hovering ClassName in block doc comment link resolves class with docs and tight range`(): Unit = runTest {
        val code = """
            /**
             * Primary helper service.
             */
            class Helper {
                int run() { 1 }
            }

            /**
             * Delegates work to {@link Helper} for processing.
             */
            class Caller {}
        """.trimIndent()
        val line = 8
        val startCol = code.lines()[line].indexOf("Helper")
        val hover = assertNotNull(hoverAt("doclink-class", code, Position(line, startCol + 2)))
        val content = hover.contents.right.value

        assertContains(content, "class Helper")
        assertContains(content, "Primary helper service.")
        assertEquals(Range(Position(line, startCol), Position(line, startCol + "Helper".length)), hover.range)
    }

    @Test
    fun `hovering ClassName#method and parameterized overload resolves target method`(): Unit = runTest {
        val code = """
            class Formatter {
                /** Formats a plain string. */
                String format(String input) { input }

                /** Formats a string with width. */
                String format(String input, int width) { input }
            }

            /**
             * Uses {@link Formatter#format(String, int) custom label} for alignment.
             */
            class Report {}
        """.trimIndent()
        val line = 9
        val token = "Formatter#format(String, int)"
        val startCol = code.lines()[line].indexOf(token)
        val hover = assertNotNull(hoverAt("doclink-method-overload", code, Position(line, startCol + 12)))
        val content = hover.contents.right.value

        assertContains(content, "String format(String input, int width)")
        assertContains(content, "Formats a string with width.")
        assertEquals(Range(Position(line, startCol), Position(line, startCol + token.length)), hover.range)

        // Hovering on the trailing label text must NOT trigger hover.
        val labelCol = code.lines()[line].indexOf("custom")
        assertNull(hoverAt("doclink-label-ignored", code, Position(line, labelCol + 2)))
    }

    @Test
    fun `hovering #localMethod in block and triple-slash doc comments resolves enclosing class member`(): Unit =
        runTest {
            val code = """
                class Calculator {
                    /**
                     * Delegates to {@link #add(int, int)}.
                     */
                    int doubleAdd(int a, int b) { add(a, b) * 2 }

                    /// Also see {@linkplain #multiply multiplier}.
                    int tripleMultiply(int a, int b) { multiply(a, b) }

                    /** Adds two numbers. */
                    int add(int a, int b) { a + b }

                    /// Multiplies two numbers.
                    int multiply(int a, int b) { a * b }
                }
            """.trimIndent()

            val addLine = 2
            val addToken = "#add(int, int)"
            val addCol = code.lines()[addLine].indexOf(addToken)
            val addHover = assertNotNull(hoverAt("doclink-local-block", code, Position(addLine, addCol + 2)))
            assertContains(addHover.contents.right.value, "int add(int a, int b)")
            assertContains(addHover.contents.right.value, "Adds two numbers.")
            assertEquals(
                Range(Position(addLine, addCol), Position(addLine, addCol + addToken.length)),
                addHover.range,
            )

            val mulLine = 6
            val mulToken = "#multiply"
            val mulCol = code.lines()[mulLine].indexOf(mulToken)
            val mulHover = assertNotNull(hoverAt("doclink-local-slash", code, Position(mulLine, mulCol + 3)))
            assertContains(mulHover.contents.right.value, "int multiply(int a, int b)")
            assertContains(mulHover.contents.right.value, "Multiplies two numbers.")
            assertEquals(
                Range(Position(mulLine, mulCol), Position(mulLine, mulCol + mulToken.length)),
                mulHover.range,
            )

            // Label in {@linkplain #multiply multiplier} does not trigger hover.
            val labelCol = code.lines()[mulLine].indexOf("multiplier")
            assertNull(hoverAt("doclink-slash-label", code, Position(mulLine, labelCol + 2)))
        }

    @Test
    fun `hovering classpath type java_util_List inside doc link resolves classpath class`(): Unit = runTest {
        val code = """
            /**
             * Returns items backed by {@link java.util.List}.
             */
            class Store {}
        """.trimIndent()
        val line = 1
        val token = "java.util.List"
        val startCol = code.lines()[line].indexOf(token)
        val hover = assertNotNull(hoverAt("doclink-classpath", code, Position(line, startCol + 10)))
        val content = hover.contents.right.value

        assertContains(content, "interface List")
        assertContains(content, "java.util")
        assertEquals(Range(Position(line, startCol), Position(line, startCol + token.length)), hover.range)
    }

    @Test
    fun `ordinary comments, non-link doc prose, and unresolvable links return null`(): Unit = runTest {
        val code = """
            class Target {}

            // Regular line comment mentioning {@link Target}
            /* Regular block comment mentioning {@link Target} */
            /**
             * Plain prose before {@link NoSuchClass} here.
             */
            class Consumer {}
        """.trimIndent()

        val lineCommentCol = code.lines()[2].indexOf("Target")
        assertNull(hoverAt("doclink-line-comment", code, Position(2, lineCommentCol + 1)))

        val blockCommentCol = code.lines()[3].indexOf("Target")
        assertNull(hoverAt("doclink-block-comment", code, Position(3, blockCommentCol + 1)))

        val proseCol = code.lines()[5].indexOf("Plain")
        assertNull(hoverAt("doclink-prose", code, Position(5, proseCol + 1)))

        val missingCol = code.lines()[5].indexOf("NoSuchClass")
        assertNull(hoverAt("doclink-unresolvable", code, Position(5, missingCol + 3)))
    }

    @Test
    fun `class-level doc comment resolves local member and imported or java_lang types and members`(): Unit = runTest {
        val code = """
            import java.util.Map

            /**
             * Uses {@link #run}, {@link #timeout}, {@link Map}, and {@link String#substring(int, int)}.
             */
            class Worker {
                /** Request timeout in ms. */
                int timeout = 500

                /** Runs the worker loop. */
                void run() {}
            }
        """.trimIndent()
        val line = 3

        val runCol = code.lines()[line].indexOf("#run")
        val runHover = assertNotNull(hoverAt("doclink-class-local-method", code, Position(line, runCol + 2)))
        assertContains(runHover.contents.right.value, "void run()")
        assertContains(runHover.contents.right.value, "Runs the worker loop.")

        val fieldCol = code.lines()[line].indexOf("#timeout")
        val fieldHover = assertNotNull(hoverAt("doclink-class-local-prop", code, Position(line, fieldCol + 2)))
        assertContains(fieldHover.contents.right.value, "int timeout")
        assertContains(fieldHover.contents.right.value, "Request timeout in ms.")

        val mapCol = code.lines()[line].indexOf("Map}")
        val mapHover = assertNotNull(hoverAt("doclink-imported-map", code, Position(line, mapCol + 1)))
        assertContains(mapHover.contents.right.value, "interface Map")

        val subToken = "String#substring(int, int)"
        val subCol = code.lines()[line].indexOf(subToken)
        val subHover = assertNotNull(hoverAt("doclink-jdk-member", code, Position(line, subCol + 8)))
        assertContains(subHover.contents.right.value, "substring")
        assertEquals(Range(Position(line, subCol), Position(line, subCol + subToken.length)), subHover.range)
    }

    @Test
    fun `lexer comment spans handle glob inside block doc and reject comment spoofing`(): Unit = runTest {
        val code = """
            /** Primary helper. */
            class Helper {}

            /** Matches glob src/* via {@link Helper}. */
            /* /** {@link Helper} */
            // /** {@link Helper} */
            /** Unclosed {@link Helper */
            class Consumer {}
        """.trimIndent()

        val globCol = code.lines()[3].indexOf("Helper")
        val globHover = assertNotNull(hoverAt("doclink-glob", code, Position(3, globCol + 2)))
        assertContains(globHover.contents.right.value, "class Helper")

        assertNull(hoverAt("doclink-spoof-block", code, Position(4, code.lines()[4].indexOf("Helper") + 2)))
        assertNull(hoverAt("doclink-spoof-line", code, Position(5, code.lines()[5].indexOf("Helper") + 2)))
        assertNull(hoverAt("doclink-unclosed", code, Position(6, code.lines()[6].indexOf("Helper") + 2)))
    }

    @Test
    fun `varargs, generic arrays, constructors, nested inline tags, multiline links, and nested types resolve`(): Unit =
        runTest {
            val code = """
                import java.util.Map

                class Api {
                    /** Constructs an Api. */
                    Api(int port) {}

                    /** Accepts varargs. */
                    void log(String... args) {}

                    /** Accepts generic list array. */
                    void batch(java.util.List<String>[] batches) {}

                    /**
                     * See {@link #log(String... args)}, {@link #batch(List<String>[])},
                     * {@link Api#Api(int)}, {@link Api {@code label}}, {@link Map.Entry},
                     * {@link BigDecimal}, and {@link
                     *   Api}.
                     */
                    void guide() {}
                }
            """.trimIndent()

            val line13 = code.lines()[13]
            val logHover = assertNotNull(hoverAt("doclink-varargs", code, Position(13, line13.indexOf("#log") + 2)))
            assertContains(logHover.contents.right.value, "Accepts varargs.")

            val batchHover = assertNotNull(
                hoverAt("doclink-generic-array", code, Position(13, line13.indexOf("#batch") + 2)),
            )
            assertContains(batchHover.contents.right.value, "Accepts generic list array.")

            val line14 = code.lines()[14]
            val ctorHover = assertNotNull(hoverAt("doclink-ctor", code, Position(14, line14.indexOf("Api#Api") + 4)))
            assertContains(ctorHover.contents.right.value, "Constructs an Api.")

            val nestedTagHover = assertNotNull(
                hoverAt("doclink-nested-tag", code, Position(14, line14.indexOf("Api {@code") + 1)),
            )
            assertContains(nestedTagHover.contents.right.value, "class Api")

            val mapEntryHover = assertNotNull(
                hoverAt("doclink-map-entry", code, Position(14, line14.indexOf("Map.Entry") + 4)),
            )
            assertContains(mapEntryHover.contents.right.value, "Entry")

            val line15 = code.lines()[15]
            val bigDecHover = assertNotNull(
                hoverAt("doclink-bigdecimal", code, Position(15, line15.indexOf("BigDecimal") + 2)),
            )
            assertContains(bigDecHover.contents.right.value, "class BigDecimal")

            val line16 = code.lines()[16]
            val multilineHover = assertNotNull(
                hoverAt("doclink-multiline", code, Position(16, line16.indexOf("Api") + 1)),
            )
            assertContains(multilineHover.contents.right.value, "class Api")
        }

    @Test
    fun `inner class local link, script local link, cross-file workspace link, CRLF, and emoji UTF-16 ranges`(): Unit =
        runTest {
            val innerCode = """
                class Outer {
                    /** See {@link #ping}. */
                    class Inner {
                        /** Inner ping. */
                        void ping() {}
                    }
                }
            """.trimIndent()
            val innerHover = assertNotNull(
                hoverAt("doclink-inner", innerCode, Position(1, innerCode.lines()[1].indexOf("#ping") + 2)),
            )
            assertContains(innerHover.contents.right.value, "Inner ping.")

            val scriptCode = """
                /** Calls {@link #helper}. */
                def run() { helper() }
                /** Top-level script helper. */
                def helper() { 1 }
                class Unrelated { void helper() {} }
            """.trimIndent()
            val scriptHover = assertNotNull(
                hoverAt("doclink-script", scriptCode, Position(0, scriptCode.lines()[0].indexOf("#helper") + 2)),
            )
            assertContains(scriptHover.contents.right.value, "Top-level script helper.")

            // Cross-file workspace class resolution
            val (compilation, documents, provider) = createHoverSetup()
            val otherUri = URI.create("file:///OtherFileClass.groovy")
            val otherCode = "/** Cross-file doc. */\nclass OtherFileClass {}"
            documents.put(otherUri, otherCode)
            compilation.compile(otherUri, otherCode)

            val crlfEmojiUri = URI.create("file:///Caller.groovy")
            val crlfEmojiCode = "/** 🚀 See {@link OtherFileClass}. */\r\nclass Caller {}\r\n"
            documents.put(crlfEmojiUri, crlfEmojiCode)
            compilation.compile(crlfEmojiUri, crlfEmojiCode)

            val tokenStart = crlfEmojiCode.indexOf("OtherFileClass")
            val crossHover = assertNotNull(provider.provideHover(crlfEmojiUri.toString(), Position(0, tokenStart + 3)))
            assertContains(crossHover.contents.right.value, "class OtherFileClass")
            assertContains(crossHover.contents.right.value, "Cross-file doc.")
            assertEquals(
                Range(Position(0, tokenStart), Position(0, tokenStart + "OtherFileClass".length)),
                crossHover.range,
            )
        }

    @Test
    fun `aliased imports, overload identity, dollar identifiers, and annotation-shared class lines resolve`(): Unit =
        runTest {
            val code = """
                import java.sql.Date as SqlDate
                import java.util.Map

                class Overloads {
                    /** Uses java.util.Date. */
                    void parse(Date d) {}

                    /** Uses java.sql.Date. */
                    void parse(SqlDate d) {}

                    /** Accepts a Map.Entry. */
                    void accept(Map.Entry e) {}

                    /** Cached dollar property. */
                    String value${'$'}cached = "ok"

                    /**
                     * See {@link SqlDate}, {@link Date}, {@link #parse(Date)}, {@link #parse(SqlDate)},
                     * {@link #parse(java.sql.Date)}, {@link #accept(Map.Entry)},
                     * {@link #accept(java.util.Map.Entry)}, and {@link Overloads#value${'$'}cached}.
                     */
                    void doc() {}

                    /** See {@link #innerPing}. */
                    @Deprecated static class Inner {
                        /** Ping from annotated inner class. */
                        void innerPing() {}
                    }
                }
            """.trimIndent()

            val l17 = code.lines()[17]
            val sqlDateHover = assertNotNull(hoverAt("alias-sql", code, Position(17, l17.indexOf("SqlDate") + 2)))
            assertContains(sqlDateHover.contents.right.value, "java.sql")

            val utilDateCol = l17.indexOf("{@link Date}") + "{@link ".length + 1
            val utilDateHover = assertNotNull(hoverAt("alias-util", code, Position(17, utilDateCol)))
            assertContains(utilDateHover.contents.right.value, "java.util")

            val parseUtil = assertNotNull(hoverAt("ov-util", code, Position(17, l17.indexOf("#parse(Date)") + 2)))
            assertContains(parseUtil.contents.right.value, "Uses java.util.Date.")

            val parseSql = assertNotNull(hoverAt("ov-sql", code, Position(17, l17.indexOf("#parse(SqlDate)") + 2)))
            assertContains(parseSql.contents.right.value, "Uses java.sql.Date.")

            val l18 = code.lines()[18]
            val parseFqn = assertNotNull(hoverAt("ov-fqn", code, Position(18, l18.indexOf("#parse(java") + 2)))
            assertContains(parseFqn.contents.right.value, "Uses java.sql.Date.")

            val acceptShort = assertNotNull(hoverAt("ov-entry", code, Position(18, l18.indexOf("#accept(Map") + 2)))
            assertContains(acceptShort.contents.right.value, "Accepts a Map.Entry.")

            val l19 = code.lines()[19]
            val acceptFqn = assertNotNull(hoverAt("ov-fqn-entry", code, Position(19, l19.indexOf("#accept(java") + 2)))
            assertContains(acceptFqn.contents.right.value, "Accepts a Map.Entry.")

            val dollarMember = assertNotNull(hoverAt("dollar-id", code, Position(19, l19.indexOf("value") + 2)))
            assertContains(dollarMember.contents.right.value, "Cached dollar property.")

            val innerLine = 23
            val innerCol = code.lines()[innerLine].indexOf("#innerPing")
            val innerHover = assertNotNull(hoverAt("anno-shared-inner", code, Position(innerLine, innerCol + 2)))
            assertContains(innerHover.contents.right.value, "Ping from annotated inner class.")
        }

    @Test
    fun `local variable doc and repeated unclosed link recovery resolve cleanly`(): Unit = runTest {
        val localVarCode = """
            /** Local counter documentation. */
            def counter = 1
            println(counter)
        """.trimIndent()
        val localHover = assertNotNull(hoverAt("local-var-doc", localVarCode, Position(1, 5)))
        assertContains(localHover.contents.right.value, "Local counter documentation.")

        // Repeated unclosed `{@link ` fragments before a real `{@link Helper}` stay linear and still resolve
        val unclosedPrefix = "{@link Unclosed ".repeat(200)
        val linearCode =
            "/** Target helper. */\nclass Helper {}\n/** $unclosedPrefix {@link Helper} */\nclass App {}"
        val helperCol = linearCode.lines()[2].lastIndexOf("Helper")
        val linearHover = assertNotNull(hoverAt("linear-unclosed", linearCode, Position(2, helperCol + 2)))
        assertContains(linearHover.contents.right.value, "class Helper")
    }

    @Test
    fun `unqualified nested types respect lexical scope over unrelated sibling nested classes`(): Unit = runTest {
        val lexicalCode = """
            import java.util.Date

            class A {
                /** Nested Date inside A. */
                static class Date {}

                /** Inside A: {@link Date}. */
                void inA() {}
            }

            class B {
                /** Inside B: {@link Date} and {@link A.Date}. */
                void inB() {}
            }
        """.trimIndent()

        val inAHover = assertNotNull(
            hoverAt("lex-in-a", lexicalCode, Position(6, lexicalCode.lines()[6].indexOf("Date") + 1)),
        )
        assertContains(inAHover.contents.right.value, "Nested Date inside A.")

        val line11 = lexicalCode.lines()[11]
        val inBDateCol = line11.indexOf("{@link Date}") + "{@link ".length + 1
        val inBDateHover = assertNotNull(hoverAt("lex-in-b", lexicalCode, Position(11, inBDateCol)))
        assertContains(inBDateHover.contents.right.value, "java.util")

        val inBQualifiedHover = assertNotNull(
            hoverAt("lex-in-b-qual", lexicalCode, Position(11, line11.indexOf("A.Date") + 2)),
        )
        assertContains(inBQualifiedHover.contents.right.value, "Nested Date inside A.")
    }

    @Test
    fun `inherited nested types resolve before imports while private superclass nested types stay hidden`(): Unit =
        runTest {
            val code = """
                import java.util.Date

                class Base {
                    /** Inherited nested Date. */
                    static class Date {}
                }

                class Child extends Base {
                    /** Inside Child: {@link Date}. */
                    void run() {}
                }

                class PrivateBase {
                    private static class Date {}
                }

                class ChildOfPrivate extends PrivateBase {
                    /** Inside ChildOfPrivate: {@link Date}. */
                    void run() {}
                }
            """.trimIndent()

            val childHover = assertNotNull(
                hoverAt("inherited-nested", code, Position(8, code.lines()[8].indexOf("Date") + 1)),
            )
            assertContains(childHover.contents.right.value, "Inherited nested Date.")

            val privateHover = assertNotNull(
                hoverAt("private-nested", code, Position(17, code.lines()[17].indexOf("Date") + 1)),
            )
            assertContains(privateHover.contents.right.value, "java.util")
        }

    @Test
    fun `declarations on the doc comment closing line attach accurately without stealing next inner class`(): Unit =
        runTest {
            val closingLineCode = """
                class Outer {
                    /** Outer ping. */
                    void ping() {}

                    /** See {@link #ping}. */ void run() {}
                    class Inner {
                        /** Inner ping. */
                        void ping() {}
                    }

                    /** See {@link #innerOnly}. */ class SameLineInner {
                        /** Same-line inner method. */
                        void innerOnly() {}
                    }
                }
            """.trimIndent()

            val outerPingHover = assertNotNull(
                hoverAt(
                    "closing-line-method",
                    closingLineCode,
                    Position(4, closingLineCode.lines()[4].indexOf("#ping") + 2),
                ),
            )
            assertContains(outerPingHover.contents.right.value, "Outer ping.")

            val sameLineInnerHover = assertNotNull(
                hoverAt(
                    "closing-line-class",
                    closingLineCode,
                    Position(10, closingLineCode.lines()[10].indexOf("#innerOnly") + 2),
                ),
            )
            assertContains(sameLineInnerHover.contents.right.value, "Same-line inner method.")
        }
}
