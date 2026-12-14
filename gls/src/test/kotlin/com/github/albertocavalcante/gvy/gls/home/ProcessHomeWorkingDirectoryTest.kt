// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.home

import com.github.albertocavalcante.gvy.build.maven.AetherSessionFactory
import com.github.albertocavalcante.gvy.common.home.ProcessHome
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigationService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ProcessHomeWorkingDirectoryTest {
    private val workingDirectory = File("").absoluteFile
    private var savedHome: String? = null
    private var entriesBefore: Set<String> = emptySet()

    private fun entries(): Set<String> = workingDirectory.list()?.toSet().orEmpty()

    @BeforeEach
    fun snapshot() {
        savedHome = System.getProperty("user.home")
        entriesBefore = entries()
    }

    @AfterEach
    fun cleanUp() {
        val previous = savedHome
        if (previous != null) System.setProperty("user.home", previous) else System.clearProperty("user.home")
        // Only what a regression of this rule creates; anything else new here belongs to someone else.
        (entries() - entriesBefore).filter { it in STRAY_ENTRIES }
            .forEach { File(workingDirectory, it).deleteRecursively() }
    }

    @Test
    fun `default directories leave the working directory untouched when no home can be resolved`() {
        System.setProperty("user.home", "?")
        ProcessHome.install(homeEnvironment = null)

        AetherSessionFactory.getCacheDirectory()
        Files.createDirectories(AetherSessionFactory.resolveLocalRepository())
        SourceNavigationService()

        assertEquals(emptySet(), entries() - entriesBefore, "created under $workingDirectory")
    }

    private companion object {
        val STRAY_ENTRIES = setOf("?", ".m2", "null")
    }
}
