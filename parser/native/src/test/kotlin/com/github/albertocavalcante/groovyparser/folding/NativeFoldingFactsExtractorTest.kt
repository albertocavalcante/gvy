// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.folding

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.api.model.Position
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI
import java.util.concurrent.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NativeFoldingFactsExtractorTest {
    private val facade = GroovyParserFacade()

    @Test
    fun `extracts classes, methods, closures, imports, and comments`() {
        val source = """
            import java.util.List
            import java.util.Map

            /**
             * Docs
             */
            class Sample {
                // line comment
                void run() {
                    [1, 2].each {
                        println it
                    }
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///Sample.groovy")
        val parsed = facade.parse(ParseRequest(uri = uri, content = source))

        val facts = NativeFoldingFactsExtractor.extract(uri, source, parsed.astModel)

        assertEquals(2, facts.importRanges.size)
        assertTrue(facts.structuralRanges.any { it.start.line == 7 && it.end.line == 14 })
        assertTrue(facts.structuralRanges.any { it.start.line == 9 && it.end.line == 13 })
        assertTrue(facts.structuralRanges.any { it.start.line == 10 && it.end.line == 12 })
        assertTrue(facts.comments.any { it.isBlock && it.start == Position(4, 1) })
        assertTrue(facts.comments.any { !it.isBlock && it.text == "// line comment" })
    }

    @Test
    fun `retains proven block comments before malformed code and skips unterminated comments`() {
        val malformed = "/**\n * docs\n */\nclass Broken {\n def method( {\n"
        val uri = URI.create("file:///Broken.groovy")
        val parsed = facade.parse(ParseRequest(uri = uri, content = malformed))

        val facts = NativeFoldingFactsExtractor.extract(uri, malformed, parsed.astModel)
        assertTrue(facts.comments.any { it.isBlock && it.start == Position(1, 1) })

        val unterminated = "/**\n * no terminator\n"
        val unterminatedParsed = facade.parse(ParseRequest(uri = uri, content = unterminated))
        val unterminatedFacts = NativeFoldingFactsExtractor.extract(uri, unterminated, unterminatedParsed.astModel)
        assertTrue(unterminatedFacts.comments.none { it.isBlock })
    }

    @Test
    fun `cancellation during tokenization never becomes an empty success`() {
        val source = "/* docs\n comment */\n".repeat(100)
        val uri = URI.create("file:///Cancel.groovy")
        val parsed = facade.parse(ParseRequest(uri = uri, content = ""))
        var checks = 0

        assertThrows<CancellationException> {
            NativeFoldingFactsExtractor.extract(uri, source, parsed.astModel) {
                if (++checks == 3) throw CancellationException("cancelled")
            }
        }
    }
}
