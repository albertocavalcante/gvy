// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JenkinsFileDetectorSecurityTest {

    @Test
    @Timeout(5, unit = TimeUnit.SECONDS)
    fun `many recursive segments do not cause exponential glob expansion`(@TempDir workspace: Path) {
        val pathological = "**/a/".repeat(25) + "*.groovy"
        val detector = JenkinsFileDetector(listOf(pathological))
        val candidate = workspace.resolve("a/test.groovy").toUri()

        assertFalse(detector.isJenkinsFile(candidate, WorkspaceRoots.of(workspace)))
    }

    @Test
    @Timeout(5, unit = TimeUnit.SECONDS)
    fun `adjacent recursive segments collapse and still match`(@TempDir workspace: Path) {
        val redundant = "**/**/**/**/vars/*.groovy"
        val detector = JenkinsFileDetector(listOf(redundant))
        val candidate = workspace.resolve("vars/deploy.groovy").toUri()

        assertTrue(detector.isJenkinsFile(candidate, WorkspaceRoots.of(workspace)))
    }

    @Test
    @Timeout(5, unit = TimeUnit.SECONDS)
    fun `escaped literal star segment before recursive wildcard preserves nested matches`(@TempDir workspace: Path) {
        val pattern = """foo\**/**/build.groovy"""
        val detector = JenkinsFileDetector(listOf(pattern))
        val nested = workspace.resolve("foo*bar/nested/build.groovy").toUri()
        val direct = workspace.resolve("foo*bar/build.groovy").toUri()

        assertTrue(detector.isJenkinsFile(nested, WorkspaceRoots.of(workspace)))
        assertTrue(detector.isJenkinsFile(direct, WorkspaceRoots.of(workspace)))
    }
}
