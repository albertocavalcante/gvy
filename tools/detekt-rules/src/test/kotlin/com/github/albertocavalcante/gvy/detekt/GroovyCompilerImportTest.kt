// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class GroovyCompilerImportTest {
    private val rule = GroovyCompilerImport()

    @Test
    fun `flags every marked import and qualified use in the violations fixture`() {
        rule.assertReportsMarkedLines("groovy-compiler-import/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("groovy-compiler-import/compliant.kt.fixture")
    }

    @Test
    fun `an import is reported once, not again for its path`() {
        assertThat(rule.lint("import org.codehaus.groovy.ast.ClassNode\n\nval x = 1")).hasSize(1)
    }

    @Test
    fun `a qualified type with multiple subpackages is reported once by its full name`() {
        val findings = rule.lint("val node: org.codehaus.groovy.ast.expr.MethodCallExpression? = null")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .startsWith("`org.codehaus.groovy.ast.expr.MethodCallExpression` couples ")
    }

    @Test
    fun `a qualified expression chain is reported once, not once per segment`() {
        val findings = rule.lint("val phase = org.codehaus.groovy.control.Phases.CONVERSION")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message).startsWith("`org.codehaus.groovy.control.Phases.CONVERSION` couples ")
    }

    @Test
    fun `a package declaration under a forbidden prefix is not reported`() {
        assertThat(rule.lint("package org.codehaus.groovy.adapter\n\nclass Helper")).isEmpty()
    }

    @Test
    fun `message names the boundary and epic issue`() {
        val findings = rule.lint("import org.apache.groovy.parser.antlr4.GroovyLangLexer")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message)
            .contains(":parser:api")
            .contains(":parser:native")
            .contains(":semantics-native")
            .contains("#2880")
    }

    @Test
    fun `a suppression silences only the declaration it annotates`() {
        val source = """
            class A {
                @Suppress("GroovyCompilerImport")
                val suppressed: org.codehaus.groovy.ast.ClassNode? = null

                val other: org.codehaus.groovy.ast.ClassNode? = null
            }
        """.trimIndent()

        assertThat(rule.flaggedLines(source)).containsExactly(5)
    }

    @Test
    fun `a name split across lines is reported once at its first line`() {
        val source = "val node = org.codehaus.groovy\n    .ast\n    .ClassNode(\"Foo\")\n"
        val findings = rule.lint(source)
        assertThat(findings.map { it.entity.location.source.line }).containsExactly(1)
        assertThat(findings.single().message).startsWith("`org.codehaus.groovy.ast.ClassNode` couples ")
    }

    @Test
    fun `an import with backticks reports the unquoted qualified name`() {
        val findings = rule.lint("import org.codehaus.`groovy`.ast.ClassNode")
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message).startsWith("`org.codehaus.groovy.ast.ClassNode` couples ")
    }
}
