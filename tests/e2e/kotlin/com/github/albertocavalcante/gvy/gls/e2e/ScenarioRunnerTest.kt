// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.fail
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.nio.file.Path
import kotlin.io.path.exists

// Scenarios are isolated (stdio + per-scenario workspace/Gradle home) so JUnit can execute
// dynamic tests concurrently when junit.jupiter.execution.parallel.enabled=true is configured.
@Execution(ExecutionMode.CONCURRENT)
class ScenarioRunnerTest {
    private val loader = ScenarioLoader()
    private val sessionFactory = LanguageServerSessionFactory()
    private val executor = ScenarioExecutor(sessionFactory)

    @TestFactory
    fun endToEndScenarios(): List<DynamicTest> {
        val scenarioDir = resolveScenarioDirectory()
        val filter = System.getProperty("groovy.lsp.e2e.filter")
        val shard = ScenarioShard.resolve(System.getProperty("groovy.lsp.e2e.shard"))
        val filtered = loader.loadAll(scenarioDir)
            .filter { definition ->
                filter.isNullOrBlank() || definition.scenario.name.contains(filter)
            }
            .sortedWith(compareBy<ScenarioDefinition>({ it.scenario.name }, { it.source }))
        val definitions = shard.slice(filtered)

        if (definitions.isEmpty()) {
            fail("No scenarios discovered under $scenarioDir")
        }

        return definitions.map { definition ->
            DynamicTest.dynamicTest(XfailOutcome.displayName(definition.scenario)) {
                ScenarioRunnerExecution.run(definition, executor)
            }
        }
    }

    private fun resolveScenarioDirectory(): Path {
        val raw = resolveScenarioDir() // Use shared helper that supports both Gradle and Bazel
        val path = Path.of(raw)
        require(path.exists()) {
            "Scenario directory '$raw' does not exist (resolved to $path)"
        }
        return path
    }
}
