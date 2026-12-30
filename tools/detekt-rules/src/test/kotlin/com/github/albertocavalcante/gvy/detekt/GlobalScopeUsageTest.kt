// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class GlobalScopeUsageTest {
    private val rule = GlobalScopeUsage()

    @Test
    fun `flags every marked GlobalScope usage in the violations fixture`() {
        rule.assertReportsMarkedLines("global-scope-usage/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("global-scope-usage/compliant.kt.fixture")
    }

    @Test
    fun `does not flag unqualified GlobalScope when another package's GlobalScope is imported`() {
        val code = """
            import com.example.GlobalScope

            fun ok() = GlobalScope.launch { }
        """.trimIndent()
        assertThat(rule.lint(code)).isEmpty()
    }

    @Test
    fun `message names GlobalScope and structured CoroutineScope replacement`() {
        val findings = rule.lint("fun f() { GlobalScope.launch { } }")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .startsWith("`GlobalScope`")
            .contains("CoroutineScope")
            .contains("suspend")
            .contains("#2474")
    }
}
