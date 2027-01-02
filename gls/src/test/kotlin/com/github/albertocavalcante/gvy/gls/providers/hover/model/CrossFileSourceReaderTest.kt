// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrossFileSourceReaderTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `fails closed without roots, rejects symlinks, and enforces workspace confinement`(): Unit = runTest {
        val allowedRoot = tempDir.resolve("workspace")
        val outsideRoot = tempDir.resolve("outside")
        Files.createDirectories(allowedRoot)
        Files.createDirectories(outsideRoot)

        val secretFile = outsideRoot.resolve("Secret.groovy")
        Files.writeString(secretFile, "/** Outside secret. */\nclass Secret {}", Charsets.UTF_8)
        val insideFile = allowedRoot.resolve("Inside.groovy")
        Files.writeString(insideFile, "/** Inside doc. */\nclass Inside {}", Charsets.UTF_8)

        val documents = DocumentProvider()
        assertNull(
            CrossFileSourceReader.read(insideFile.toUri().toString(), documents, emptyList()),
            "Disk fallback must fail closed when allowedRoots is empty",
        )
        documents.put(insideFile.toUri(), "/// Open buffer doc.\nclass Inside {}")
        assertNotNull(CrossFileSourceReader.read(insideFile.toUri().toString(), documents, emptyList()))
        documents.remove(insideFile.toUri())

        assertNull(CrossFileSourceReader.read(secretFile.toUri().toString(), documents, listOf(allowedRoot)))

        val symlinkFile = allowedRoot.resolve("Linked.groovy")
        val symlinkCreated = try {
            Files.createSymbolicLink(symlinkFile, secretFile)
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IOException) {
            false
        }
        Assumptions.assumeTrue(symlinkCreated, "Platform does not permit creating symlinks")
        assertNull(CrossFileSourceReader.read(symlinkFile.toUri().toString(), documents, listOf(allowedRoot)))
    }

    @Test
    fun `matches shifted methods by enclosing class and JVM array descriptors and declines ambiguity`() {
        val multiClassBuffer = """
            class Alpha {
                /** Alpha greet doc. */
                String greet(int[] values) { "" }
            }
            class Beta {
                /** Beta greet doc. */
                String greet(int[] values) { "" }
            }
        """.trimIndent()
        val betaOnly = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = multiClassBuffer,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "greet",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("[I"),
                enclosingClassName = "Beta",
            ),
        )
        assertEquals("Beta greet doc", betaOnly.summary)

        val ambiguousWithoutOwner = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = multiClassBuffer,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "greet",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("[I"),
            ),
        )
        assertTrue(ambiguousWithoutOwner.isEmpty(), "Ambiguous shifted matches must be declined")
    }

    @Test
    fun `resolves nested classes and imported simple types without def wildcarding`() {
        val nestedAndImported = """
            import java.util.List

            class Outer {
                /** Nested inner class doc. */
                static class Inner {
                    /** Dynamic overload. */
                    void accept(def value) {}

                    /** List overload. */
                    void accept(List items) {}
                }
            }
        """.trimIndent()
        val nestedClassDoc = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = nestedAndImported,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "Inner",
                isType = true,
                isMethod = false,
                enclosingClassName = "Outer",
            ),
        )
        assertEquals("Nested inner class doc", nestedClassDoc.summary)

        val listOverloadDoc = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = nestedAndImported,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "accept",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("java.util.List"),
                enclosingClassName = "Outer\$Inner",
            ),
        )
        assertEquals("List overload", listOverloadDoc.summary)

        val stringMissing = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = nestedAndImported,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "accept",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
                enclosingClassName = "Outer\$Inner",
            ),
        )
        assertTrue(stringMissing.isEmpty(), "Untyped def must not match typed String overload")
    }

    @Test
    fun `extracts docs after unbalanced slashy and dollar-slashy braces independently`() {
        val cases = listOf(
            "slashy-open" to "def r = s =~ /\\{(\\w+)/",
            "slashy-close" to "def r = s =~ /foo}/",
            "dollar-slashy-open" to "def r = \$/\\{(\\w+)/\$",
            "dollar-slashy-close" to "def r = \$/foo}/\$",
        )
        for ((label, regexLine) in cases) {
            val source = """
                class TemplateHelper {
                    String parse(String s) {
                        $regexLine
                        return r.toString()
                    }

                    /** Member declared after unbalanced regex brace. */
                    String after() { "ok" }
                }

                /** Class declared after a class containing an unbalanced regex brace. */
                class TrailingClass {}
            """.trimIndent()

            val afterDoc = CrossFileSourceReader.extractAtLineOrShifted(
                sourceText = source,
                lineNumber = 1,
                columnNumber = 1,
                descriptor = DeclarationLookupDescriptor(
                    simpleName = "after",
                    isType = false,
                    isMethod = true,
                    parameterCount = 0,
                    enclosingClassName = "TemplateHelper",
                ),
            )
            assertEquals("Member declared after unbalanced regex brace", afterDoc.summary, label)

            val trailingClassDoc = CrossFileSourceReader.extractAtLineOrShifted(
                sourceText = source,
                lineNumber = 1,
                columnNumber = 1,
                descriptor = DeclarationLookupDescriptor(
                    simpleName = "TrailingClass",
                    isType = true,
                    isMethod = false,
                ),
            )
            assertEquals(
                "Class declared after a class containing an unbalanced regex brace",
                trailingClassDoc.summary,
                label,
            )
        }
    }

    @Test
    fun `ignores GString interpolation tokens when matching field declarations`() {
        val source = """
            class Greeting {
                String label = "${'$'}first ${'$'}last"

                /** Actual last field doc. */
                String last = "Doe"
            }
        """.trimIndent()

        val lastDoc = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = source,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "last",
                isType = false,
                isMethod = false,
                enclosingClassName = "Greeting",
            ),
        )
        assertEquals("Actual last field doc", lastDoc.summary)
    }

    @Test
    fun `extracts docs for methods with list, map, and closure default values containing commas`() {
        val source = """
            class DefaultsHelper {
                /** Formats options with list, map, and closure defaults. */
                void opts(
                    String a,
                    List b = [1, 2],
                    Map m = [a: 1, b: 2],
                    Closure fn = { x, y -> x < y }
                ) {}
            }
        """.trimIndent()

        val optsDoc = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = source,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "opts",
                isType = false,
                isMethod = true,
                parameterCount = 4,
                parameterTypes = listOf("java.lang.String", "java.util.List", "java.util.Map", "groovy.lang.Closure"),
                enclosingClassName = "DefaultsHelper",
            ),
        )
        assertEquals("Formats options with list, map, and closure defaults", optsDoc.summary)
    }

    @Test
    fun `handles top-level comparison or shift defaults and parameterized parameter annotations`() {
        val source = """
            class OperatorDefaults {
                /** Comparison default. */
                void compare(boolean ok = a < b, String name) {}

                /** Bit-shift default. */
                void shift(int mask = 1 << 4, String name) {}

                /** Spaceship default. */
                void order(int c = a <=> b, String name) {}

                /** Generic constructor call default. */
                void configure(Map opts = new HashMap<String, Integer>(), String name) {}

                /** Generic static call default. */
                void emptyMap(Map opts = Collections.<String, Integer>emptyMap(), String name) {}

                /** Annotated parameter with equals inside annotation arguments. */
                void annotated(@RequestParam(value = "id") String id, int count = 1) {}
            }
        """.trimIndent()

        fun lookup(method: String, types: List<String>) = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = source,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = method,
                isType = false,
                isMethod = true,
                parameterCount = types.size,
                parameterTypes = types,
                enclosingClassName = "OperatorDefaults",
            ),
        )

        assertEquals("Comparison default", lookup("compare", listOf("boolean", "java.lang.String")).summary)
        assertEquals("Bit-shift default", lookup("shift", listOf("int", "java.lang.String")).summary)
        assertEquals("Spaceship default", lookup("order", listOf("int", "java.lang.String")).summary)
        assertEquals(
            "Generic constructor call default",
            lookup("configure", listOf("java.util.Map", "java.lang.String")).summary,
        )
        assertEquals(
            "Generic static call default",
            lookup("emptyMap", listOf("java.util.Map", "java.lang.String")).summary,
        )
        assertEquals(
            "Annotated parameter with equals inside annotation arguments",
            lookup("annotated", listOf("java.lang.String", "int")).summary,
        )
    }

    @Test
    fun `handles spaced generic constructor defaults and TYPE_USE annotations inside generics`() {
        val source = """
            class TypeUseAndSpacedGenerics {
                /** Spaced generic constructor call default. */
                void configure(Map opts = new HashMap <String, Integer>(), String name) {}

                /** Type-use annotation without args inside generic type argument. */
                void accept(Map<String, @Nullable Object> values, int count) {}

                /** Parameterized type-use annotation inside generic wildcard. */
                void marked(Map<@Mark(value = "x") ?, String> values, int count) {}
            }
        """.trimIndent()

        fun lookup(method: String, types: List<String>) = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = source,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = method,
                isType = false,
                isMethod = true,
                parameterCount = types.size,
                parameterTypes = types,
                enclosingClassName = "TypeUseAndSpacedGenerics",
            ),
        )

        assertEquals(
            "Spaced generic constructor call default",
            lookup("configure", listOf("java.util.Map", "java.lang.String")).summary,
        )
        assertEquals(
            "Type-use annotation without args inside generic type argument",
            lookup("accept", listOf("java.util.Map", "int")).summary,
        )
        assertEquals(
            "Parameterized type-use annotation inside generic wildcard",
            lookup("marked", listOf("java.util.Map", "int")).summary,
        )
    }

    @Test
    fun `falls back cleanly to line scanner when file has incomplete lexical coverage`() {
        val incompleteSource = """
            class Partial {
                /** Valid method before syntax error. */
                String greet(String name) { name }

                String broken = "unterminated
            }
        """.trimIndent()

        val greetDoc = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = incompleteSource,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "greet",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
                enclosingClassName = "Partial",
            ),
        )
        assertEquals("Valid method before syntax error", greetDoc.summary)
    }
}
