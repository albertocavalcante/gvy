// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFinding
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind
import com.github.albertocavalcante.groovyparser.test.ParserTestFixture
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VersionSyntaxCheckerTest {
    private class CountingList<T>(private val delegate: List<T>) : AbstractList<T>() {
        var reads: Long = 0
            private set

        override val size: Int
            get() = delegate.size

        override fun get(index: Int): T {
            reads++
            return delegate[index]
        }
    }

    /** One construct: the source, the feature it uses and the exact text the finding must cover. */
    data class Case(
        val featureId: String,
        val source: String,
        val covered: String,
        val occurrence: Int = 0,
    )

    private val fixture = ParserTestFixture()

    private fun check(source: String, target: GroovySyntaxVersion): List<VersionSyntaxFinding> {
        val result = fixture.parse(source)
        assertTrue(result.isSuccessful, "fixture must parse as Groovy 4: ${result.diagnostics}")
        return VersionSyntaxChecker.check(assertNotNull(result.ast), source, target)
    }

    private fun detect(source: String): List<SyntaxOccurrence> {
        val result = fixture.parse(source)
        assertTrue(result.isSuccessful, "fixture must parse as Groovy 4: ${result.diagnostics}")
        return VersionSyntaxChecker.detect(assertNotNull(result.ast), source)
    }

    /** Independent of the checker: 1-based line, column and exclusive end of the n-th [text] in [source]. */
    private fun expected(
        featureId: String,
        source: String,
        text: String,
        occurrence: Int = 0,
        target: GroovySyntaxVersion = GroovySyntaxVersion.V2_4,
    ): VersionSyntaxFinding {
        var from = -1
        repeat(occurrence + 1) { from = source.indexOf(text, from + 1) }
        require(from >= 0) { "'$text' not found" }
        fun line(offset: Int) = source.substring(0, offset).count { it == '\n' } + 1
        fun col(offset: Int) = offset - (source.lastIndexOf('\n', offset - 1) + 1) + 1
        val feature = GroovySyntaxFeatures.find(featureId)!!
        return VersionSyntaxFinding(
            featureId,
            assertNotNull(feature.kindFor(target)),
            feature.compilesSince,
            feature.meaningSince,
            feature.meaningDiffersReason,
            line(from),
            col(from),
            line(from + text.length),
            col(from + text.length),
        )
    }

    private fun finding(
        id: String,
        line: Int,
        startColumn: Int,
        endColumn: Int,
        target: GroovySyntaxVersion = GroovySyntaxVersion.V2_4,
    ): VersionSyntaxFinding {
        val feature = GroovySyntaxFeatures.find(id)!!
        return VersionSyntaxFinding(
            id,
            assertNotNull(feature.kindFor(target)),
            feature.compilesSince,
            feature.meaningSince,
            feature.meaningDiffersReason,
            line,
            startColumn,
            line,
            endColumn,
        )
    }

    private fun Case.finding(target: GroovySyntaxVersion) = expected(featureId, source, covered, occurrence, target)

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `a finding exactly where the target rejects or reinterprets the feature`(case: Case) {
        TARGETS.forEach { target ->
            val findings = check(case.source, target).filter { it.featureId == case.featureId }

            val kind = GroovySyntaxFeatures.find(case.featureId)!!.kindFor(target)
            val want = if (kind == null) emptyList() else listOf(case.finding(target))
            assertEquals(want, findings, "target $target")
        }
    }

    @Test
    fun `every table feature has a case`() {
        assertEquals(GroovySyntaxFeatures.all.map { it.id }.toSet(), cases().map { it.featureId }.toSet())
    }

    @Test
    fun `a 3_0 feature is not reported for a 3_0 target but a 4_0 feature is`() {
        val source = "def f = a -> a\nrecord P(int x) {}"

        assertEquals(listOf("record"), check(source, GroovySyntaxVersion.V3_0).map { it.featureId })
        assertEquals(listOf("lambda", "record"), check(source, GroovySyntaxVersion.V2_4).map { it.featureId })
    }

    @Test
    fun `ranges point at the construct`() {
        val lambda = check("def f = a -> a", GroovySyntaxVersion.V2_4).single()
        assertEquals(finding("lambda", 1, 9, 15), lambda)

        val notIn = check("def r = 1 !in [2]", GroovySyntaxVersion.V2_4).single()
        assertEquals(finding("not-in", 1, 11, 14), notIn)

        val arrow = check("def x = 1\nswitch (x) {\n  case 1 -> println 1\n}", GroovySyntaxVersion.V3_0).single()
        assertEquals(finding("switch-arrow", 3, 10, 12, GroovySyntaxVersion.V3_0), arrow)
    }

    @Test
    fun `columns count UTF-16 code units and lines end at CRLF`() {
        val source = "def s = '😀'\r\ndef r = 1 !in [2]"

        val finding = check(source, GroovySyntaxVersion.V2_4).single()

        assertEquals(2, finding.startLine)
        assertEquals(11, finding.startColumn)
        assertEquals(14, finding.endColumn)

        val emoji = check("def s = '😀'; def r = 1 !in [2]", GroovySyntaxVersion.V2_4).single()
        assertEquals("def s = '😀'; def r = 1 ".length + 1, emoji.startColumn)
    }

    @Test
    fun `a multi-line construct reports its end line`() {
        val source = "def f = { x ->\n  x\n}\ndef g = (a, b) ->\n  a + b"

        val lambda = check(source, GroovySyntaxVersion.V2_4).single()

        assertEquals("lambda", lambda.featureId)
        assertEquals(4, lambda.startLine)
        assertEquals(5, lambda.endLine)
    }

    @Test
    fun `identity operators are both reported and each use is one finding`() {
        val findings = check("def a = 1; def b = 2\ndef r = a === b || a !== b", GroovySyntaxVersion.V2_4)

        assertEquals(
            listOf(
                expected("identity-comparison", "def a = 1; def b = 2\ndef r = a === b || a !== b", "==="),
                expected("identity-comparison", "def a = 1; def b = 2\ndef r = a === b || a !== b", "!=="),
            ),
            findings,
        )
    }

    @Test
    fun `a ternary with an array literal is not a safe index`() {
        assertEquals(emptyList(), check("def a = true\ndef r = a ? [0] : [1]", GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `new int sized arrays are not initializers`() {
        assertEquals(emptyList(), check("def a = new int[3]\ndef b = new int[2][2]", GroovySyntaxVersion.V2_4))
        assertEquals(
            listOf("array-initializer"),
            check("def a = new int[] {}", GroovySyntaxVersion.V2_4).map { it.featureId },
        )
    }

    @Test
    fun `an old-style switch statement is neither an arrow nor an expression`() {
        val source = "def x = 1\nswitch (x) { case 1: break; default: break }\nreturn { y -> switch (y) { case 2: 3 } }"

        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `a switch expression with colon cases is not an arrow`() {
        val source = "def x = 1\ndef y = switch (x) { case 1: yield 5; default: yield 6 }"

        assertEquals(listOf("switch-expression"), check(source, GroovySyntaxVersion.V3_0).map { it.featureId })
    }

    @Test
    fun `a switch expression with arrows reports the switch and each arrow`() {
        val source = "def x = 1\ndef y = switch (x) { case 1 -> 5; default -> 6 }"

        assertEquals(
            listOf(
                expected("switch-expression", source, "switch"),
                expected("switch-arrow", source, "->", 0),
                expected("switch-arrow", source, "->", 1),
            ),
            check(source, GroovySyntaxVersion.V3_0),
        )
    }

    @Test
    fun `a lambda in a case label does not hide the arrow`() {
        val source = "def x = 1\nswitch (x) { case { a -> a } -> println 1 }"

        val arrows = check(source, GroovySyntaxVersion.V3_0).filter { it.featureId == "switch-arrow" }

        assertEquals(listOf(expected("switch-arrow", source, "->", 1)), arrows)
    }

    @Test
    fun `a record is not reported when record is only a name`() {
        val source = "class record {}\ndef record = new record()\nrecord.toString()"

        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `an explicit Sealed annotation is not the sealed keyword`() {
        val source = "@groovy.transform.Sealed class Z {}"

        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V3_0))
    }

    @Test
    fun `sealed without permits reports only sealed`() {
        val source = "sealed class A {}\nfinal class B extends A {}"

        assertEquals(listOf("sealed"), check(source, GroovySyntaxVersion.V3_0).map { it.featureId })
    }

    @Test
    fun `nested records and sealed interfaces are found`() {
        val source = "class Out {\n  record Inner(int a) {}\n  sealed interface Q {}\n}"

        assertEquals(
            listOf(
                expected("record", source, "record", target = GroovySyntaxVersion.V3_0),
                expected("sealed", source, "sealed", target = GroovySyntaxVersion.V3_0),
            ),
            check(source, GroovySyntaxVersion.V3_0),
        )
    }

    @Test
    fun `try without resources and an annotation default are not reported`() {
        val source = "@interface Mark { int v() default 3 }\ntry { } catch (e) { } finally { }"

        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `var as an ordinary name is not a declaration`() {
        val source = "def var = [1]\nvar.size()\nvar = 2"

        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `var in a for loop and a closure parameter is reported`() {
        val source = "for (var i : [1]) { }\ndef c = { var q -> q }"

        assertEquals(
            listOf(expected("var-declaration", source, "var", 0), expected("var-declaration", source, "var", 1)),
            check(source, GroovySyntaxVersion.V2_4),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("keywordsUsedAsNames")
    fun `a keyword used as a name is not a construct`(source: String) {
        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `var on the line after a variable named var is not a declaration`() {
        assertEquals(emptyList(), check("def var = 1\nint t = var\nt++", GroovySyntaxVersion.V2_4))
        assertEquals(emptyList(), check("def var = 1\nprintln var\nprintln 2", GroovySyntaxVersion.V2_4))
        assertEquals(emptyList(), check("def var = 1\nvar\nfoo", GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `var after a label, else or an annotation is a declaration`() {
        listOf(
            "l: var x = 1",
            "if (true) { } else var z = 1",
            "@Deprecated var a = 1",
            "@groovy.transform.Field var a = 1",
            "@SuppressWarnings('x') var a = 1",
        ).forEach { source ->
            assertEquals(
                listOf(expected("var-declaration", source, "var")),
                check(source, GroovySyntaxVersion.V2_4),
                source,
            )
        }
    }

    @Test
    fun `var after a map key or a named argument is not a declaration`() {
        listOf("def m = [a: var]\nm", "def f(Map m) { }\nf(a: var)", "def var = 1\ndef t = true ? var : 2").forEach {
            assertEquals(emptyList(), check(it, GroovySyntaxVersion.V2_4), it)
        }
    }

    @Test
    fun `an annotated interface default method is found but an annotation default is not`() {
        val annotated = "interface I { @SuppressWarnings('x') default void m() { } }"
        assertEquals(
            listOf(expected("interface-default-method", annotated, "default")),
            check(annotated, GroovySyntaxVersion.V2_4),
        )
        assertEquals(emptyList(), check("@interface M { String v() default 'x' }", GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `code points before a construct do not shift its column`() {
        val wide = "😀😀😀😀😀😀😀😀"
        val sources = listOf(
            Triple("var-declaration", "def s = '$wide'\nvar x = 1", "var"),
            Triple(
                "try-with-resources",
                "def s = '$wide'\ntry (def r = new java.io.StringReader('')) { } catch (e) { }",
                "(def r = new java.io.StringReader(''))",
            ),
            Triple("record", "def s = '$wide'\nrecord P(int x) {}", "record"),
            Triple("record", "@Deprecated /* 😀😀 */ record P(int x) {}", "record"),
            Triple("sealed", "def s = '$wide'\nsealed class A permits B {}\nfinal class B extends A {}", "sealed"),
            Triple("permits", "def s = '$wide'\nsealed class A permits B {}\nfinal class B extends A {}", "permits B"),
            Triple(
                "non-sealed",
                "def s = '$wide'\nsealed interface S permits T {}\nnon-sealed interface T extends S {}",
                "non-sealed",
            ),
            Triple("interface-default-method", "def s = '$wide'; interface I { default void m() { } }", "default"),
            Triple(
                "switch-expression",
                "def x = 1; def s = '$wide'; def y = switch (x) { case 1 -> 5; default -> 6 }",
                "switch",
            ),
        )
        sources.forEach { (id, source, text) ->
            val found = check(source, GroovySyntaxVersion.V2_4).filter { it.featureId == id }
            assertEquals(listOf(expected(id, source, text)), found, source)
        }

        val arrows = "def x = 1; def s = '$wide'; switch (x) { case 1 -> println 1; default -> println 2 }"
        assertEquals(
            listOf(expected("switch-arrow", arrows, "->", 0), expected("switch-arrow", arrows, "->", 1)),
            check(arrows, GroovySyntaxVersion.V3_0),
        )
    }

    @Test
    fun `scan work grows linearly with the number of lines`() {
        fun tokenReads(lines: Int): Pair<Int, Long> {
            val source = "def o = new Object()\n" + "println o.case\n".repeat(lines)
            val result = fixture.parse(source)
            assertTrue(result.isSuccessful, "fixture must parse as Groovy 4: ${result.diagnostics}")
            val module = assertNotNull(result.ast)
            val tokens = CountingList(lexSyntaxTokens(source))
            val findings = VersionSyntaxChecker.detect(module, source, tokens)
            assertEquals(emptyList(), findings)
            return tokens.size to tokens.reads
        }

        val (smallTokens, smallReads) = tokenReads(1_000)
        val (largeTokens, largeReads) = tokenReads(4_000)

        assertTrue(smallReads > 0, "expected token scanner to read tokens")
        assertTrue(largeTokens > smallTokens * 3, "expected 4x lines to produce ~4x tokens")
        // Four times the input: linear is about 4x token reads, quadratic about 16x.
        assertTrue(
            largeReads < smallReads * 5,
            "4x input performed ${largeReads.toDouble() / smallReads}x as many token reads " +
                "($smallReads -> $largeReads)",
        )
        assertTrue(
            largeReads <= largeTokens * 10L,
            "expected O(n) token reads per token, got ${largeReads.toDouble() / largeTokens} " +
                "($largeReads reads for $largeTokens tokens)",
        )
    }

    @Test
    fun `a combined file reports every feature once in source order`() {
        val source = COMBINED
        val ids = detect(source).map { it.featureId }

        assertEquals(GroovySyntaxFeatures.all.map { it.id }.toSet(), ids.toSet())
        assertEquals(
            GroovySyntaxFeatures.affectedBy(GroovySyntaxVersion.V2_4).map { it.id }.toSet(),
            check(source, GroovySyntaxVersion.V2_4).map { it.featureId }.toSet(),
        )
        assertEquals(
            GroovySyntaxFeatures.affectedBy(GroovySyntaxVersion.V3_0).map { it.id }.toSet(),
            check(source, GroovySyntaxVersion.V3_0).map { it.featureId }.toSet(),
        )
        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V4_0))
        assertEquals(detect(source).sortedBy { it.startLine * 10_000 + it.startColumn }, detect(source))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("validOldSyntax")
    fun `valid Groovy 2_4 code is not reported`(source: String) {
        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `a classic for header reports each list of expressions and a multiple assignment`() {
        val source = "for (int a = 1, b = 2; a < b; a++, b--) { }\n" +
            "for (def (String u, int v) = ['x', 1]; v < 3; v++) { }"

        assertEquals(
            listOf("for-classic-comma", "for-classic-comma", "for-multi-assignment"),
            check(source, GroovySyntaxVersion.V2_4).map { it.featureId },
        )
    }

    @Test
    fun `a nested block inside a nested block is reported once for each level`() {
        val source = "void m() {\n  {\n    {\n      def a = 1\n    }\n  }\n}"

        assertEquals(listOf(2, 3), check(source, GroovySyntaxVersion.V2_4).map { it.startLine })
    }

    @Test
    fun `a decimal point after a number is not a missing leading zero`() {
        val source = "def a = 1.5\ndef b = .25\ndef c = [1, 2][0..1]\ndef d = .125 + 2.5"

        assertEquals(
            listOf(".25", ".125").map { expected("decimal-no-leading-zero", source, it) },
            check(source, GroovySyntaxVersion.V2_4),
        )
    }

    @Test
    fun `var with a parenthesised list needs an assignment and a declaration position`() {
        assertEquals(
            listOf("var-multi-assignment"),
            check("for (var (a, b) = [1, 2]; a < 3; a++) { }", GroovySyntaxVersion.V2_4).map { it.featureId } -
                "for-multi-assignment",
        )
        assertEquals(emptyList(), check("def var(x) { x }\nvar(1)", GroovySyntaxVersion.V2_4))
    }

    @Test
    fun `a record is an error before 3_0 and a warning on 3_0`() {
        val source = "record P(int x) {}"

        assertEquals(
            listOf(VersionSyntaxFindingKind.UNSUPPORTED),
            check(source, GroovySyntaxVersion.V2_4).map { it.kind },
        )
        assertEquals(
            listOf(VersionSyntaxFindingKind.MEANING_DIFFERS),
            check(source, GroovySyntaxVersion.V3_0).map { it.kind },
        )
        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V4_0))
    }

    @Test
    fun `var is a warning below 3_0 and carries the reason`() {
        val finding = check("var x = 1", GroovySyntaxVersion.V2_4).single()

        assertEquals(VersionSyntaxFindingKind.MEANING_DIFFERS, finding.kind)
        assertEquals(null, finding.compilesSince)
        assertEquals(GroovySyntaxVersion.V3_0, finding.meaningSince)
        assertTrue(assertNotNull(finding.meaningDiffersReason).isNotBlank())
    }

    @Test
    fun `identity comparison is an error on 2_x and nothing on 3_0`() {
        val source = "def a = 1\ndef r = a === a"

        assertEquals(
            listOf(VersionSyntaxFindingKind.UNSUPPORTED),
            check(source, GroovySyntaxVersion(2, 5)).map { it.kind },
        )
        assertEquals(emptyList(), check(source, GroovySyntaxVersion.V3_0))
    }

    @Test
    fun `plain Groovy 2_4 code reports nothing`() {
        assertEquals(emptyList(), check(GROOVY_2_4, GroovySyntaxVersion.V2_4))
        assertEquals(emptyList(), detect(GROOVY_2_4))
    }

    companion object {
        private val TARGETS = listOf(
            GroovySyntaxVersion.V2_4,
            GroovySyntaxVersion(2, 5),
            GroovySyntaxVersion.V3_0,
            GroovySyntaxVersion.V4_0,
            GroovySyntaxVersion.V5_0,
            GroovySyntaxVersion.V6_0,
        )

        private val GROOVY_2_4 = """
            trait Greeter {
                String greet() { "hi ${'$'}{name()}" }
                abstract String name()
            }
            @interface Mark { int v() default 3 }
            interface Plain { void run() }
            class A {
                String name
                def run(list) {
                    def c = { x -> x * 2 }
                    def p = this.&run
                    def r = list?.size()
                    def s = list*.toString()
                    def e = r ?: 5
                    def cmp = 1 <=> 2
                    def m = 'abc' =~ /b/
                    def f = 'abc' ==~ /abc/
                    def pw = 2 ** 3
                    def cast = 5 as String
                    def inn = 1 in [1, 2]
                    def io = c instanceof Closure
                    def var = 1
                    def record = var + 1
                    def sealed = 2
                    def permits = 3
                    println record
                    switch (r) { case 1: break; default: break }
                    list.each { it -> println it }
                    int[] arr = [1, 2] as int[]
                    def tern = r ? [1] : [2]
                    def idx = list[0]
                    def sized = new int[3]
                    try { } catch (e2) { } finally { }
                    while (false) { }
                    for (i in 1..3) { }
                    for (int a = 1; a < 3; a++) { }
                    for (int k = f(1, 2); k < 3; k++) { }
                    for (def q = [a: 1, b: 2]; q; q = null) { }
                    for (j in [1, 2]) { }
                    switch (r) { case 1: { println 1 }; break; default: { println 2 } }
                    if (r) { println 1 } else { println 2 }
                    def hundred = 1..5
                    def half = 0.5
                    def open = 1..<3
                    def sub = list[1..2]
                    def txt = ".5 <.. var (a, b) = x.new Y()" // .5 and <.. in a comment
                    def bits = (r & 3) + 1
                    def clo = (Runnable) { }
                    def (m, n) = [1, 2]
                    def n2 = new A()
                    def ac = list.collect { x -> { y -> y } }
                }
            }
        """.trimIndent()

        private val COMBINED = """
            def lam = a -> a
            def ref = String::valueOf
            def n1 = 1 !in [2]
            def n2 = lam !instanceof String
            def n3 = lam === ref
            def n4 = null
            n4 ?= 1
            def n5 = n4?[0]
            do { n4 = 1 } while (false)
            var v = 1
            try (def r = new java.io.StringReader('')) { } catch (e) { }
            def arr = new int[] {1, 2}
            interface HasDefault { default void m() { } }
            switch (v) { case 1 -> println 1; default -> println 2 }
            def sw = switch (v) { case 1: yield 5; default: yield 6 }
            for (int a = 1, b = 2; a < b; a++, b--) { }
            for (def (String u, int w) = ['bar', 42]; w < 45; w++) { }
            void nested() {
                { def inner = 1 }
            }
            def half = .5
            class Outer { class Inner { } }
            def inn = new Outer().new Inner()
            def inter = (Runnable & Serializable) () -> {}
            var (vx, vy) = [1, 2]
            def rng = 3<..5
            record P(int x) {}
            sealed class S permits T {}
            final class T extends S {}
            non-sealed class U extends S {}
        """.trimIndent()

        @JvmStatic
        fun validOldSyntax(): List<String> = listOf(
            "class A { { println 1 }\n static { println 2 } }",
            "def f(x) {\n  switch (x) { case 1: { println 1 }; break; default: { println 2 } }\n}",
            "def f(l) {\n  for (int i = g(1, 2); i < 3; i++) { }\n  for (def m = [a: 1, b: 2]; m; m = null) { }\n}",
            "def f(l) {\n  for (i in [1, 2]) { }\n  for (int i = 0; i < 3; i++) { }\n}",
            "def a = 1..5\ndef b = 1.5\ndef c = 1..<3\ndef d = [1, 2][0..1]",
            "def s = '.5 <.. x.new Y()'\ndef g = \"\${s}.5\"",
            "def a = 1 // .5 and 3<..5\n/* var (x, y) = z */",
            "def f(a, b) { (a & b) + 1 }",
            "def r = (Runnable) { }\ndef q = (Runnable & Serializable) { }",
            "def o = [new: 1]\nprintln o.new",
            "def a = new Object()\ndef n = new Object() {}",
            "def (x, y) = [1, 2]",
            "def var(x) { x }\nvar(1)",
            "def f(l) { l.collect { x -> { y -> y } } }",
            "class M { void m() { L: { println 1 } } }",
            "def f() {\n  A: B: { println 1 }\n}",
            "def f() { [1].each { L: { println it } } }",
            "def f() { if (true) { L: { println 1 } } }",
            "def x() { given: { println 1 }; expect: true }",
        )

        @JvmStatic
        fun keywordsUsedAsNames(): List<String> = listOf(
            "def configurations = [default: [1]]\nprintln configurations.default",
            "def m = [:]\nm.default = 1",
            "def m = null\nm?.default",
            "def l = [[:]]\nl*.default",
            "def l = [[:]]\nl[0].@default",
            "def m = [default: 1]\ndef s = \"\${m.default}\"",
            "class A { def run() { this.default } }",
            "def f(Map m) { }\nf(switch: 1)",
            "def m = [a: 1, switch: 2]",
            "def m = [switch: { it }]",
            "def o = new Object()\no.switch(1)",
            "def o = new Object()\no.try(1)",
            "def o = new Object()\nprintln o.case",
        )

        @JvmStatic
        fun cases(): List<Case> = listOf(
            Case("lambda", "def f = a -> a", "a -> a"),
            Case("method-reference", "def g = String::valueOf", "String::valueOf"),
            Case("not-in", "def r = 1 !in [2]", "!in"),
            Case("not-instanceof", "def x = 'a'\ndef r = x !instanceof String", "!instanceof"),
            Case("identity-comparison", "def a = 1\ndef r = a === a", "==="),
            Case("elvis-assignment", "def a = null\na ?= 1", "?="),
            Case("safe-index", "def a = null\ndef r = a?[0]", "?["),
            Case("do-while", "def x = 0\ndo { x++ } while (x < 3)", "do { x++ } while (x < 3)"),
            Case("var-declaration", "var x = 1", "var"),
            Case(
                "try-with-resources",
                "try (def r = new java.io.StringReader('')) { } catch (e) { }",
                "(def r = new java.io.StringReader(''))",
            ),
            Case("array-initializer", "def a = new int[] {1, 2}", "new int[] {1, 2}"),
            Case("interface-default-method", "interface I {\n  default void m() { }\n}", "default"),
            Case("for-classic-comma", "for (int a = 1, b = 10; a < b; a++) { }", "int a = 1, b = 10"),
            Case("for-classic-comma", "def j = 1\nfor (int i = 0; i < 3; i++, j--) { }", "i++, j--"),
            Case(
                "for-multi-assignment",
                "for (def (String u, int v) = ['bar', 42]; v < 45; v++) { }",
                "def (String u, int v) = ['bar', 42]",
            ),
            Case("nested-code-block", "void m() {\n    {\n        def a = 1\n    }\n}", "{\n        def a = 1\n    }"),
            Case("decimal-no-leading-zero", "def half = .5", ".5"),
            Case(
                "inner-class-new",
                "class A { class B { B(int n) {} } }\ndef b = new A().new B(4)",
                "new",
                occurrence = 1,
            ),
            Case(
                "intersection-cast-lambda",
                "def r = (Runnable & Serializable) () -> {}",
                "(Runnable & Serializable)",
            ),
            Case("var-multi-assignment", "var (x, y) = [1, 2]", "var"),
            Case("range-exclusive-left", "def a = 3<..5", "<.."),
            Case("range-exclusive-left", "def a = 0<..<3", "<..<"),
            Case("switch-arrow", "def x = 1\nswitch (x) { case 1 -> println 1 }", "->"),
            Case("switch-expression", "def x = 1\ndef y = switch (x) { case 1 -> 5; default -> 6 }", "switch"),
            Case("record", "record P(int x, int y) {}", "record"),
            Case("sealed", "sealed class A permits B {}\nfinal class B extends A {}", "sealed"),
            Case("non-sealed", "sealed interface S permits T {}\nnon-sealed interface T extends S {}", "non-sealed"),
            Case(
                "permits",
                "sealed class A permits B, C {}\nfinal class B extends A {}\nfinal class C extends A {}",
                "permits B, C",
            ),
        )
    }
}
