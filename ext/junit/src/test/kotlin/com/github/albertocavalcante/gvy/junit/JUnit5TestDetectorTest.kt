// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.junit

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.testing.api.TestFramework
import com.github.albertocavalcante.gvy.testing.api.TestItemKind
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class JUnit5TestDetectorTest {

    private val detector = JUnit5TestDetector()
    private val parser = GroovyParserFacade()

    private fun parse(source: String, className: String): Pair<ClassNode, ModuleNode?> {
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Test.groovy"),
                content = source,
                compilePhase = Phases.CONVERSION,
            ),
        )
        val module = result.ast
        val classNode = module?.classes?.find { it.name == className }
            ?: throw IllegalArgumentException("Class $className not found in source")
        return classNode to module
    }

    @Test
    fun `framework is JUNIT5`() {
        assertEquals(TestFramework.JUNIT5, detector.framework)
    }

    @Test
    fun `appliesTo returns true when module has JUnit import and @Test method`() {
        val source = """
            import org.junit.jupiter.api.Test
            class MyTest {
                @Test
                void myTest() {}
            }
        """.trimIndent()
        val (classNode, module) = parse(source, "MyTest")

        assertTrue(detector.appliesTo(classNode, module))
    }

    @Test
    fun `appliesTo returns true when module has JUnit star import and @Test method`() {
        val source = """
            import org.junit.jupiter.api.*
            class MyTest {
                @Test
                void myTest() {}
            }
        """.trimIndent()
        val (classNode, module) = parse(source, "MyTest")

        assertTrue(detector.appliesTo(classNode, module))
    }

    @Test
    fun `appliesTo returns false for helper or empty class when module imports JUnit 5`() {
        val source = """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.*

            class HelperDto {
                String name
            }

            class EmptyClass {}

            class RealTest {
                @Test
                void works() {}
            }
        """.trimIndent()
        val (helperClass, module) = parse(source, "HelperDto")
        val (emptyClass, _) = parse(source, "EmptyClass")
        val (realTest, _) = parse(source, "RealTest")

        assertFalse(detector.appliesTo(helperClass, module))
        assertFalse(detector.appliesTo(emptyClass, module))
        assertTrue(detector.appliesTo(realTest, module))
    }

    @Test
    fun `appliesTo returns true when method has fully qualified @Test annotation`() {
        val source = """
            class MyTest {
                @org.junit.jupiter.api.Test
                void myTest() {}
            }
        """.trimIndent()
        val (classNode, module) = parse(source, "MyTest")

        assertTrue(detector.appliesTo(classNode, module))
    }

    @Test
    fun `appliesTo returns true for aliased JUnit 5 @Test import`() {
        val source = """
            import org.junit.jupiter.api.Test as J5Test
            class MyTest {
                @J5Test
                void myTest() {}
            }
        """.trimIndent()
        val (classNode, module) = parse(source, "MyTest")

        assertTrue(detector.appliesTo(classNode, module))
    }

    @Test
    fun `appliesTo returns false when @Test is not imported from JUnit 5`() {
        val source = """
            class MyTest {
                @Test
                void myTest() {}
            }
        """.trimIndent()
        val (classNode, module) = parse(source, "MyTest")

        assertFalse(detector.appliesTo(classNode, module))
    }

    @Test
    fun `appliesTo returns false for TestNG @Test annotations`() {
        val sources = listOf(
            """
                import org.testng.annotations.Test
                class MyTest {
                    @Test
                    void myTest() {}
                }
            """.trimIndent(),
            """
                import org.testng.annotations.*
                class MyTest {
                    @Test
                    void myTest() {}
                }
            """.trimIndent(),
            """
                class MyTest {
                    @org.testng.annotations.Test
                    void myTest() {}
                }
            """.trimIndent(),
        )

        for (source in sources) {
            val (classNode, module) = parse(source, "MyTest")
            assertFalse(detector.appliesTo(classNode, module), "Should reject TestNG source:\n$source")
        }
    }

    @Test
    fun `appliesTo returns false for JUnit 4 @Test annotations`() {
        val sources = listOf(
            """
                import org.junit.Test
                class MyTest {
                    @Test
                    void myTest() {}
                }
            """.trimIndent(),
            """
                import org.junit.*
                class MyTest {
                    @Test
                    void myTest() {}
                }
            """.trimIndent(),
            """
                class MyTest {
                    @org.junit.Test
                    void myTest() {}
                }
            """.trimIndent(),
        )

        for (source in sources) {
            val (classNode, module) = parse(source, "MyTest")
            assertFalse(detector.appliesTo(classNode, module), "Should reject JUnit 4 source:\n$source")
        }
    }

    @Test
    fun `appliesTo returns true for @Nested inner class and its enclosing outer class`() {
        val source = """
            import org.junit.jupiter.api.Nested
            import org.junit.jupiter.api.Test

            class Outer {
                @Nested
                class Inner {
                    @Test
                    void works() {}
                }

                static class Fixture {}
            }
        """.trimIndent()
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Test.groovy"),
                content = source,
                compilePhase = Phases.CONVERSION,
            ),
        )
        val module = result.ast as ModuleNode
        val outerClass = module.classes.find { it.name == "Outer" }!!
        val innerClass = module.classes.find { it.name.endsWith("Inner") }!!
        val fixtureClass = module.classes.find { it.name.endsWith("Fixture") }!!

        assertTrue(detector.appliesTo(outerClass, module))
        assertTrue(detector.appliesTo(innerClass, module))
        assertFalse(detector.appliesTo(fixtureClass, module))
    }

    @Test
    fun `appliesTo returns true when class has fully qualified @Nested annotation`() {
        val source = """
            class Outer {
                @org.junit.jupiter.api.Nested
                class Inner {}
            }
        """.trimIndent()
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Test.groovy"),
                content = source,
                compilePhase = Phases.CONVERSION,
            ),
        )
        val module = result.ast as ModuleNode
        val innerClass = module.classes.find { it.name.endsWith("Inner") }!!

        assertTrue(detector.appliesTo(innerClass, module))
    }

    @Test
    fun `extractTests ignores non-JUnit 5 @Test annotations in mixed class`() {
        val source = """
            import org.junit.jupiter.api.Test

            class MixedTest {
                @Test
                void junit5Test() {}

                @org.testng.annotations.Test
                void testngTest() {}

                @org.junit.Test
                void junit4Test() {}
            }
        """.trimIndent()
        val (classNode, _) = parse(source, "MixedTest")

        val methodItems = detector.extractTests(classNode).filter { it.kind == TestItemKind.METHOD }
        assertEquals(listOf("junit5Test"), methodItems.map { it.name })
    }

    @Test
    fun `appliesTo returns false for non-test class`() {
        val source = """
            class MyService {
                void doSomething() {}
            }
        """.trimIndent()
        val (classNode, module) = parse(source, "MyService")

        assertFalse(detector.appliesTo(classNode, module))
    }

    @Test
    fun `extractTests finds class and test methods`() {
        val source = """
            import org.junit.jupiter.api.Test
            class MyTest {
                @Test
                void testOne() {}

                @org.junit.jupiter.api.RepeatedTest
                void testRepeated() {}

                void helper() {}
            }
        """.trimIndent()
        val (classNode, _) = parse(source, "MyTest")

        val tests = detector.extractTests(classNode)

        assertEquals(3, tests.size) // Class + 2 methods

        // Class item
        val classItem = tests.find { it.kind == TestItemKind.CLASS }
        assertEquals("MyTest", classItem?.id)
        assertEquals(TestFramework.JUNIT5, classItem?.framework)

        // Method items
        val methodItems = tests.filter { it.kind == TestItemKind.METHOD }
        assertEquals(2, methodItems.size)

        assertTrue(methodItems.any { it.name == "testOne" })
        assertTrue(methodItems.any { it.name == "testRepeated" })
    }

    @Test
    fun `should detect ParameterizedTest with specific import`() {
        val source = """
            import org.junit.jupiter.params.ParameterizedTest
            import org.junit.jupiter.params.provider.ValueSource

            class ParameterizedTests {
                @ParameterizedTest
                @ValueSource(strings = ["foo", "bar"])
                void test(String value) {}
            }
        """.trimIndent()
        val (classNode, module) = parse(source, "ParameterizedTests")

        assertTrue(detector.appliesTo(classNode, module))
    }
}
