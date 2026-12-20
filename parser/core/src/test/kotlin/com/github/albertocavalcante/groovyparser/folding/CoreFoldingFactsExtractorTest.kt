// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.folding

import com.github.albertocavalcante.groovyparser.GroovyParser
import com.github.albertocavalcante.groovyparser.Position
import com.github.albertocavalcante.groovyparser.Range
import com.github.albertocavalcante.groovyparser.ast.BlockComment
import com.github.albertocavalcante.groovyparser.ast.CompilationUnit
import com.github.albertocavalcante.groovyparser.ast.ImportDeclaration
import com.github.albertocavalcante.groovyparser.ast.LineComment
import com.github.albertocavalcante.groovyparser.ast.body.ClassDeclaration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.github.albertocavalcante.groovyparser.api.model.Position as ApiPosition

class CoreFoldingFactsExtractorTest {

    @Test
    fun `extracts folding facts from a manually constructed compiler-free CompilationUnit`() {
        val source = listOf(
            "import java.util.List",
            "// keep",
            "/* block",
            " * comment */",
            "class Demo {",
            "}",
        ).joinToString("\n")

        val unit = CompilationUnit()
        val importDecl = ImportDeclaration("java.util.List").apply {
            range = Range(Position(1, 1), Position(1, 22))
        }
        val classDecl = ClassDeclaration("Demo").apply {
            range = Range(Position(5, 1), Position(6, 2))
            setComment(BlockComment("block\n * comment", Range(Position(3, 1), Position(4, 14))))
        }
        unit.addImport(importDecl)
        unit.addType(classDecl)
        unit.addOrphanComment(LineComment("keep", Range(Position(2, 1), Position(2, 8))))

        val facts = CoreFoldingFactsExtractor.extract(unit, source)

        assertEquals(1, facts.importRanges.size)
        assertEquals(1, facts.structuralRanges.size)
        assertEquals(5, facts.structuralRanges.single().start.line)
        assertEquals(6, facts.structuralRanges.single().end.line)
        assertTrue(facts.comments.any { it.isBlock && it.start == ApiPosition(3, 1) })
        assertTrue(facts.comments.any { !it.isBlock && it.text == "// keep" })
    }

    @Test
    fun `extracts folding facts from parsed Groovy source and skips script wrappers`() {
        val source = """
            import java.util.List

            /**
             * Docs
             */
            class Greeter {
                void greet() {
                    println "hi"
                }
            }
        """.trimIndent()
        val unit = GroovyParser().parse(source).result.orElseThrow()

        val facts = CoreFoldingFactsExtractor.extract(unit, source)

        assertEquals(1, facts.importRanges.size)
        assertTrue(facts.structuralRanges.any { it.start.line == 6 && it.end.line == 10 })
        assertTrue(facts.structuralRanges.any { it.start.line == 7 && it.end.line == 9 })
        assertTrue(facts.comments.any { it.isBlock && it.start == ApiPosition(3, 1) })

        val scriptSource = "println 'hello'\nprintln 'world'\n"
        val scriptUnit = GroovyParser().parse(scriptSource).result.orElseThrow()
        val scriptFacts = CoreFoldingFactsExtractor.extract(scriptUnit, scriptSource)
        assertTrue(scriptFacts.structuralRanges.none { it.start.line == 1 && it.end.line == 2 })
    }

    @Test
    fun `emits LF-only code-point positions after supplementary characters and bare CR`() {
        val emojiSource = "def x = \"😀\" /* block\n * comment */"
        val emojiUnit = CompilationUnit()
        // UTF-16 range: 'def x = "😀" ' is 13 UTF-16 chars, so '/*' starts at UTF-16 col 14 (code-point col 13).
        emojiUnit.addOrphanComment(BlockComment("block\n * comment", Range(Position(1, 14), Position(2, 14))))

        val emojiFacts = CoreFoldingFactsExtractor.extract(emojiUnit, emojiSource)
        assertEquals(1, emojiFacts.comments.size)
        assertEquals(ApiPosition(line = 1, column = 13), emojiFacts.comments.single().start)
        assertTrue(emojiFacts.comments.single().isBlock)

        val bareCrSource = "// head\r/* a\r * b */"
        val bareCrUnit = CompilationUnit()
        // Line 3 (" * b */") is 7 chars, so exclusive 1-based end column is 8.
        bareCrUnit.addOrphanComment(BlockComment("a\r * b", Range(Position(2, 1), Position(3, 8))))

        val bareCrFacts = CoreFoldingFactsExtractor.extract(bareCrUnit, bareCrSource)
        assertEquals(1, bareCrFacts.comments.size)
        // LF-only line 1, after "// head\r" (8 code points) => column 9.
        assertEquals(ApiPosition(line = 1, column = 9), bareCrFacts.comments.single().start)
        assertEquals("/* a\r * b */", bareCrFacts.comments.single().text)
    }

    @Test
    fun `cancellation propagates during AST walk`() {
        val unit = CompilationUnit()
        unit.addType(ClassDeclaration("A"))
        unit.addType(ClassDeclaration("B"))
        var checks = 0

        assertThrows<CancellationException> {
            CoreFoldingFactsExtractor.extract(unit, "") {
                if (++checks == 2) throw CancellationException("cancelled")
            }
        }
    }
}
