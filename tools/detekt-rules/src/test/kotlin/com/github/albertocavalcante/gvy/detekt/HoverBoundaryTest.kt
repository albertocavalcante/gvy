// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class HoverBoundaryTest {
    private val rule = HoverBoundary()

    @Test
    fun `flags every marked violation in the violations fixture`() {
        rule.assertReportsMarkedLines("hover-boundary/violations.kt.fixture")
    }

    @Test
    fun `flags nothing in the compliant fixture`() {
        rule.assertReportsNothing("hover-boundary/compliant.kt.fixture")
    }

    @Test
    fun `allows LSP Hover imports in HoverProvider and model packages while still blocking class loading`() {
        val compliant = """
            package com.github.albertocavalcante.gvy.gls.providers.hover

            import org.eclipse.lsp4j.Hover
            import org.eclipse.lsp4j.MarkupContent

            class ProviderBoundary {
                fun ok(name: String): Hover? = null
                fun safeMake(name: String) = ClassHelper.make(name)
            }
        """.trimIndent()
        assertThat(rule.lint(compliant)).isEmpty()

        val unsafeInProvider = """
            package com.github.albertocavalcante.gvy.gls.providers.hover

            class UnsafeProvider {
                fun bad1() = Class.forName("demo.Foo")
                fun bad2(node: Any) = node.getTypeClass()
                fun bad3() = ClassHelper.make(String::class.java)
                fun bad4(x: Any) = ClassHelper.make(x.javaClass)
            }
        """.trimIndent()
        assertThat(rule.flaggedLines(unsafeInProvider)).containsExactly(4, 5, 6, 7)
    }

    @Test
    fun `ignores files outside the hover package including longer package prefixes`() {
        val outside = """
            package com.github.albertocavalcante.gvy.gls.providers.hoverable.strategies

            import org.eclipse.lsp4j.Hover
            import com.github.albertocavalcante.groovylsp.markdown.dsl.MarkdownBuilder

            class Unrelated {
                fun ok(x: Any) {
                    Class.forName("demo.Foo")
                    x.getTypeClass()
                    ClassHelper.make(String::class.java)
                }
            }
        """.trimIndent()

        assertThat(rule.lint(outside)).isEmpty()
    }

    @Test
    fun `enforces strategy boundary in subpackages of strategies`() {
        val subpackage = """
            package com.github.albertocavalcante.gvy.gls.providers.hover.strategies.groovy

            import org.eclipse.lsp4j.Hover
            import com.github.albertocavalcante.groovylsp.markdown.dsl.markdown
        """.trimIndent()

        assertThat(rule.flaggedLines(subpackage)).containsExactly(3, 4)
    }

    @Test
    fun `handles backticks and ClassHelper make wrapping Class forName`() {
        val source = """
            package com.github.albertocavalcante.gvy.gls.providers.hover.strategies

            import org.eclipse.`lsp4j`.Hover

            fun bad() {
                ClassHelper.make(Class.forName("demo.Foo"))
            }
        """.trimIndent()

        val findings = rule.lint(source)
        assertThat(findings.map { it.entity.location.source.line }).containsExactly(3, 6, 6)
        assertThat(findings[0].message).startsWith("`org.eclipse.lsp4j.Hover` ")
        assertThat(findings.map { it.message }).anyMatch { it.contains("ClassHelper.make") }
        assertThat(findings.map { it.message }).anyMatch { it.contains("Class.forName") }
    }

    @Test
    fun `respects explicit import of unrelated ClassHelper or Class symbol`() {
        val source = """
            package com.github.albertocavalcante.gvy.gls.providers.hover

            import com.example.ClassHelper
            import com.example.Class

            fun ok(x: Any) {
                ClassHelper.make(String::class.java)
                Class.forName("demo.Foo")
            }
        """.trimIndent()

        assertThat(rule.lint(source)).isEmpty()
    }

    @Test
    fun `a suppression silences only the declaration it annotates`() {
        val source = """
            package com.github.albertocavalcante.gvy.gls.providers.hover

            class A {
                @Suppress("HoverBoundary")
                fun suppressed(node: Any) = node.getTypeClass()

                fun reported(node: Any) = node.getTypeClass()
            }
        """.trimIndent()

        assertThat(rule.flaggedLines(source)).containsExactly(7)
    }

    @Test
    fun `flags Kotlin typeClass property access, static member imports, make variants, and callable references`() {
        val source = """
            package com.github.albertocavalcante.gvy.gls.providers.hover

            import java.lang.Class.forName as loadCls
            import org.codehaus.groovy.ast.ClassHelper.make as makeNode
            import org.codehaus.groovy.ast.ClassHelper.makeCached

            fun bypasses(node: Any) {
                node.typeClass
                node?.typeClass
                loadCls("demo.Foo")
                makeNode(String::class.java)
                makeCached(node.javaClass)
                makeNode("java.lang.String")
                val ref1 = Any::getTypeClass
                val ref2 = Class::forName
                val ref3 = ClassHelper::makeWithoutCaching
                val ref4 = ::loadCls
            }
        """.trimIndent()

        assertThat(rule.flaggedLines(source)).containsExactly(8, 9, 10, 11, 12, 14, 15, 16, 17)
    }
}
