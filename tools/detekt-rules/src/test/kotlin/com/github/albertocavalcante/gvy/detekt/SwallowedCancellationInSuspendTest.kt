// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class SwallowedCancellationInSuspendTest {
    private val rule = SwallowedCancellationInSuspend()

    @Test
    fun `flags every marked swallowed cancellation catch in the violations fixture`() {
        rule.assertReportsMarkedLines("swallowed-cancellation-in-suspend/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("swallowed-cancellation-in-suspend/compliant.kt.fixture")
    }

    @Test
    fun `message names the catch clause and cancellation rethrow fixes`() {
        val code = """
            suspend fun f() {
                try {
                    work()
                } catch (e: Exception) {
                    log(e)
                }
            }
        """.trimIndent()
        val findings = rule.lint(code)
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .startsWith("`catch (e: Exception) {`")
            .contains("CancellationException")
            .contains("rethrowIfCancellationOrError")
            .contains("#2474")
    }
}
