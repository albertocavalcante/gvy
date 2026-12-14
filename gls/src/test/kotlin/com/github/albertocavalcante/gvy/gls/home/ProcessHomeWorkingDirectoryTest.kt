// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.home

import com.github.albertocavalcante.gvy.build.maven.AetherSessionFactory
import com.github.albertocavalcante.gvy.common.home.ProcessHome
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigationService
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ProcessHomeWorkingDirectoryTest {
    private var saved: String? = null
    private val strayEntry = File("?")

    @BeforeTest
    fun save() {
        saved = System.getProperty("user.home")
        strayEntry.deleteRecursively()
    }

    @AfterTest
    fun restore() {
        saved?.let { System.setProperty("user.home", it) } ?: System.clearProperty("user.home")
        strayEntry.deleteRecursively()
    }

    @Test
    fun `default cache directory creates nothing in the working directory without a home`() {
        System.setProperty("user.home", "?")
        ProcessHome.install(homeEnvironment = null)

        runCatching { AetherSessionFactory.getCacheDirectory() }

        assertFalse(strayEntry.exists(), "a '?' entry was created under ${File(".").absoluteFile}")
    }

    @Test
    fun `server source services construct without a home`() {
        System.setProperty("user.home", "?")
        ProcessHome.install(homeEnvironment = null)

        SourceNavigationService()

        assertFalse(strayEntry.exists(), "a '?' entry was created under ${File(".").absoluteFile}")
    }
}
