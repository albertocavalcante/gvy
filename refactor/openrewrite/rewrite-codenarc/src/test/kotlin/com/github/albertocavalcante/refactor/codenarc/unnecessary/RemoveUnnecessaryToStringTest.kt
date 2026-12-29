// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.refactor.codenarc.unnecessary

import org.junit.jupiter.api.Test
import org.openrewrite.groovy.Assertions.groovy
import org.openrewrite.test.RecipeSpec
import org.openrewrite.test.RewriteTest

/**
 * Tests for RemoveUnnecessaryToString recipe.
 *
 * Verifies that redundant toString() calls are removed in various contexts:
 * - On String literals
 * - When concatenating with Strings
 */
class RemoveUnnecessaryToStringTest : RewriteTest {

    override fun defaults(spec: RecipeSpec) {
        spec.recipe(RemoveUnnecessaryToString())
    }

    @Test
    fun `removes toString on String literal`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo() {
                    def s = "hello".toString()
                }
            }
            """,
            """
            class Example {
                def foo() {
                    def s = "hello"
                }
            }
            """,
        ),
    )

    @Test
    fun `removes toString when concatenating with String`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo(x) {
                    def s = "prefix" + x.toString()
                }
            }
            """,
            """
            class Example {
                def foo(x) {
                    def s = "prefix" + x
                }
            }
            """,
        ),
    )

    @Test
    fun `preserves toString on non-String receiver when not in String context`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo(x) {
                    println x.toString()
                }
            }
            """,
        ),
    )

    @Test
    fun `preserves length call on String literal`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo() {
                    def len = "hello".length()
                }
            }
            """,
        ),
    )

    @Test
    fun `preserves getBytes call on String literal`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo() {
                    def b = "hello".getBytes()
                }
            }
            """,
        ),
    )

    @Test
    fun `removes toString inside GString interpolation for known immutable receiver`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo(Integer x) {
                    def s = "value=${'$'}{x.toString()}"
                }
            }
            """,
            """
            class Example {
                def foo(Integer x) {
                    def s = "value=${'$'}{x}"
                }
            }
            """,
        ),
    )

    @Test
    fun `preserves toString inside GString interpolation for Closure receiver`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo() {
                    def fn = { a, b -> a + b }
                    def s = "value=${'$'}{fn.toString()}"
                }
            }
            """,
        ),
    )

    @Test
    fun `preserves toString inside GString interpolation for mutable and untyped receivers`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo(x) {
                    def sb = new StringBuilder('before')
                    def a = "value=${'$'}{sb.toString()}"
                    def b = "value=${'$'}{x.toString()}"
                }
            }
            """,
        ),
    )

    @Test
    fun `preserves toString with arguments`(): Unit = rewriteRun(
        groovy(
            """
            class Example {
                def foo(x) {
                    def s = x.toString(16)
                }
            }
            """,
        ),
    )
}
