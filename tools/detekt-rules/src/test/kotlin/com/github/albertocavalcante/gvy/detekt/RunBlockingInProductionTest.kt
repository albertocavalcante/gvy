// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RunBlockingInProductionTest {
    private val rule = RunBlockingInProduction()

    @Test
    fun `flags every marked runBlocking call in the violations fixture`() {
        rule.assertReportsMarkedLines("run-blocking-in-production/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("run-blocking-in-production/compliant.kt.fixture")
    }

    @Test
    fun `does not flag unqualified runBlocking when another package's function is imported`() {
        val code = """
            import com.example.runBlocking

            fun ok() = runBlocking { 1 }
        """.trimIndent()
        assertThat(rule.lint(code)).isEmpty()
    }

    @Test
    fun `message names the call and non-blocking replacements`() {
        val findings = rule.lint("fun f() = runBlocking { 1 }")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .startsWith("`runBlocking { 1 }`")
            .contains("suspend")
            .contains("CoroutineScope")
            .contains("#2474")
    }
}
