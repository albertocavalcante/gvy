// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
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
        val error = assertInstanceOf(
            ResponseErrorException::class.java,
            rename.apply(source, cursor, "renamed").exceptionOrNull(),
        )
        assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)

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
            val error = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(source, cursor, badName).exceptionOrNull(),
                "Expected rename to $badName to be refused",
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)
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
            val overloadError = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(overloadSource, overloadCursor, "target").exceptionOrNull(),
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, overloadError.responseError.code)

            val nestedSource = """
                class Outer {
                    void outerTarget() {}
                    void outerHelper() { this.outerTarget() }
                    class Inner {
                        void innerTarget() {}
                        void innerHelper() { outerHelper() }
                    }
                }
            """.trimIndent()
            val innerCursor = Position(5, nestedSource.lines()[5].indexOf("innerHelper"))
            val innerError = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(nestedSource, innerCursor, "outerTarget").exceptionOrNull(),
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, innerError.responseError.code)

            val outerCursor = Position(2, nestedSource.lines()[2].indexOf("outerHelper"))
            val outerError = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(nestedSource, outerCursor, "innerTarget").exceptionOrNull(),
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, outerError.responseError.code)

            val inheritedNestedSource = """
                class InnerParent {
                    void inheritedInner() {}
                }
                class Outer {
                    void outerHelper() {}
                    class Inner extends InnerParent {
                        void run() { outerHelper() }
                    }
                }
            """.trimIndent()
            val inheritedOuterCursor = Position(4, inheritedNestedSource.lines()[4].indexOf("outerHelper"))
            val inheritedError = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(inheritedNestedSource, inheritedOuterCursor, "inheritedInner").exceptionOrNull(),
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, inheritedError.responseError.code)
        }
}
