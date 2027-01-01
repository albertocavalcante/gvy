// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DocExtractorTest {

    private fun lineOf(source: String, contains: String): Int {
        val idx = source.lines().indexOfFirst { it.contains(contains) }
        require(idx >= 0) { "Could not find line containing '$contains'" }
        return idx + 1 // Groovy AST is 1-based
    }

    @Test
    fun `extracts simple summary from groovydoc`() {
        val source = """
            package com.example

            /**
             * This is a simple class.
             */
            class SimpleClass {
            }
        """.trimIndent()

        // Create a dummy node to match the class name
        val node = ClassNode("SimpleClass", 0, null)
        node.lineNumber = lineOf(source, "class SimpleClass")
        val doc = DocExtractor.extractDocumentation(source, node)

        assertEquals("This is a simple class", doc.summary)
        assertTrue(doc.isNotEmpty())
    }

    @Test
    fun `extracts method documentation with params and return`() {
        val source = """
            /**
             * Calculates the sum of two numbers.
             * This method adds a and b together.
             *
             * @param a the first number
             * @param b the second number
             * @return the sum of a and b
             */
            def add(int a, int b) {
                return a + b
            }
        """.trimIndent()

        // Create a dummy method node
        val params = arrayOf(
            Parameter(ClassHelper.int_TYPE, "a"),
            Parameter(ClassHelper.int_TYPE, "b"),
        )
        val classNode = ClassNode("Script", 0, null)
        val node = MethodNode("add", 0, ClassHelper.dynamicType(), params, null, BlockStatement())
        node.declaringClass = classNode
        node.lineNumber = lineOf(source, "def add")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertEquals("Calculates the sum of two numbers", doc.summary)
        assertTrue(doc.description.contains("This method adds a and b together"))
        assertEquals(2, doc.params.size)
        assertEquals("the first number", doc.params["a"])
        assertEquals("the second number", doc.params["b"])
        assertEquals("the sum of a and b", doc.returnDoc)
    }

    @Test
    fun `extracts documentation with throws and deprecated`() {
        val source = """
            /**
             * Old method that throws exceptions.
             *
             * @param input the input string
             * @throws IllegalArgumentException if input is null
             * @throws IOException if I/O error occurs
             * @deprecated Use newMethod instead
             */
            void oldMethod(String input) {
            }
        """.trimIndent()

        val params = arrayOf(Parameter(ClassHelper.STRING_TYPE, "input"))
        val classNode = ClassNode("Script", 0, null)
        val node = MethodNode("oldMethod", 0, ClassHelper.VOID_TYPE, params, null, BlockStatement())
        node.declaringClass = classNode
        node.lineNumber = lineOf(source, "void oldMethod")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertEquals("Old method that throws exceptions", doc.summary)
        assertEquals(2, doc.throws.size)
        assertTrue(doc.throws.containsKey("IllegalArgumentException"))
        assertTrue(doc.throws.containsKey("IOException"))
        assertTrue(doc.deprecated.contains("Use newMethod instead"))
    }

    @Test
    fun `extracts summary description and every standard tag`() {
        val source = """
            /**
             * Does the thing. It really
             * does.
             *
             * @param a the first
             * @param b the second
             * @return the result
             * @throws IOException if broken
             * @exception IllegalStateException when bad
             * @since 1.2
             * @author Someone
             * @deprecated use other
             * @see Other
             */
            def work(a, b) {
                return a
            }
        """.trimIndent()

        val params = arrayOf(
            Parameter(ClassHelper.OBJECT_TYPE, "a"),
            Parameter(ClassHelper.OBJECT_TYPE, "b"),
        )
        val classNode = ClassNode("Script", 0, null)
        val node = MethodNode("work", 0, ClassHelper.dynamicType(), params, null, BlockStatement())
        node.declaringClass = classNode
        node.lineNumber = lineOf(source, "def work")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertEquals("Does the thing", doc.summary)
        assertEquals("Does the thing. It really\ndoes.", doc.description)
        assertEquals(mapOf("a" to "the first", "b" to "the second"), doc.params)
        assertEquals("the result", doc.returnDoc)
        assertEquals(
            mapOf("IOException" to "if broken", "IllegalStateException" to "when bad"),
            doc.throws,
        )
        assertEquals("1.2", doc.since)
        assertEquals("Someone", doc.author)
        assertEquals("use other", doc.deprecated)
        assertEquals(listOf("Other"), doc.see)
    }

    @Test
    fun `returns empty documentation for blank doc comment`() {
        val source = """
            /**
             *
             */
            class BlankDocClass {
            }
        """.trimIndent()

        val node = ClassNode("BlankDocClass", 0, null)
        node.lineNumber = lineOf(source, "class BlankDocClass")
        val doc = DocExtractor.extractDocumentation(source, node)

        assertTrue(doc.isEmpty())
    }

    @Test
    fun `returns empty documentation when no doc comment exists`() {
        val source = """
            package com.example
            
            class NoDocClass {
                def method() {
                    return 42
                }
            }
        """.trimIndent()

        val node = ClassNode("NoDocClass", 0, null)
        node.lineNumber = lineOf(source, "class NoDocClass")
        val doc = DocExtractor.extractDocumentation(source, node)

        assertTrue(doc.isEmpty())
        assertEquals("", doc.summary)
    }

    @Test
    fun `handles documentation with annotations before method`() {
        val source = """
            /**
             * Annotated method with documentation.
             *
             * @param name the name parameter
             * @return a greeting string
             */
            @Override
            @Deprecated
            String greet(String name) {
                return "Hello"
            }
        """.trimIndent()

        val params = arrayOf(Parameter(ClassHelper.STRING_TYPE, "name"))
        val classNode = ClassNode("Script", 0, null)
        val node = MethodNode("greet", 0, ClassHelper.STRING_TYPE, params, null, BlockStatement())
        node.declaringClass = classNode
        node.lineNumber = lineOf(source, "String greet")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertEquals("Annotated method with documentation", doc.summary)
        assertEquals("the name parameter", doc.params["name"])
        assertEquals("a greeting string", doc.returnDoc)
    }

    @Test
    fun `returns empty documentation when node not found`() {
        val source = """
            class Test {
            }
        """.trimIndent()

        val node = ClassNode("NonExistentClass", 0, null)
        val doc = DocExtractor.extractDocumentation(source, node)

        assertTrue(doc.isEmpty())
    }

    @Test
    fun `does not treat glob string on previous line as doc comment`() {
        val source = """
            class BuildConfig {
                def sources = 'src/**/*.groovy'
                def output = 'build/out'
            }
        """.trimIndent()

        val unit = CompilationUnit()
        unit.addSource("BuildConfig.groovy", source)
        unit.compile(Phases.CONVERSION)
        val clazz = unit.ast.modules.single().classes.single { it.name == "BuildConfig" }
        val outputField = clazz.getField("output")

        val doc = DocExtractor.extractDocumentation(source, outputField)

        assertTrue(doc.isEmpty(), "Expected no doc for output, got: $doc")
    }

    @Test
    fun `keeps same-line doc comment for its declaration without leaking to next line`() {
        val source = """
            class Release {
                /** Name of the release. */ String title
                String owner
            }
        """.trimIndent()

        val unit = CompilationUnit()
        unit.addSource("Release.groovy", source)
        unit.compile(Phases.CONVERSION)
        val clazz = unit.ast.modules.single().classes.single { it.name == "Release" }
        val titleField = clazz.getField("title")
        val ownerField = clazz.getField("owner")

        val titleDoc = DocExtractor.extractDocumentation(source, titleField)
        val ownerDoc = DocExtractor.extractDocumentation(source, ownerField)

        assertEquals("Name of the release", titleDoc.summary)
        assertTrue(ownerDoc.isEmpty(), "Expected no doc for owner, got: $ownerDoc")
    }

    @Test
    fun `does not treat trailing block comment on previous code line as doc comment`() {
        val source = """
            class Example {
                /** Earlier doc. */
                String first
                String second /* inline note */
                String third
            }
        """.trimIndent()

        val unit = CompilationUnit()
        unit.addSource("Example.groovy", source)
        unit.compile(Phases.CONVERSION)
        val clazz = unit.ast.modules.single().classes.single { it.name == "Example" }
        val thirdField = clazz.getField("third")

        val thirdDoc = DocExtractor.extractDocumentation(source, thirdField)

        assertTrue(thirdDoc.isEmpty(), "Expected no doc for third, got: $thirdDoc")
    }

    @Test
    fun `extracts single-line triple-slash markdown doc comment`() {
        val source = """
            /// Computes the total price.
            def total() { 42 }
        """.trimIndent()

        val node = MethodNode("total", 0, ClassHelper.dynamicType(), emptyArray(), null, BlockStatement())
        node.lineNumber = lineOf(source, "def total")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertEquals("Computes the total price", doc.summary)
        assertEquals("Computes the total price.", doc.description)
    }

    @Test
    fun `extracts multi-line triple-slash markdown doc preserving lists and fenced code blocks`() {
        val source = """
            /// Formats a greeting for the user.
            ///
            /// Features:
            /// - Supports Markdown lists
            ///   - Nested bullet indentation is preserved
            ///
            /// ```groovy
            /// @CompileStatic
            /// def example() {
            ///     println "hi"
            /// }
            /// ```
            class Greeter {}
        """.trimIndent()

        val node = ClassNode("Greeter", 0, null)
        node.lineNumber = lineOf(source, "class Greeter")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertEquals("Formats a greeting for the user", doc.summary)
        assertTrue(doc.description.contains("- Supports Markdown lists\n  - Nested bullet indentation is preserved"))
        assertTrue(doc.description.contains("```groovy\n@CompileStatic\ndef example() {\n    println \"hi\"\n}\n```"))
    }

    @Test
    fun `extracts triple-slash markdown doc with standard block tags and annotations`() {
        val source = """
            /// Greets a caller by name.
            ///
            /// @param name the caller name
            /// @return the formatted greeting
            /// @throws IllegalArgumentException when name is blank
            /// @since 6.0
            /// @author Ada
            /// @deprecated Use greetV2 instead
            /// @see Greeter#greetV2
            @CompileStatic
            String greet(String name) {
                return "Hello " + name
            }
        """.trimIndent()

        val params = arrayOf(Parameter(ClassHelper.STRING_TYPE, "name"))
        val node = MethodNode("greet", 0, ClassHelper.STRING_TYPE, params, null, BlockStatement())
        node.lineNumber = lineOf(source, "String greet")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertEquals("Greets a caller by name", doc.summary)
        assertEquals("the caller name", doc.params["name"])
        assertEquals("the formatted greeting", doc.returnDoc)
        assertEquals("when name is blank", doc.throws["IllegalArgumentException"])
        assertEquals("6.0", doc.since)
        assertEquals("Ada", doc.author)
        assertEquals("Use greetV2 instead", doc.deprecated)
        assertEquals(listOf("Greeter#greetV2"), doc.see)
    }

    @Test
    fun `ignores quadruple-slash decorative divider comments even when followed by real triple-slash docs`() {
        val sourceOnlyDivider = """
            //// ====================================
            //// Section Header
            //// ====================================
            class DividerIgnored {}
        """.trimIndent()
        val onlyNode = ClassNode("DividerIgnored", 0, null)
        onlyNode.lineNumber = lineOf(sourceOnlyDivider, "class DividerIgnored")
        assertTrue(DocExtractor.extractDocumentation(sourceOnlyDivider, onlyNode).isEmpty())

        val sourceWithDocBelowDivider = """
            //// ====================================
            //// Decorative Divider
            /// Real doc immediately below divider.
            class BelowDivider {}
        """.trimIndent()
        val belowNode = ClassNode("BelowDivider", 0, null)
        belowNode.lineNumber = lineOf(sourceWithDocBelowDivider, "class BelowDivider")
        val doc = DocExtractor.extractDocumentation(sourceWithDocBelowDivider, belowNode)
        assertEquals("Real doc immediately below divider", doc.summary)
        assertEquals("Real doc immediately below divider.", doc.description)
    }

    @Test
    fun `triple-slash doc keeps at-param inside fenced code blocks and handles CRLF and compact prefix`() {
        val sourceWithFence = (
            "///Summary without leading space.\r\n" +
                "///\r\n" +
                "///```groovy\r\n" +
                "///@param notATag inside code fence\r\n" +
                "///@return also not a tag\r\n" +
                "///```\r\n" +
                "///\r\n" +
                "///@param realParam actual parameter doc\r\n" +
                "///@return actual return doc\r\n" +
                "String work(String realParam) { realParam }"
            )

        val params = arrayOf(Parameter(ClassHelper.STRING_TYPE, "realParam"))
        val node = MethodNode("work", 0, ClassHelper.STRING_TYPE, params, null, BlockStatement())
        node.lineNumber = lineOf(sourceWithFence, "String work")

        val doc = DocExtractor.extractDocumentation(sourceWithFence, node)

        assertEquals("Summary without leading space", doc.summary)
        assertTrue(doc.description.contains("@param notATag inside code fence"), doc.description)
        assertTrue(doc.description.contains("@return also not a tag"), doc.description)
        assertEquals(mapOf("realParam" to "actual parameter doc"), doc.params)
        assertEquals("actual return doc", doc.returnDoc)
    }

    @Test
    fun `triple-slash doc preserves inline tags in code regions and preserves multiline block-tag formatting`() {
        val source = """
            /// Demonstrates `{@code literal}` and {@code expanded}.
            ///
            /// ```groovy
            /// // {@code keepInsideFence}
            /// ```
            ///
            /// @param spec structured specification:
            /// - first item
            ///   - nested item
            /// ```groovy
            /// @return not a separate tag
            /// ```
            /// @return formatted output
            String render(String spec) { spec }
        """.trimIndent()

        val params = arrayOf(Parameter(ClassHelper.STRING_TYPE, "spec"))
        val node = MethodNode("render", 0, ClassHelper.STRING_TYPE, params, null, BlockStatement())
        node.lineNumber = lineOf(source, "String render")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertTrue(doc.description.contains("`{@code literal}`"), doc.description)
        assertTrue(doc.description.contains("`expanded`"), doc.description)
        assertTrue(doc.description.contains("// {@code keepInsideFence}"), doc.description)
        val specDoc = doc.params["spec"].orEmpty()
        assertTrue(specDoc.contains("- first item\n  - nested item"), specDoc)
        assertTrue(specDoc.contains("@return not a separate tag"), specDoc)
        assertEquals("formatted output", doc.returnDoc)
    }

    @Test
    fun `triple-slash doc tracks fence opened on block-tag line and ignores tags inside HTML comments`() {
        val source = """
            /// <!--
            /// @param ghost must not be parsed as a param
            /// -->
            /// Real description.
            ///
            /// @param payload ```groovy
            /// @return fake return inside fence opened on param line
            /// ```
            /// @return real return doc
            String send(String payload) { payload }
        """.trimIndent()

        val params = arrayOf(Parameter(ClassHelper.STRING_TYPE, "payload"))
        val node = MethodNode("send", 0, ClassHelper.STRING_TYPE, params, null, BlockStatement())
        node.lineNumber = lineOf(source, "String send")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertTrue("ghost" !in doc.params, "Commented @param must not be parsed: ${doc.params}")
        val payloadDoc = doc.params["payload"].orEmpty()
        assertTrue(payloadDoc.contains("@return fake return inside fence"), payloadDoc)
        assertEquals("real return doc", doc.returnDoc)
    }

    @Test
    fun `block groovydoc preserves inline tags inside backtick code spans`() {
        val source = """
            /**
             * Uses `{@code raw}` literally and {@code active} rendered.
             */
            class BlockCodePreserve {}
        """.trimIndent()

        val node = ClassNode("BlockCodePreserve", 0, null)
        node.lineNumber = lineOf(source, "class BlockCodePreserve")

        val doc = DocExtractor.extractDocumentation(source, node)

        assertTrue(doc.description.contains("`{@code raw}`"), doc.description)
        assertTrue(doc.description.contains("`active`"), doc.description)
    }
}
