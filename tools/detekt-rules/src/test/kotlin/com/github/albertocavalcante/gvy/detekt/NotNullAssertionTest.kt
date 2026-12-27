// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class NotNullAssertionTest {
    private val rule = NotNullAssertion()

    @Test
    fun `flags every marked non-null assertion in the violations fixture`() {
        rule.assertReportsMarkedLines("not-null-assertion/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("not-null-assertion/compliant.kt.fixture")
    }

    @Test
    fun `message names the operator and safe replacements`() {
        val findings = rule.lint("fun f(x: String?) = x!!")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .startsWith("`x!!`")
            .contains("checkNotNull")
            .contains("requireNotNull")
            .contains("#2409")
    }
}
