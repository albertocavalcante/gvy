// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion.strategy

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionContext
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider
import com.github.albertocavalcante.gvy.semantics.native.SymbolCompletionContext
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SpockCompletionPrefixAndUtf16Test {

    private val strategy = SpockCompletionStrategy()

    @Test
    fun `offers matching block labels while typing identifier prefixes`(): Unit = runTest {
        val expectations = listOf(
            "gi" to listOf("given:"),
            "wh" to listOf("when:", "where:"),
            "th" to listOf("then:"),
            "ex" to listOf("expect:"),
            "cl" to listOf("cleanup:"),
            "se" to listOf("setup:"),
            "an" to listOf("and:"),
        )

        expectations.forEach { (typed, expectedLabels) ->
            val content = """
                import spock.lang.Specification
                class ExampleSpec extends Specification {
                    def "feature"() {
                        $typed
                    }
                }
            """.trimIndent()
            val labels = completeLabels(content, line = 3, character = content.lines()[3].length)
            assertThat(labels).describedAs("prefix '$typed'").containsExactlyInAnyOrderElementsOf(expectedLabels)
        }
    }

    @Test
    fun `does not offer block labels after colon or multi-token code on the line`(): Unit = runTest {
        listOf("given:", "def x = 1", "foo bar").forEach { statement ->
            val content = """
                import spock.lang.Specification
                class ExampleSpec extends Specification {
                    def "feature"() {
                        $statement
                    }
                }
            """.trimIndent()
            val labels = completeLabels(content, line = 3, character = content.lines()[3].length)
            assertThat(labels).describedAs("statement '$statement'").isEmpty()
        }
    }

    @Test
    fun `end-to-end completion offers typed block labels outside comments and strings`(): Unit = runTest {
        val service = GroovyCompilationService(SpockCompletionPrefixAndUtf16Test::class.java.classLoader)
        try {
            val givenLabels = contextualLabels(
                service,
                """
                import spock.lang.Specification
                class FooSpec extends Specification {
                    def "feature"() {
                        gi
                    }
                }
                """.trimIndent(),
                line = 3,
                character = 10,
            )
            assertTrue("given:" in givenLabels, "Expected given: in $givenLabels")
            assertFalse("when:" in givenLabels, "Did not expect when: in $givenLabels")

            val commentLabels = contextualLabels(
                service,
                """
                import spock.lang.Specification
                class FooSpec extends Specification {
                    def "feature"() {
                        /*
                        gi
                        */
                    }
                }
                """.trimIndent(),
                line = 4,
                character = 10,
            )
            assertFalse("given:" in commentLabels, "Did not expect given: in comment: $commentLabels")

            val stringLabels = contextualLabels(
                service,
                """
                import spock.lang.Specification
                class FooSpec extends Specification {
                    def "feature"() {
                        def text = '''
                        gi
                        '''
                    }
                }
                """.trimIndent(),
                line = 4,
                character = 10,
            )
            assertFalse("given:" in stringLabels, "Did not expect given: in string: $stringLabels")
        } finally {
            service.clearCaches()
        }
    }

    @Test
    fun `non-BMP characters before cursor keep spec ownership and data variable lookup aligned`(): Unit = runTest {
        val emojis = "\uD83D\uDE80".repeat(30)
        val content = "import spock.lang.Specification\n" +
            "class FooSpec extends Specification { " +
            "def \"$emojis\"() { expect: val; where: value << [1] } }; " +
            "class Helper { def ignored = 1 }"
        val lineText = content.lines()[1]
        val cursor = lineText.indexOf("expect: val") + "expect: val".length

        val labels = completeLabels(content, line = 1, character = cursor, requireAst = true)

        assertThat(labels).containsExactly("value")
    }

    private suspend fun completeLabels(
        content: String,
        line: Int,
        character: Int,
        requireAst: Boolean = false,
    ): List<String> {
        val parsed = GroovyParserFacade().parse(
            ParseRequest(
                URI.create("file:///test/ExampleSpec.groovy"),
                content,
                compilePhase = Phases.CONVERSION,
            ),
        )
        if (requireAst) {
            assertNotNull(parsed.ast, "Test fixture must parse cleanly: ${parsed.diagnostics}")
        }
        val baseContext = mockk<CompletionContext>(relaxed = true)
        every { baseContext.uri } returns URI.create("file:///test/ExampleSpec.groovy")
        every { baseContext.content } returns content
        every { baseContext.line } returns line
        every { baseContext.character } returns character
        every { baseContext.moduleNode } returns parsed.ast
        every { baseContext.tokenIndex } returns parsed.tokenIndex
        every { baseContext.astModel } returns parsed.astModel

        val strategyContext = CompletionStrategyContext(
            baseContext = baseContext,
            symbolContext = SymbolCompletionContext(
                classes = emptyList(),
                methods = emptyList(),
                fields = emptyList(),
                imports = emptyList(),
                variables = emptyList(),
                currentClass = null,
            ),
            nodeAtCursor = null,
            contextType = null,
            mode = GroovyMode.GROOVY,
            isJenkinsFile = false,
            jenkinsMetadata = null,
            jenkinsBlockContext = null,
        )
        return strategy.complete(strategyContext).fold(
            ifLeft = { emptyList() },
            ifRight = { items -> items.map { it.label } },
        )
    }

    private suspend fun contextualLabels(
        service: GroovyCompilationService,
        content: String,
        line: Int,
        character: Int,
    ): Set<String> {
        val uri = URI.create("file:///src/test/groovy/FooSpec.groovy")
        assertTrue(service.compile(uri, content).isSuccess, "Compilation should succeed")
        return CompletionProvider.getContextualCompletions(
            uri.toString(),
            line,
            character,
            service,
            mockk(relaxed = true),
            content,
        ).map { it.label }.toSet()
    }
}
