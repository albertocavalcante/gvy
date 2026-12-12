// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.test.lint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class ClassHierarchyCopyTest {
    private val rule = ClassHierarchyCopy()

    @Test
    fun `flags copies even in the owner's package`() {
        rule.assertReportsMarkedLines("class-hierarchy-copy/violations.kt.fixture")
    }

    @Test
    fun `allows calls and unrelated receivers`() {
        rule.assertReportsNothing("class-hierarchy-copy/compliant.kt.fixture")
    }

    @Test
    fun `star import finding directs the consumer to the shared implementation`() {
        val source = "import org.codehaus.groovy.ast.*\nfun ClassNode.superClassChain() = TODO()"

        assertThat(rule.lint(source).single().message).contains(":parser:api", "superClassChain")
    }

    @Test
    fun `only the shared source file can implement a hierarchy extension`(@TempDir root: Path) {
        val source = "fun org.codehaus.groovy.ast.ClassNode.isScriptSafe() = false"
        val file = "$PARSER_PATH/api/internal/ast/ClassHierarchySafety.kt"

        assertThat(rule.lint(writeSource(root, "parser/api/$file", source))).isEmpty()
        assertThat(rule.lint(writeSource(root, "another/api/$file", source))).hasSize(1)
    }

    @Test
    fun `native compatibility functions must forward their arguments to the matching shared helper`(
        @TempDir root: Path,
    ) {
        val source = """
            import org.codehaus.groovy.ast.ClassNode
            import com.github.albertocavalcante.groovyparser.api.internal.ast.methodsSafe as shared
            fun ClassNode.methodsSafe(name: String) = shared(name)
            fun ClassNode.findFieldSafe(name: String) = shared(name)
            fun ClassNode.isScriptSafe() = true
        """.trimIndent()
        val file = writeSource(root, "parser/native/$PARSER_PATH/ast/ClassNodeExtensions.kt", source)

        assertThat(rule.lint(file).map { it.entity.location.source.line }.sorted()).containsExactly(4, 5)
    }

    private fun writeSource(root: Path, relativePath: String, source: String): Path {
        val path = root.resolve(relativePath)
        path.parent.createDirectories()
        path.writeText(source)
        return path
    }

    private companion object {
        const val PARSER_PATH = "src/main/kotlin/com/github/albertocavalcante/groovyparser"
    }
}
