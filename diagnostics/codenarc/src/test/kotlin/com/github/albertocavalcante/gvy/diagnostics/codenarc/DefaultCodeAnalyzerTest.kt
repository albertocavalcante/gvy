// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DefaultCodeAnalyzerTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `safe file name uses the final path segment`() {
        val analyzer = DefaultCodeAnalyzer()

        val safe = analyzer.resolveSafeFileName("some/dir/Example.groovy")

        assertEquals("Example.groovy", safe)
    }

    @Test
    fun `safe file name falls back when the path is invalid`() {
        val analyzer = DefaultCodeAnalyzer()

        val safe = analyzer.resolveSafeFileName("\u0000")

        assertEquals("script.groovy", safe)
    }

    @Test
    fun `safe file name rejects dot and parent traversal segments`() {
        val analyzer = DefaultCodeAnalyzer()

        assertEquals("script.groovy", analyzer.resolveSafeFileName("."))
        assertEquals("script.groovy", analyzer.resolveSafeFileName(".."))
        assertEquals("script.groovy", analyzer.resolveSafeFileName("   "))
    }

    @Test
    fun `analyzing a file named ruleset groovy does not overwrite fallback ruleset`() {
        val analyzer = DefaultCodeAnalyzer(rulesetFilePathProvider = { error("cache unavailable") })
        val results = analyzer.analyze(
            sourceCode = "throw new RuntimeException('must not execute as ruleset')",
            fileName = "ruleset.groovy",
            rulesetContent = "ruleset { TrailingWhitespace }",
        )

        assertEquals(1, results.getTotalNumberOfFiles(true))
    }

    @Test
    fun `ruleset file fallback writes a per analysis ruleset file`() {
        val analyzer = DefaultCodeAnalyzer(rulesetFilePathProvider = { error("boom") })
        val rulesetContent = "ruleset { TrailingWhitespace }"

        val rulesetFile = analyzer.resolveRulesetFile(dir, rulesetContent)

        assertEquals(dir.resolve("ruleset.groovy"), rulesetFile)
        assertTrue(Files.exists(rulesetFile))
        assertEquals(rulesetContent, Files.readString(rulesetFile))
    }

    @Test
    fun `ruleset file uses the provider path when available`() {
        val cachedRuleset = dir.resolve("cached.groovy").also {
            Files.writeString(it, "cached")
        }
        val analyzer = DefaultCodeAnalyzer(rulesetFilePathProvider = { cachedRuleset })

        val rulesetFile = analyzer.resolveRulesetFile(dir, "ruleset { TrailingWhitespace }")

        assertEquals(cachedRuleset, rulesetFile)
        assertTrue(Files.exists(rulesetFile))
        assertTrue(!Files.exists(dir.resolve("ruleset.groovy")))
    }

    @Test
    fun `caches instantiated RuleSet across runs and invalidates on ruleset or properties changes`() {
        var builds = 0
        val analyzer = DefaultCodeAnalyzer(CompiledRuleSetCache()) { builds++ }
        val trailingRuleset = "ruleset { TrailingWhitespace }"

        val first = analyzer.analyze("def a = 1   \n", "First.groovy", trailingRuleset)
        val second = analyzer.analyze("def b = 2   \n", "Second.groovy", trailingRuleset)

        assertEquals(1, builds)
        assertEquals(1, first.getNumberOfViolationsWithPriority(3, true))
        assertEquals(1, second.getNumberOfViolationsWithPriority(3, true))

        // Different ruleset content triggers a cache miss and rebuild.
        val newline = analyzer.analyze("def c = 3", "Third.groovy", "ruleset { FileEndsWithoutNewline }")
        assertEquals(2, builds)
        assertEquals(1, newline.getNumberOfViolationsWithPriority(3, true))

        // Adding a properties file invalidates the key; repeated runs with unchanged properties hit the cache.
        val props = Files.writeString(dir.resolve("codenarc.properties"), "TrailingWhitespace.priority=1\n")
        val withPropsFirst = analyzer.analyze("def d = 4   \n", "Fourth.groovy", trailingRuleset, props.toString())
        val withPropsSecond = analyzer.analyze("def e = 5   \n", "Fifth.groovy", trailingRuleset, props.toString())

        assertEquals(3, builds)
        assertEquals(1, withPropsFirst.getNumberOfViolationsWithPriority(1, true))
        assertEquals(1, withPropsSecond.getNumberOfViolationsWithPriority(1, true))

        // Modifying the properties file on disk invalidates the cached RuleSet.
        Files.writeString(props, "TrailingWhitespace.priority=2\n")
        val withUpdatedProps = analyzer.analyze("def f = 6   \n", "Sixth.groovy", trailingRuleset, props.toString())

        assertEquals(4, builds)
        assertEquals(0, withUpdatedProps.getNumberOfViolationsWithPriority(1, true))
        assertEquals(1, withUpdatedProps.getNumberOfViolationsWithPriority(2, true))
    }

    @Test
    fun `in-memory analysis preserves filename rules, selectors, and AnalysisPhaseSource later-phase rules`() {
        val analyzer = DefaultCodeAnalyzer(CompiledRuleSetCache())

        // Filename inspection rule (ClassNameSameAsFilename) sees sanitized SourceString name.
        val mismatch = analyzer.analyze("class Bar {}\n", "sub/dir/Foo.groovy", "ruleset { ClassNameSameAsFilename }")
        val matching = analyzer.analyze("class Bar {}\n", "sub/dir/Bar.groovy", "ruleset { ClassNameSameAsFilename }")
        assertEquals(1, mismatch.getNumberOfViolationsWithPriority(2, true))
        assertEquals(0, matching.getNumberOfViolationsWithPriority(2, true))

        // applyToFileNames selector matches only the target file name.
        val selectorRuleset = "ruleset { FileEndsWithoutNewline { applyToFileNames = 'Target.groovy' } }"
        val targetResult = analyzer.analyze("def x = 1", "Target.groovy", selectorRuleset)
        val otherResult = analyzer.analyze("def x = 1", "Other.groovy", selectorRuleset)
        assertEquals(1, targetResult.getNumberOfViolationsWithPriority(3, true))
        assertEquals(0, otherResult.getNumberOfViolationsWithPriority(3, true))

        // Later-phase rule (SEMANTIC_ANALYSIS via AnalysisPhaseSource) fires on valid code and reports skipped rules.
        val phaseRuleset = "ruleset { MissingOverrideAnnotation }"
        val validOutcome = analyzer.analyzeWithReport(
            "interface Greeter { String greet() }\nclass Impl implements Greeter { String greet() { 'hi' } }\n",
            "Impl.groovy",
            phaseRuleset,
        )
        assertEquals(1, validOutcome.results.getNumberOfViolationsWithPriority(3, true))
        assertNull(validOutcome.skippedRules)

        val skippedOutcome = analyzer.analyzeWithReport(
            "import absent.MissingType\nclass Broken { MissingType value }\n",
            "Broken.groovy",
            phaseRuleset,
        )
        assertEquals(listOf("MissingOverrideAnnotation"), assertNotNull(skippedOutcome.skippedRules).ruleNames)
    }

    @Test
    fun `analysis leaves no per-run temp directories behind in baseTempDir`() {
        val props = Files.writeString(dir.resolve("codenarc.properties"), "TrailingWhitespace.priority=1\n")
        val cachedAnalyzer = DefaultCodeAnalyzer(CompiledRuleSetCache())
        val fallbackAnalyzer = DefaultCodeAnalyzer(rulesetFilePathProvider = { error("cache unavailable") })

        cachedAnalyzer.analyze("def a = 1   \n", "Cached.groovy", "ruleset { TrailingWhitespace }")
        cachedAnalyzer.analyze("def b = 2   \n", "Props.groovy", "ruleset { TrailingWhitespace }", props.toString())
        fallbackAnalyzer.analyze("def c = 3   \n", "Fallback.groovy", "ruleset { TrailingWhitespace }")

        val leftovers = Files.list(DefaultCodeAnalyzer.baseTempDir).use { stream ->
            stream.map { it.fileName.toString() }
                .filter { it != "rulesets" && it != JenkinsPipelineAnnotations.DIRECTORY_NAME }
                .toList()
        }
        assertEquals(emptyList(), leftovers)
    }
}
