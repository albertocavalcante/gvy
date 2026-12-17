// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.DiagnosticSeverity
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/**
 * Pins the severity of the six kept Jenkins CPS rules through the real provider on a `Jenkinsfile`: all Warning, none
 * Error. The kb severity policy allows Error only with executed, context-backed, decidable and exact evidence, and a
 * sandboxed runtime claim stays inferred until the oracle lanes (#2723 L1, #2713 L2) exist (#2257). Raising a rule
 * back to Error must change this test together with that evidence.
 */
class JenkinsCpsSeverityTest {

    @TempDir
    lateinit var root: Path

    private fun context() = object : WorkspaceContext {
        override val root: Path = this@JenkinsCpsSeverityTest.root
        override fun getConfiguration() = object : DiagnosticConfiguration {
            override val isEnabled = true
            override val propertiesFile: String? = null
            override val autoDetectConfig = true
        }
    }

    @Test
    fun `every kept Jenkins CPS rule reports at Warning on a Jenkinsfile`() {
        val file = root.resolve("Jenkinsfile").apply { writeText(ALL_KEPT_FIRE) }
        val diagnostics = runBlocking {
            CodeNarcDiagnosticProvider(context()).analyze(ALL_KEPT_FIRE, file.toUri())
        }
        val severities = diagnostics
            .filter { it.code?.left in CPS_RULES }
            .groupBy({ it.code.left }, { it.severity })
            .mapValues { (_, severities) -> severities.toSet() }

        assertEquals(CPS_RULES.associateWith { setOf(DiagnosticSeverity.Warning) }, severities)
    }
}
