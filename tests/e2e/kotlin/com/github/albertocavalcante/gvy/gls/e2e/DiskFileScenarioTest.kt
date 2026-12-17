// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.nio.file.Files
import java.nio.file.Path

/** Runs disk steps through the real executor, which owns workspace creation and cleanup. */
@Isolated
class DiskFileScenarioTest {
    @TempDir
    lateinit var tempDir: Path
    private lateinit var workspace: Path
    private val session = mockk<LanguageServerSession>(relaxed = true)
    private val factory = mockk<LanguageServerSessionFactory>()

    @BeforeEach
    fun prepareWorkspace() {
        workspace = Files.createDirectory(tempDir.resolve("workspace"))
        mockkObject(WorkspaceFixture)
        every { WorkspaceFixture.materialize(any(), any()) } returns workspace
        every { WorkspaceFixture.cleanup(any()) } answers { callOriginal() }
        every { factory.start(any(), any()) } returns session
    }

    @AfterEach
    fun restoreWorkspaceFixture() {
        unmockkObject(WorkspaceFixture)
    }

    private fun definition(steps: List<ScenarioStep>) = ScenarioDefinition(
        Scenario(name = "disk-scenario", steps = steps),
        source = tempDir.resolve("scenario.yaml").toString(),
    )

    @Test
    fun `disk steps change files and send nothing to the server`() {
        ScenarioExecutor(factory).execute(
            definition(
                listOf(
                    ScenarioStep.WriteFile("A.groovy", "class A {}"),
                    ScenarioStep.WriteFile("p/Out.groovy", "class Out {}", DiskRoot.OUTSIDE),
                    ScenarioStep.WriteFile("A.groovy", "class B {}"),
                    ScenarioStep.DeleteFile("p/Out.groovy", DiskRoot.OUTSIDE),
                ),
            ),
        )

        // No notification or request went out: the steps never reached the server, the endpoint or the client.
        verify(exactly = 0) { factory.start(any(), any()) }
        verify(exactly = 0) { session.server }
        verify(exactly = 0) { session.endpoint }
        verify(exactly = 0) { session.client }
    }

    @Test
    fun `the workspace and the outside root are both removed when the scenario ends`() {
        val outside = tempDir.resolve("workspace-outside")

        ScenarioExecutor(factory).execute(
            definition(listOf(ScenarioStep.WriteFile("p/Out.groovy", "class Out {}", DiskRoot.OUTSIDE))),
        )

        assertThat(workspace).doesNotExist()
        assertThat(outside).doesNotExist()
    }

    @Test
    fun `the outside root is removed even when a later step fails`() {
        val outside = tempDir.resolve("workspace-outside")

        assertThatThrownBy {
            ScenarioExecutor(factory).execute(
                definition(
                    listOf(
                        ScenarioStep.WriteFile("Out.groovy", "x", DiskRoot.OUTSIDE),
                        ScenarioStep.DeleteFile("Missing.groovy"),
                    ),
                ),
            )
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThat(workspace).doesNotExist()
        assertThat(outside).doesNotExist()
    }
}
