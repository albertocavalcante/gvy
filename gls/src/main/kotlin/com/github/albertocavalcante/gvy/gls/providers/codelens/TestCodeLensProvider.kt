// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codelens

import com.github.albertocavalcante.groovyparser.ast.safePosition
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.converters.TokenAnchors
import com.github.albertocavalcante.gvy.spock.SpockFeatureExtractor
import com.github.albertocavalcante.gvy.testing.api.TestFramework
import com.github.albertocavalcante.gvy.testing.api.TestFrameworkDetector
import com.github.albertocavalcante.gvy.testing.api.TestItem
import com.github.albertocavalcante.gvy.testing.api.TestItemKind
import com.github.albertocavalcante.gvy.testing.registry.TestFrameworkRegistry
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.CodeLens
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.Range
import java.net.URI

/**
 * Parameters for creating a test CodeLens.
 */
private data class CodeLensParams(
    val range: Range,
    val title: String,
    val command: String,
    val uri: URI,
    val suite: String,
    val test: String,
    val framework: String? = null,
    val debug: Boolean = false,
)

/**
 * Provides CodeLens for test methods across all registered test frameworks.
 *
 * Shows CodeLens buttons above test classes and methods:
 * - Class-level: "$(play) Run All", "$(debug-alt) Debug All", "$(beaker) Coverage"
 * - Method-level: "$(play) Run", "$(debug-alt) Debug", "$(beaker) Coverage"
 *
 * Uses [TestFrameworkRegistry] to detect test classes and extract test items,
 * supporting Spock, JUnit 5, JUnit 4, TestNG, and any other registered frameworks.
 */
class TestCodeLensProvider(
    private val compilationService: GroovyCompilationService,
    private val registry: TestFrameworkRegistry = TestFrameworkRegistry.default,
) {
    private val logger = KotlinLogging.logger {}

    /**
     * Generate CodeLens for all test methods in a file.
     */
    fun provideCodeLenses(uri: URI): List<CodeLens> {
        val snapshot = compilationService.getCompiledSnapshot(uri) ?: return emptyList()
        return provideCodeLenses(uri, snapshot, captureDetectors())
    }

    internal fun captureDetectors(): List<TestFrameworkDetector> = registry.getDetectors()

    internal fun detectorsCurrent(captured: List<TestFrameworkDetector>): Boolean {
        val current = registry.getDetectors()
        return current.size == captured.size && current.indices.all { current[it] === captured[it] }
    }

    internal fun provideCodeLenses(
        uri: URI,
        snapshot: CompiledDocumentSnapshot,
        detectors: List<TestFrameworkDetector>,
    ): List<CodeLens> {
        val parseResult = snapshot.parseResult
        val anchors = TokenAnchors(snapshot.sourceText, parseResult.tokenIndex)
        val ast = parseResult.ast ?: return emptyList()
        val classLoader = parseResult.compilationUnit.classLoader

        val codeLenses = mutableListOf<CodeLens>()

        for (classNode in ast.classes) {
            val tests = detectors.firstOrNull { it.appliesTo(classNode, ast, classLoader) }
                ?.extractTests(classNode).orEmpty()
            if (tests.isEmpty() || classNode.isSynthetic) continue

            classNode.safePosition().getOrNull()?.let(anchors::declaration)?.let { range ->
                addClassLevelCodeLenses(tests, uri, codeLenses, range)
            }
            // A helper can share a feature's name and line. Only pair declarations in order
            // when every candidate is accounted for by the detector.
            val counts = tests.filter { it.kind == TestItemKind.METHOD }
                .groupingBy { it.name to it.line }.eachCount()
            val methods = classNode.methods.filterNot { it.isSynthetic }
                .groupBy { it.name to it.lineNumber }
                .mapValues { (key, declarations) ->
                    val candidates = if (declarations.size > 1 && tests.first().framework == TestFramework.SPOCK) {
                        declarations.filter(SpockFeatureExtractor::isFeatureMethod)
                    } else {
                        declarations
                    }
                    candidates.takeIf { it.size == counts[key] }?.let { ArrayDeque(it) }
                }
            addMethodLevelCodeLenses(tests, uri, codeLenses) { test ->
                val method = methods[test.name to test.line]?.removeFirstOrNull()
                method?.safePosition()?.getOrNull()?.let(anchors::declaration)
            }
        }

        logger.debug { "Generated ${codeLenses.size} CodeLenses for $uri" }
        return codeLenses
    }

    /**
     * Add class-level CodeLens (Run All, Debug All, Coverage).
     */
    private fun addClassLevelCodeLenses(
        tests: List<TestItem>,
        uri: URI,
        codeLenses: MutableList<CodeLens>,
        range: Range,
    ) {
        for (classTest in tests.filter { it.kind == TestItemKind.CLASS }) {
            // Run All Tests
            codeLenses.add(
                createCodeLens(
                    CodeLensParams(
                        range = range,
                        title = "$(play) Run All",
                        command = "groovy.test.run",
                        uri = uri,
                        suite = classTest.id,
                        test = "*",
                    ),
                ),
            )

            // Debug All Tests
            codeLenses.add(
                createCodeLens(
                    CodeLensParams(
                        range = range,
                        title = "$(debug-alt) Debug All",
                        command = "groovy.test.debug",
                        uri = uri,
                        suite = classTest.id,
                        test = "*",
                        debug = true,
                    ),
                ),
            )

            // Coverage
            codeLenses.add(
                createCodeLens(
                    CodeLensParams(
                        range = range,
                        title = "$(beaker) Coverage",
                        command = "groovy.test.runWithCoverage",
                        uri = uri,
                        suite = classTest.id,
                        test = "*",
                    ),
                ),
            )
        }
    }

    /**
     * Add method-level CodeLens (Run, Debug, Coverage).
     */
    private fun addMethodLevelCodeLenses(
        tests: List<TestItem>,
        uri: URI,
        codeLenses: MutableList<CodeLens>,
        rangeOf: (TestItem) -> Range?,
    ) {
        for (test in tests.filter { it.kind == TestItemKind.METHOD }) {
            val range = rangeOf(test) ?: continue
            val suite = test.parent ?: test.id.substringBeforeLast(".")

            codeLenses.add(
                createCodeLens(
                    CodeLensParams(
                        range = range,
                        title = "$(play) Run",
                        command = "groovy.test.run",
                        uri = uri,
                        suite = suite,
                        test = test.name,
                        framework = test.framework.name,
                    ),
                ),
            )

            codeLenses.add(
                createCodeLens(
                    CodeLensParams(
                        range = range,
                        title = "$(debug-alt) Debug",
                        command = "groovy.test.debug",
                        uri = uri,
                        suite = suite,
                        test = test.name,
                        framework = test.framework.name,
                        debug = true,
                    ),
                ),
            )

            codeLenses.add(
                createCodeLens(
                    CodeLensParams(
                        range = range,
                        title = "$(beaker) Coverage",
                        command = "groovy.test.runWithCoverage",
                        uri = uri,
                        suite = suite,
                        test = test.name,
                        framework = test.framework.name,
                    ),
                ),
            )
        }
    }

    /**
     * Create a CodeLens with the given parameters.
     */
    private fun createCodeLens(params: CodeLensParams): CodeLens {
        val args = mutableMapOf<String, Any>(
            "uri" to params.uri.toString(),
            "suite" to params.suite,
            "test" to params.test,
            "debug" to params.debug,
        )
        if (params.framework != null) {
            args["framework"] = params.framework
        }
        return CodeLens(params.range, Command(params.title, params.command, listOf(args)), null)
    }
}
