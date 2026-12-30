// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.highlight

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.DocumentHighlightKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI

class DocumentHighlightProviderTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var highlightProvider: DocumentHighlightProvider

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        highlightProvider = DocumentHighlightProvider(compilationService)
    }

    @Test
    fun `test highlight variable references in same scope`(): Unit = runTest {
        // Arrange
        val content = """
            def localVar = "test"
            println localVar
            def result = localVar + " suffix"
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content to build AST and symbol tables
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Find highlights for 'localVar' at its declaration (line 0, column 6)
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 6), // pointing at 'ocalVar' in declaration
        )

        // Assert
        assertEquals(3, highlights.size, "Should find declaration + 2 usages")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }
        assertEquals(1, writes.size, "Should find 1 write (declaration)")
        assertEquals(2, reads.size, "Should find 2 reads (usages)")
    }

    @Test
    fun `a position that does not name a symbol highlights nothing`(): Unit = runTest {
        val content = """
            class Service {
                void run() {
                    run()
                    // run
                    return
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///OffNameHighlight.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)
        fun at(line: Int, column: Int) = highlightProvider.provideHighlights(uri.toString(), Position(line, column))
            .map { it.range.start.line to it.range.start.character }

        assertEquals(emptyList<Pair<Int, Int>>(), at(2, 2), "indentation")
        assertEquals(emptyList<Pair<Int, Int>>(), at(3, 12), "the method's name in a comment")
        assertEquals(emptyList<Pair<Int, Int>>(), at(4, 10), "keyword return")
        assertEquals(emptyList<Pair<Int, Int>>(), at(0, 2), "keyword class")
        assertEquals(listOf(1 to 9, 2 to 8), at(1, 10).sortedBy { it.first }, "the method's name")
    }

    @Test
    fun `a class used as a type and a field name are still highlighted from their names`(): Unit = runTest {
        val content = """
            class Lib {}
            class Use {
                int count = 1
                Lib build(Lib input) {
                    count = count + 1
                    return input
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///NamedHighlights.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)
        fun at(line: Int, column: Int) = highlightProvider.provideHighlights(uri.toString(), Position(line, column))

        assertTrue(at(3, 5).isNotEmpty(), "a return type naming a class")
        assertEquals(3, at(2, 9).size, "a field name: its declaration and two uses")
    }

    @Test
    fun `test highlight with read and write classification`(): Unit = runTest {
        // Arrange
        val content = """
            def counter = 0
            counter = counter + 1
            println counter
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Find highlights for 'counter'
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 4),
        )

        // Assert
        assertEquals(4, highlights.size, "Should find 4 highlights for 'counter'")

        // Count writes (declaration + assignment) and reads
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }

        assertEquals(2, writes.size, "Should find 2 write highlights (declaration and assignment)")
        assertEquals(2, reads.size, "Should find 2 read highlights (RHS of assignment and println)")
    }

    @Test
    fun `test highlight with prefix and postfix operators`(): Unit = runTest {
        // Arrange
        val content = """
            def i = 0
            i++
            ++i
            println i
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Find highlights for 'i'
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 4),
        )

        // Assert
        assertEquals(4, highlights.size, "Should find 4 highlights for 'i'")

        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }

        // Expected writes:
        // 1. def i = 0
        // 2. i++
        // 3. ++i
        assertEquals(3, writes.size, "Should find 3 write highlights (declaration, postfix, prefix)")

        // Expected reads:
        // 1. println i
        assertEquals(1, reads.size, "Should find 1 read highlight (println)")
    }

    @Test
    fun `test highlight with compound assignments`(): Unit = runTest {
        // Arrange
        val content = """
            def x = 1
            x += 2
            x **= 3
            println x
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 4),
        )

        // Assert
        assertEquals(4, highlights.size, "Should find 4 highlights")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }

        // Writes: declaration, +=, **=
        assertEquals(3, writes.size, "Should find 3 writes")
        // Reads: println
        assertEquals(1, reads.size, "Should find 1 read")
    }

    @Test
    fun `test no highlights for position with no symbol`(): Unit = runTest {
        // Arrange
        val content = """
            def localVar = "test"
            println localVar
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Try to find highlights inside string literal
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 17), // inside "test" string
        )

        // Assert
        assertTrue(highlights.isEmpty(), "Should not find highlights inside string literal")
    }

    @Test
    fun `test highlights without compilation`() {
        // Act - Try to find highlights for a file that hasn't been compiled
        val highlights = highlightProvider.provideHighlights(
            "file:///unknown.groovy",
            Position(0, 0),
        )

        // Assert
        assertTrue(highlights.isEmpty(), "Should not find highlights without compilation")
    }

    @Test
    fun `test highlight method references`(): Unit = runTest {
        // Arrange
        val content = """
            def testMethod() {
                return "test"
            }

            testMethod()
            def result = testMethod()
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Find highlights for 'testMethod'
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 4),
        )

        // Assert
        assertEquals(3, highlights.size, "Should find declaration + 2 calls")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }
        // Method declarations are considered reads for now as they are not assignments,
        // but we might want to classify them as Write in the future.
        // Currently DocumentHighlightProvider.classifyHighlightKind returns Read for MethodNode.
        assertEquals(0, writes.size, "Method declaration and calls are currently classified as Read")
        assertEquals(3, reads.size, "Should find 3 reads (1 declaration + 2 calls)")
    }

    @Test
    fun `test highlight parameter references`(): Unit = runTest {
        // Arrange
        val content = """
            def testMethod(param) {
                println param
                return param + " suffix"
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Find highlights for 'param' parameter
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 15),
        )

        // Assert
        assertEquals(3, highlights.size, "Should find 1 declaration + 2 usages")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }
        assertEquals(1, writes.size, "Should find 1 write (parameter declaration)")
        assertEquals(2, reads.size, "Should find 2 reads (usages)")
    }

    @Test
    fun `test highlight parameter references with scoping`(): Unit = runTest {
        // Arrange
        val content = """
            def method1(param) {
                println param
            }
            def method2(param) {
                println param
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Find highlights for 'param' in method1
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(1, 12), // pointing at 'param' in println of method1
        )

        // Assert
        // Should find declaration (line 0) and usage (line 1) in method1
        // Should NOT find anything in method2 (lines 3, 4)
        assertEquals(2, highlights.size, "Should only find 2 highlights for method1's param")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }
        assertEquals(1, writes.size, "Should find 1 write (parameter declaration)")
        assertEquals(1, reads.size, "Should find 1 read (usage)")
        assertTrue(highlights.all { it.range.start.line <= 1 }, "All highlights should be in method1")
    }

    @Test
    fun `test highlight closure parameter references`(): Unit = runTest {
        // Arrange - closure has its own parameter scope separate from enclosing method
        val content = """
            def method(x) {
                def closure = { param ->
                    println param
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - highlight 'param' inside the closure (line 2, the println)
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(2, 16), // pointing at 'param' in println (0-indexed: line 2, col 16)
        )

        // Assert - should find declaration (line 1) and usage (line 2) within closure
        assertEquals(2, highlights.size, "Should find 2 highlights for closure param")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }
        assertEquals(1, writes.size, "Should find 1 write (parameter declaration)")
        assertEquals(1, reads.size, "Should find 1 read (usage)")
    }

    @Test
    fun `test highlight method parameter referenced inside closure`(): Unit = runTest {
        // Arrange - method parameter used inside a nested closure
        val content = """
            def method(x) {
                def closure = { println x }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - highlight 'x' inside the closure
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(1, 28), // pointing at 'x' in println inside closure
        )

        // Assert - should find declaration (line 0) and usage inside closure (line 1)
        assertEquals(2, highlights.size, "Should find 2 highlights for method param used in closure")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }
        assertEquals(1, writes.size, "Should find 1 write (parameter declaration)")
        assertEquals(1, reads.size, "Should find 1 read (usage inside closure)")
    }

    @Test
    fun `test highlight with bitwise compound assignments`(): Unit = runTest {
        // Arrange
        val content = """
            def flags = 0xFF
            flags &= 0x0F
            flags |= 0x10
            flags ^= 0x01
            println flags
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 4),
        )

        // Assert
        assertEquals(5, highlights.size, "Should find 5 highlights")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }

        // Writes: declaration, &=, |=, ^=
        assertEquals(4, writes.size, "Should find 4 writes (declaration + 3 bitwise assignments)")
        // Reads: println
        assertEquals(1, reads.size, "Should find 1 read")
    }

    @Test
    fun `test highlight with shift compound assignments`(): Unit = runTest {
        // Arrange
        val content = """
            def bits = 1
            bits <<= 2
            bits >>= 1
            println bits
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 4),
        )

        // Assert
        assertEquals(4, highlights.size, "Should find 4 highlights")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }

        // Writes: declaration, <<=, >>=
        assertEquals(3, writes.size, "Should find 3 writes (declaration + 2 shift assignments)")
        // Reads: println
        assertEquals(1, reads.size, "Should find 1 read")
    }

    @Test
    fun `test highlight field references`(): Unit = runTest {
        // Arrange
        val content = """
            class MyClass {
                def myField = "initial"
                
                def useField() {
                    println myField
                    myField = "updated"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Find highlights for 'myField' at declaration
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(1, 8),
        )

        // Assert
        assertFalse(highlights.isEmpty(), "Should find highlights for field")
    }

    @Test
    fun `test highlight class references`(): Unit = runTest {
        // Arrange
        val content = """
            class Person {
                String name
            }
            def p = new Person()
            Person other = null
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Find highlights for 'Person' class
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 6),
        )

        // Assert - Should find class declaration and usages
        assertFalse(highlights.isEmpty(), "Should find highlights for class")
    }

    @Test
    fun `test highlight at position zero`(): Unit = runTest {
        // Arrange - variable at very beginning of file
        val content = """def x = 1
println x"""

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - Position (0, 0) is the start of `def x = 1` (the DeclarationExpression for `x`)
        val highlights = highlightProvider.provideHighlights(uri.toString(), Position(0, 0))

        assertEquals(2, highlights.size, "Expected declaration and usage highlights for x from (0, 0)")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }
        assertEquals(listOf(Range(Position(0, 4), Position(0, 5))), writes.map { it.range })
        assertEquals(listOf(Range(Position(1, 8), Position(1, 9))), reads.map { it.range })
    }

    @Test
    fun `test no cross-file highlights`(): Unit = runTest {
        // Arrange - Compile two files with same variable name
        val uri1 = URI.create("file:///file1.groovy")
        val uri2 = URI.create("file:///file2.groovy")

        val content1 = """
            def sharedName = "file1"
            println sharedName
        """.trimIndent()

        val content2 = """
            def sharedName = "file2"
            println sharedName
        """.trimIndent()

        // Compile both files
        val result1 = compilationService.compile(uri1, content1)
        val result2 = compilationService.compile(uri2, content2)
        assertTrue(result1.isSuccess, "Compilation of file1 should succeed")
        assertTrue(result2.isSuccess, "Compilation of file2 should succeed")

        // Act - Find highlights for 'sharedName' in file1
        val highlights = highlightProvider.provideHighlights(
            uri1.toString(),
            Position(0, 4),
        )

        // Assert - Should only find 2 highlights (both in file1), not 4 (from both files)
        assertEquals(2, highlights.size, "Should only find highlights in current file, not cross-file")
    }

    @Test
    fun `test highlight for unresolvable symbol returns empty`(): Unit = runTest {
        // Arrange - Reference to undefined variable
        val content = """
            println undefinedVariable
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // Act - Try to find highlights for undefined variable
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 8),
        )

        // Assert - Should return empty list for unresolvable symbols
        assertTrue(highlights.isEmpty(), "Should return empty for unresolvable symbol")
    }

    @Test
    fun `test highlight with multiple assignment operators`(): Unit = runTest {
        // Arrange - Test various assignment operators together
        val content = """
            def v = 10
            v -= 2
            v *= 3
            v /= 2
            v %= 3
            println v
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act
        val highlights = highlightProvider.provideHighlights(
            uri.toString(),
            Position(0, 4),
        )

        // Assert
        assertEquals(6, highlights.size, "Should find 6 highlights")
        val writes = highlights.filter { it.kind == DocumentHighlightKind.Write }
        val reads = highlights.filter { it.kind == DocumentHighlightKind.Read }

        // Writes: declaration, -=, *=, /=, %=
        assertEquals(5, writes.size, "Should find 5 writes")
        // Reads: println
        assertEquals(1, reads.size, "Should find 1 read")
    }

    @Test
    fun `highlights cover only the identifier of a method declaration and its calls`(): Unit = runTest {
        val content = """
            def testMethod(a) {
                return "test"
            }

            testMethod(1)
            def result = testMethod(2)
        """.trimIndent()
        val uri = URI.create("file:///names.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)

        val highlights = highlightProvider.provideHighlights(uri.toString(), Position(0, 4))

        val ranges = highlights.map { it.range }.sortedBy { it.start.line }
        assertEquals(
            listOf(
                Range(Position(0, 4), Position(0, 14)),
                Range(Position(4, 0), Position(4, 10)),
                Range(Position(5, 13), Position(5, 23)),
            ),
            ranges,
        )
    }

    @Test
    fun `highlight ranges are UTF-16 columns after a supplementary character`(): Unit = runTest {
        val content = "def s = '\uD83D\uDE00'; def x = 1; println x"
        val uri = URI.create("file:///emoji.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)
        val declaration = content.indexOf("x = 1")

        val highlights = highlightProvider.provideHighlights(uri.toString(), Position(0, declaration))

        val columns = highlights.map { it.range.start.character }.sorted()
        assertEquals(listOf(declaration, content.lastIndexOf('x')), columns)
        assertTrue(highlights.all { it.range.end.character - it.range.start.character == 1 })
    }

    @Test
    fun `method highlight targets the name, not an annotation argument`(): Unit = runTest {
        val content = "@SuppressWarnings(value = 'unused') def value() { 1 }\n\nvalue()\ndef r = value()"
        val uri = URI.create("file:///annotated.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess, "Compilation should succeed")

        val declaration = content.indexOf("value()")
        val highlights = highlightProvider.provideHighlights(uri.toString(), Position(0, declaration + 1))
        assertTrue(
            highlights.any { it.range == Range(Position(0, declaration), Position(0, declaration + 5)) },
            "Highlights should include the method name: ${highlights.map { it.range }}",
        )
        assertFalse(highlights.any { it.range.start.line == 0 && it.range.start.character < declaration })
    }

    @Test
    fun `highlights include attribute field access and annotation usages`(): Unit = runTest {
        val attrContent = """
            class Box {
                private int count = 1
                int read() {
                    return this.@count
                }
            }
        """.trimIndent()
        val attrUri = URI.create("file:///attr.groovy")
        assertTrue(compilationService.compile(attrUri, attrContent).isSuccess)

        val fieldLine = attrContent.lines()[1]
        val fieldHighlights = highlightProvider.provideHighlights(
            attrUri.toString(),
            Position(1, fieldLine.indexOf("count")),
        )
        assertTrue(
            fieldHighlights.any { it.range.start.line == 3 },
            "Expected attribute access on line 3 to be highlighted: ${fieldHighlights.map { it.range }}",
        )

        val annoContent = """
            @interface MyAnno {}
            @MyAnno
            class Tagged {}
        """.trimIndent()
        val annoUri = URI.create("file:///anno.groovy")
        assertTrue(compilationService.compile(annoUri, annoContent).isSuccess)

        val annoHighlights = highlightProvider.provideHighlights(
            annoUri.toString(),
            Position(0, annoContent.indexOf("MyAnno")),
        )
        assertTrue(
            annoHighlights.any { it.range.start.line == 1 },
            "Expected @MyAnno usage on line 1 to be highlighted: ${annoHighlights.map { it.range }}",
        )
    }
}
