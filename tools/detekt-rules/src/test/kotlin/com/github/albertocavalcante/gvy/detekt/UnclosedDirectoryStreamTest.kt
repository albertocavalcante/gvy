// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class UnclosedDirectoryStreamTest {
    private val rule = UnclosedDirectoryStream()

    @Test
    fun `flags every marked unclosed Files stream call in the violations fixture`() {
        rule.assertReportsMarkedLines("unclosed-directory-stream/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("unclosed-directory-stream/compliant.kt.fixture")
    }

    @Test
    fun `does not flag unqualified Files when another package's Files class is imported`() {
        val code = """
            import com.example.Files

            fun ok(dir: Any) = Files.list(dir)
        """.trimIndent()
        assertThat(rule.lint(code)).isEmpty()
    }

    @Test
    fun `message names the stream call and use wrapper fix`() {
        val findings = rule.lint("fun f(d: Any) = Files.list(d).toList()")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .startsWith("`Files.list(d)`")
            .contains(".use { ... }")
            .contains("#2409")
    }
}
