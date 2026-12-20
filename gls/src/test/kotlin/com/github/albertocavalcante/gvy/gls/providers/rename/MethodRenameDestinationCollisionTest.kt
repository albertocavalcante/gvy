// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class MethodRenameDestinationCollisionTest {
    @TempDir
    lateinit var workspace: Path

    private val rename by lazy { SingleFileRename(workspace) }

    @Test
    fun `renaming a method refuses when the destination name duplicates an existing signature`(): Unit = runBlocking {
        val source = """
            class A {
                void helper() {}
                void renamed() {}
                void callA() { helper() }
            }
            class B {
                void helper() {}
                void callB() { helper() }
            }
        """.trimIndent()
        val cursor = Position(1, source.lines()[1].indexOf("helper"))
        assertDestinationConflict(source, cursor, "renamed")

        val expectedFresh = source
            .replace("    void helper() {}\n    void renamed()", "    void fresh() {}\n    void renamed()")
            .replace("callA() { helper() }", "callA() { fresh() }")
        assertEquals(expectedFresh, rename.apply(source, cursor, "fresh").getOrThrow())
    }

    @Test
    fun `renaming refuses destination names that collide with superclass or subclass methods`(): Unit = runBlocking {
        val source = """
            class Base {
                void helper() {}
                void callHelper() { this.helper() }
            }
            class Sub extends Base {
                void takenInSub() {}
            }
        """.trimIndent()
        val cursor = Position(1, source.lines()[1].indexOf("helper"))
        for (badName in listOf("toString", "takenInSub", "invokeMethod")) {
            assertDestinationConflict(source, cursor, badName)
        }
    }

    @Test
    fun `renaming refuses destination names that create same-class overloads or outer-inner shadowing`(): Unit =
        runBlocking {
            val overloadSource = """
                class A {
                    void helper(String s) {}
                    void target(Object o) {}
                    void callA() { this.helper("x") }
                }
            """.trimIndent()
            val overloadCursor = Position(1, overloadSource.lines()[1].indexOf("helper"))
            assertEquals(
                overloadSource.replace("helper", "fresh"),
                rename.apply(overloadSource, overloadCursor, "fresh").getOrThrow(),
            )
            assertDestinationConflict(overloadSource, overloadCursor, "target")

            val nestedSource = """
                class Outer {
                    void outerTarget() {}
                    void outerHelper() { this.outerTarget() }
                    void callOuter() { this.outerHelper() }
                    class Inner {
                        void innerTarget() {}
                        void innerHelper() {}
                    }
                }
            """.trimIndent()
            val innerCursor = Position(6, nestedSource.lines()[6].indexOf("innerHelper"))
            assertEquals(
                nestedSource.replace("innerHelper", "freshInner"),
                rename.apply(nestedSource, innerCursor, "freshInner").getOrThrow(),
            )
            assertDestinationConflict(nestedSource, innerCursor, "outerTarget")

            val outerCursor = Position(2, nestedSource.lines()[2].indexOf("outerHelper"))
            assertEquals(
                nestedSource.replace("outerHelper", "freshOuter"),
                rename.apply(nestedSource, outerCursor, "freshOuter").getOrThrow(),
            )
            assertDestinationConflict(nestedSource, outerCursor, "innerTarget")

            val inheritedNestedSource = """
                class InnerParent {
                    void inheritedInner() {}
                }
                class Outer {
                    void outerHelper() {}
                    void callOuter() { this.outerHelper() }
                    class Inner extends InnerParent {}
                }
            """.trimIndent()
            val inheritedOuterCursor = Position(4, inheritedNestedSource.lines()[4].indexOf("outerHelper"))
            assertEquals(
                inheritedNestedSource.replace("outerHelper", "freshOuter"),
                rename.apply(inheritedNestedSource, inheritedOuterCursor, "freshOuter").getOrThrow(),
            )
            assertDestinationConflict(inheritedNestedSource, inheritedOuterCursor, "inheritedInner")
        }

    @Test
    fun `renaming refuses a destination name already dispatched by an existing call on the owner`(): Unit =
        runBlocking {
            val source = """
                class A {
                    void helper() {}
                    void callBoth() {
                        this.helper()
                        fresh()
                    }
                }
                class B {
                    void siblingOnly() {}
                    void callB() { this.siblingOnly() }
                }
            """.trimIndent()
            val cursor = Position(1, source.lines()[1].indexOf("helper"))
            assertDestinationConflict(source, cursor, "fresh")
            assertEquals(
                source.replace("helper", "unused"),
                rename.apply(source, cursor, "unused").getOrThrow(),
            )
            assertEquals(
                source.replace("helper", "siblingOnly"),
                rename.apply(source, cursor, "siblingOnly").getOrThrow(),
            )
        }

    @Test
    fun `renaming a non-final class method refuses when a module interface inherits the same name`(): Unit =
        runBlocking {
            val source = """
                interface Contract extends Runnable {}
                class A {
                    void run() {}
                    void go() { this.run() }
                }
            """.trimIndent()
            val cursor = Position(2, source.lines()[2].indexOf("run"))
            assertNull(rename.prepare(source, cursor).getOrThrow())
            val error = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(source, cursor, "renamed").exceptionOrNull(),
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)

            val finalSource = source.replace("class A {", "final class A {")
            assertEquals(
                finalSource.replace("run()", "renamed()"),
                rename.apply(finalSource, cursor, "renamed").getOrThrow(),
            )
        }

    private suspend fun assertDestinationConflict(source: String, cursor: Position, newName: String) {
        val error = assertInstanceOf(
            ResponseErrorException::class.java,
            rename.apply(source, cursor, newName).exceptionOrNull(),
            "Expected rename to $newName to be refused",
        )
        assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)
        assertTrue(
            error.responseError.message.contains("destination method name conflicts with existing"),
            "Expected destination conflict error for '$newName', got: ${error.responseError.message}",
        )
    }
}
