// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class TestTautologyTest {
    private val rule = TestTautology()

    @Test
    fun `flags every marked tautology in the violations fixture`() {
        rule.assertReportsMarkedLines("test-tautology/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("test-tautology/compliant.kt.fixture")
    }

    @Test
    fun `supports named arguments and parenthesized expressions`() {
        val source = """
            fun t(items: List<String>, ok: Boolean) {
                assertTrue(actual = (true), message = "vacuous")
                assertFalse(condition = (false))
                assertTrue((items.size) >= 0)
                assertTrue((ok) || !(ok))
            }
        """.trimIndent()

        assertThat(rule.flaggedLines(source)).containsExactly(2, 3, 4, 5)
    }

    @Test
    fun `message names the tautological call and fix`() {
        val findings = rule.lint("fun t() { assertTrue(true) }")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .startsWith("`assertTrue(true)`")
            .contains("tautological assertion")
            .contains("#2507")
    }
}
