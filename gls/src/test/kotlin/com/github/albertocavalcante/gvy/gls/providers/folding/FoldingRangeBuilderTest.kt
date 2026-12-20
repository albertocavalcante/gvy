// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.folding

import com.github.albertocavalcante.groovyparser.GroovyParser
import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.api.model.CommentFact
import com.github.albertocavalcante.groovyparser.api.model.DocumentFoldingFacts
import com.github.albertocavalcante.groovyparser.api.model.Position
import com.github.albertocavalcante.groovyparser.api.model.Range
import com.github.albertocavalcante.groovyparser.folding.CoreFoldingFactsExtractor
import com.github.albertocavalcante.groovyparser.folding.NativeFoldingFactsExtractor
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.eclipse.lsp4j.FoldingRangeKind
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI
import java.util.concurrent.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FoldingRangeBuilderTest {
    @Test
    fun `response limits keep earliest valid folds deterministic`() {
        val count = FoldingRangeBuilder.MAX_FOLDING_RANGES + 3
        val source = "x\n".repeat(count * 2 + 1)
        val structuralRanges = (0 until count).map { line ->
            Range(
                start = Position(line = line * 2 + 1, column = 1),
                end = Position(line = line * 2 + 3, column = 1),
            )
        }
        val facts = DocumentFoldingFacts(structuralRanges = structuralRanges.reversed())
        val ranges = FoldingRangeBuilder(TextIndex(source), facts).build {}
        assertEquals(FoldingRangeBuilder.MAX_FOLDING_RANGES, ranges.size)
        assertEquals(0, ranges.first().startLine)
        assertTrue(ranges.zipWithNext().all { (left, right) -> left.startLine < right.startLine })
        assertTrue(ranges.all { it.endLine > it.startLine && it.endLine < count * 2 + 1 })
    }

    @Test
    fun `cancellation during builder projection never becomes an empty success`() {
        var checks = 0
        val source = "/* docs\n comment */\n".repeat(10)
        val comments = (0 until 10).map { index ->
            CommentFact(
                start = Position(line = index * 2 + 1, column = 1),
                text = "/* docs\n comment */",
                isBlock = true,
            )
        }
        assertThrows<CancellationException> {
            FoldingRangeBuilder(TextIndex(source), DocumentFoldingFacts(comments = comments)).build {
                if (++checks == 3) throw CancellationException("cancelled")
            }
        }
    }

    @Test
    fun `unsorted comments still group adjacent imports cleanly`() {
        val source = """
            import java.util.List
            // middle comment
            import java.util.Map
            /**
             * Docs
             */
            class Sample {}
        """.trimIndent()
        val facts = DocumentFoldingFacts(
            importRanges = listOf(
                Range(Position(1, 1), Position(1, 22)),
                Range(Position(3, 1), Position(3, 21)),
            ),
            comments = listOf(
                CommentFact(Position(4, 1), "/**\n * Docs\n */", isBlock = true),
                CommentFact(Position(2, 1), "// middle comment", isBlock = false),
            ),
        )
        val ranges = buildFoldingRanges(source, facts) {}
        assertTrue(ranges.any { it.kind == FoldingRangeKind.Imports && it.startLine == 0 && it.endLine == 2 })
        assertTrue(ranges.any { it.kind == FoldingRangeKind.Comment && it.startLine == 3 && it.endLine == 5 })
    }

    @Test
    fun `native and core extractors feed the same compiler-free folding builder`() {
        val source = """
            import java.util.List
            import java.util.Map

            /**
             * Sample docs.
             */
            class Sample {
                void run() {
                    println 1
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///ParitySample.groovy")
        val nativeResult = GroovyParserFacade().parse(ParseRequest(uri = uri, content = source))
        val nativeFacts = NativeFoldingFactsExtractor.extract(uri, source, nativeResult.astModel)
        val nativeFolds = buildFoldingRanges(source, nativeFacts) {}

        val coreUnit = GroovyParser().parse(source).result.orElseThrow()
        val coreFacts = CoreFoldingFactsExtractor.extract(coreUnit, source)
        val coreFolds = buildFoldingRanges(source, coreFacts) {}

        assertEquals(nativeFolds, coreFolds)
        assertTrue(coreFolds.any { it.kind == FoldingRangeKind.Imports && it.startLine == 0 && it.endLine == 1 })
        assertTrue(coreFolds.any { it.kind == FoldingRangeKind.Comment && it.startLine == 3 && it.endLine == 5 })
        assertTrue(coreFolds.any { it.kind == FoldingRangeKind.Region && it.startLine == 6 && it.endLine == 9 })
        assertTrue(coreFolds.any { it.kind == FoldingRangeKind.Region && it.startLine == 7 && it.endLine == 8 })
    }

    @Test
    fun `native and core extractors agree on emoji-prefixed block comments`() {
        val source = "def x = \"😀\" /* block\n * comment */\nclass Sample {}\n"
        val uri = URI.create("file:///EmojiComment.groovy")
        val nativeResult = GroovyParserFacade().parse(ParseRequest(uri = uri, content = source))
        val nativeFolds = buildFoldingRanges(
            source,
            NativeFoldingFactsExtractor.extract(uri, source, nativeResult.astModel),
        ) {}

        val coreUnit = GroovyParser().parse(source).result.orElseThrow()
        val coreFolds = buildFoldingRanges(
            source,
            CoreFoldingFactsExtractor.extract(coreUnit, source),
        ) {}

        assertEquals(nativeFolds, coreFolds)
        assertTrue(coreFolds.any { it.kind == FoldingRangeKind.Comment && it.startLine == 0 && it.endLine == 1 })
    }
}
