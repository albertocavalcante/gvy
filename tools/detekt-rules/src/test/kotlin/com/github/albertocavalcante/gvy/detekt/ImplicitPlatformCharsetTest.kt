// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ImplicitPlatformCharsetTest {
    private val rule = ImplicitPlatformCharset()

    @Test
    fun `flags every marked implicit-charset constructor call in the violations fixture`() {
        rule.assertReportsMarkedLines("implicit-platform-charset/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("implicit-platform-charset/compliant.kt.fixture")
    }

    @Test
    fun `does not flag unqualified name when another package's class of the same name is imported`() {
        val code = """
            import com.example.InputStreamReader
            import com.example.FileWriter

            fun ok(x: Any) {
                InputStreamReader(x)
                FileWriter(x)
            }
        """.trimIndent()
        assertThat(rule.lint(code)).isEmpty()
    }

    @Test
    fun `message names the constructor and explicit UTF-8 fix`() {
        val findings = rule.lint("fun f(s: Any) = InputStreamReader(s)")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .startsWith("`InputStreamReader(s)`")
            .contains("Charsets.UTF_8")
            .contains("#2409")
    }

    @Test
    fun `flags parenthesized boolean literal in FileWriter and superclass constructor calls`() {
        val code = """
            import java.io.File
            import java.io.FileWriter
            import java.io.InputStream
            import java.io.InputStreamReader

            fun write(file: File) = FileWriter(file, (true))
            class BadBare(s: InputStream) : InputStreamReader(s)
            class BadQualified(s: InputStream) : java.io.InputStreamReader(s)
            class Good(s: InputStream) : InputStreamReader(s, Charsets.UTF_8)
        """.trimIndent()
        assertThat(rule.lint(code)).hasSize(3)
    }
}
