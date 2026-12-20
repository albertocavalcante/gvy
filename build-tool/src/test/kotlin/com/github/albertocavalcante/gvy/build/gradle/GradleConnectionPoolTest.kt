// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import io.mockk.mockk
import io.mockk.verify
import org.gradle.tooling.ProjectConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class GradleConnectionPoolTest {

    // Each test owns a fresh pool because shutdown permanently closes that pool.
    private val pool = ProjectConnectionPool(connect = { _, _ -> mockk<ProjectConnection>(relaxed = true) })

    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun cleanup() {
        pool.shutdown()
    }

    @Test
    fun `getConnection returns same instance for same project`() {
        val projectDir = tempDir.resolve("project1")
        projectDir.toFile().mkdirs()

        val conn1 = pool.getConnection(projectDir, null)
        val conn2 = pool.getConnection(projectDir, null)

        assertSame(conn1, conn2, "Should return same connection instance for same project")
        assertEquals(1, pool.getActiveConnectionCount())
    }

    @Test
    fun `getConnection returns different instances for different projects`() {
        val project1 = tempDir.resolve("project1")
        val project2 = tempDir.resolve("project2")
        project1.toFile().mkdirs()
        project2.toFile().mkdirs()

        val conn1 = pool.getConnection(project1, null)
        val conn2 = pool.getConnection(project2, null)

        assertNotSame(conn1, conn2, "Should return different instances for different projects")
        assertEquals(2, pool.getActiveConnectionCount())
    }

    @Test
    fun `getConnection differentiates by user home`() {
        val projectDir = tempDir.resolve("project1")
        projectDir.toFile().mkdirs()
        val userHome1 = tempDir.resolve("home1").toFile()
        val userHome2 = tempDir.resolve("home2").toFile()

        val conn1 = pool.getConnection(projectDir, userHome1)
        val conn2 = pool.getConnection(projectDir, userHome2)
        val conn3 = pool.getConnection(projectDir, null) // Default home

        assertNotSame(conn1, conn2, "Should differentiate by user home 1 vs 2")
        assertNotSame(conn1, conn3, "Should differentiate by user home 1 vs default")
        assertEquals(3, pool.getActiveConnectionCount())
    }

    @Test
    fun `closeConnection removes connection from pool`() {
        val projectDir = tempDir.resolve("project1")
        projectDir.toFile().mkdirs()

        val connection = pool.getConnection(projectDir, null)
        assertEquals(1, pool.getActiveConnectionCount())

        pool.closeConnection(projectDir)
        assertEquals(0, pool.getActiveConnectionCount())
        verify(exactly = 1) { connection.close() }
    }

    @Test
    fun `closeConnection removes all variants for project`() {
        val projectDir = tempDir.resolve("project1")
        projectDir.toFile().mkdirs()
        val userHome = tempDir.resolve("home1").toFile()

        val defaultConnection = pool.getConnection(projectDir, null)
        val isolatedConnection = pool.getConnection(projectDir, userHome)
        assertEquals(2, pool.getActiveConnectionCount())

        pool.closeConnection(projectDir)
        assertEquals(0, pool.getActiveConnectionCount())
        verify(exactly = 1) { defaultConnection.close() }
        verify(exactly = 1) { isolatedConnection.close() }
    }

    @Test
    fun `shutdown clears all connections`() {
        val project1 = tempDir.resolve("project1")
        val project2 = tempDir.resolve("project2")
        project1.toFile().mkdirs()
        project2.toFile().mkdirs()

        val connection1 = pool.getConnection(project1, null)
        val connection2 = pool.getConnection(project2, null)
        assertEquals(2, pool.getActiveConnectionCount())

        pool.shutdown()
        assertEquals(0, pool.getActiveConnectionCount())
        verify(exactly = 1) { connection1.close() }
        verify(exactly = 1) { connection2.close() }
    }

    @Test
    fun `getStats returns valid string`() {
        val projectDir = tempDir.resolve("project1")
        projectDir.toFile().mkdirs()
        pool.getConnection(projectDir, null)

        val stats = pool.getStats()
        assertTrue(stats.contains("connections=1"))
        assertTrue(stats.contains("project1"))
    }
}
