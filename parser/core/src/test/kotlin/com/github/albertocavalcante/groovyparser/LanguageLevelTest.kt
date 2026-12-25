// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersionCheck
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersionChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The configured language level is checked through the syntax version checker found on the test class path. */
class LanguageLevelTest {
    private fun parse(source: String, level: GroovyLanguageLevel, configure: ParserConfiguration.() -> Unit = {}) =
        GroovyParser(ParserConfiguration().setLanguageLevel(level).apply(configure)).parse(source)

    private val lambda = "def f = { -> 1 }\nRunnable r = () -> println(1)\n"
    private val record = "record P(int x, int y) {}\n"

    @Test
    fun `a lambda is an error at 2_4 with its position and the version that accepts it`() {
        val result = parse(lambda, GroovyLanguageLevel.GROOVY_2_4)

        val problem = result.errors.single()
        assertTrue("lambda expressions" in problem.message, problem.message)
        assertTrue("3.0" in problem.message && "2.4" in problem.message, problem.message)
        assertEquals(Position(2, 14), problem.range?.begin)
        assertTrue(result.hasErrors && !result.isSuccessful)
    }

    @Test
    fun `a lambda is accepted at 3_0 and later`() {
        listOf(
            GroovyLanguageLevel.GROOVY_3_0,
            GroovyLanguageLevel.GROOVY_4_0,
            GroovyLanguageLevel.GROOVY_5_0,
            GroovyLanguageLevel.GROOVY_6_0,
        ).forEach { assertEquals(emptyList(), parse(lambda, it).problems, it.name) }
    }

    @Test
    fun `a record is a warning at 3_0 and nothing at 4_0`() {
        val at30 = parse(record, GroovyLanguageLevel.GROOVY_3_0)
        val warning = at30.warnings.single()
        assertTrue(at30.isSuccessful)
        assertTrue("record" in warning.message && "4.0" in warning.message, warning.message)
        assertEquals(emptyList(), parse(record, GroovyLanguageLevel.GROOVY_4_0).problems)
    }

    @Test
    fun `a construct with no recorded change of meaning is no warning`() {
        val source = "class O { class I {} }\ndef o = new O()\ndef i = o.new I()\n"

        assertEquals(emptyList(), parse(source, GroovyLanguageLevel.GROOVY_2_4).warnings)
    }

    @Test
    fun `syntax errors are not hidden by the level check`() {
        val result = parse("def x = (\n", GroovyLanguageLevel.GROOVY_2_4)

        assertTrue(result.hasErrors)
        assertTrue(result.problems.none { "was not checked" in it.message })
    }

    @Test
    fun `without a checker a level that needs one is reported as not checked`() {
        val result = parse(lambda, GroovyLanguageLevel.GROOVY_2_4) { setSyntaxVersionCheck(null) }

        val warning = result.warnings.single()
        assertEquals(
            "Language level GROOVY_2_4 was not checked: no syntax version checker is available",
            warning.message,
        )
        assertTrue(result.isSuccessful)
    }

    @Test
    fun `a level the bundled parser already reads needs no checker`() {
        assertEquals(
            emptyList(),
            parse(lambda, GroovyLanguageLevel.GROOVY_4_0) {
                setSyntaxVersionCheck(null)
            }.problems,
        )
    }

    @Test
    fun `a failing checker is reported as not checked`() {
        val result = parse(lambda, GroovyLanguageLevel.GROOVY_2_4) {
            setSyntaxVersionCheck { _, _, _ -> error("boom") }
        }

        assertTrue("was not checked: boom" in result.warnings.single().message)
    }

    @Test
    fun `a service entry naming a missing provider is reported as not checked`(@TempDir root: Path) {
        val services = Files.createDirectories(root.resolve("META-INF/services"))
        Files.writeString(services.resolve(GroovySyntaxVersionCheck::class.java.name), "example.MissingCheck\n")

        URLClassLoader(arrayOf(root.toUri().toURL()), null).use { loader ->
            val result = parse(lambda, GroovyLanguageLevel.GROOVY_2_4) {
                syntaxVersionCheckSource = { GroovySyntaxVersionChecks.find(loader) }
            }

            val warning = result.warnings.single()
            assertTrue("was not checked" in warning.message, warning.message)
            assertTrue("example.MissingCheck" in warning.message, warning.message)
            assertTrue(result.result.isPresent)
        }
    }

    @Test
    fun `a checker that does not link is reported as not checked`() {
        val result = parse(lambda, GroovyLanguageLevel.GROOVY_2_4) {
            setSyntaxVersionCheck { _, _, _ -> throw NoClassDefFoundError("example/Missing") }
        }

        assertTrue("example/Missing" in result.warnings.single().message)
        assertTrue(result.isSuccessful)
    }

    @Test
    fun `an unreadable source from the checker is reported as not checked`() {
        val result = parse(lambda, GroovyLanguageLevel.GROOVY_2_4) {
            setSyntaxVersionCheck { _, _, _ ->
                com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxCheckResult.NotParseable("odd")
            }
        }

        assertTrue("was not checked: odd" in result.warnings.single().message)
    }

    @Test
    fun `each level has a syntax version and 6_0 exists`() {
        assertEquals(
            listOf("2.4", "2.5", "3.0", "4.0", "5.0", "6.0"),
            GroovyLanguageLevel.entries.map { it.syntaxVersion.toString() },
        )
        assertEquals(GroovySyntaxVersion.V6_0, assertNotNull(GroovyLanguageLevel.GROOVY_6_0).syntaxVersion)
    }

    @Test
    fun `warnings are dropped when warning collection is off`() {
        val result = parse(record, GroovyLanguageLevel.GROOVY_3_0) { setCollectWarnings(false) }

        assertEquals(emptyList(), result.problems)
    }
}
