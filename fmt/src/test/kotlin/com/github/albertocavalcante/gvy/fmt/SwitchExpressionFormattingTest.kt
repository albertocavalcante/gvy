// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.fmt

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import org.openrewrite.ExecutionContext
import org.openrewrite.InMemoryExecutionContext
import org.openrewrite.SourceFile
import org.openrewrite.groovy.GroovyParser
import org.openrewrite.groovy.GroovyParsingException
import org.openrewrite.tree.ParseError
import org.slf4j.LoggerFactory

@Isolated("Captures formatter log events")
class SwitchExpressionFormattingTest {

    private val logs = ListAppender<ILoggingEvent>().apply { start() }
    private val logger = LoggerFactory.getLogger(OpenRewriteFormatter::class.java) as Logger

    @BeforeEach
    fun attach() {
        logger.addAppender(logs)
    }

    @AfterEach
    fun detach() {
        logger.detachAppender(logs)
    }

    // FIXME(#2968): Pinned upstream OpenRewrite reproduction (rewrite-groovy 8.84.1; still present on
    //   openrewrite/rewrite HEAD af40aa52d030). GroovyParserVisitor unwraps Groovy 4 switch expressions into
    //   J.Switch (Statement) instead of J.SwitchExpression (Expression). When an upgraded rewrite-groovy
    //   parses this without error, remove the switch-expression refusal workaround and assert idempotent formatting.
    //   See: https://github.com/albertocavalcante/gvy/issues/2968
    @Test
    fun `raw OpenRewrite GroovyParser currently throws ClassCastException on Groovy switch expression`() {
        val observed = mutableListOf<Throwable>()
        val context = InMemoryExecutionContext { observed.add(it) }
        val parsed = GroovyParser.builder().build().parse(context, MINIMAL_SWITCH_EXPRESSION).use { it.toList() }

        assertThat(parsed.single()).isInstanceOf(ParseError::class.java)
        assertThat(observed).hasSize(1)
        assertThat(observed.single()).isInstanceOf(GroovyParsingException::class.java)
        assertThat(observed.single().cause)
            .isInstanceOf(ClassCastException::class.java)
            .hasMessageContaining("org.openrewrite.java.tree.J\$Switch")
            .hasMessageContaining("org.openrewrite.java.tree.Expression")
    }

    @Test
    fun `minimal switch expression is refused cleanly without error log or stack trace`() {
        val outcome = OpenRewriteFormatter().formatChecked(MINIMAL_SWITCH_EXPRESSION)

        assertThat(outcome).isInstanceOf(FormatOutcome.Refused::class.java)
        assertThat(outcome.text).isEqualTo(MINIMAL_SWITCH_EXPRESSION)
        assertThat((outcome as FormatOutcome.Refused).reason)
            .contains("switch expression")
            .contains("#2968")
        assertThat(logs.list.filter { it.level == Level.ERROR }).isEmpty()
    }

    @Test
    fun `record and switch expression reproducer from #2968 is refused cleanly`() {
        val source = """
            record Pair(int a, int b) {}
            var value = new Pair(1, 2)
            def v = switch(value.a()) { case 1 -> 'x'; default -> 'y' }
            assert v == 'x'
        """.trimIndent() + "\n"

        val outcome = OpenRewriteFormatter().formatChecked(source)

        assertThat(outcome).isInstanceOf(FormatOutcome.Refused::class.java)
        assertThat(outcome.text).isEqualTo(source)
        assertThat((outcome as FormatOutcome.Refused).reason).contains("switch expression")
        assertThat(logs.list.filter { it.level == Level.ERROR }).isEmpty()
    }

    @Test
    fun `ordinary switch statement still formats idempotently`() {
        val source = "switch(x) {\ncase 1:\nprintln 'x'\nbreak\n}\n"

        val first = OpenRewriteFormatter().formatChecked(source)
        assertThat(first).isNotInstanceOf(FormatOutcome.Refused::class.java)

        val second = OpenRewriteFormatter().formatChecked(first.text)
        assertThat(second).isEqualTo(FormatOutcome.Unchanged(first.text))
    }

    @Test
    fun `unrelated ClassCastException inside GroovyParsingException still propagates as engine failure`() {
        val unrelated = GroovyParsingException(
            "unrelated parser bug",
            ClassCastException("java.lang.String cannot be cast to java.lang.Integer"),
        )
        val operations = object : RewriteOperations() {
            override fun parse(text: String, context: ExecutionContext): List<SourceFile> {
                context.onError.accept(unrelated)
                return emptyList()
            }
        }
        val formatter = OpenRewriteFormatter(TokenStreamGuard::check, operations)

        assertThatThrownBy { formatter.formatChecked("def x = 1\n") }.isSameAs(unrelated)
    }

    private companion object {
        const val MINIMAL_SWITCH_EXPRESSION = "def v = switch(x) { case 1 -> 'x'; default -> 'y' }\n"
    }
}
