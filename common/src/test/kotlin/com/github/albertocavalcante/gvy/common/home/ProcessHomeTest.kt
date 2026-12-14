// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.home

import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ProcessHomeTest {
    private var saved: String? = null

    @BeforeTest
    fun save() {
        saved = System.getProperty("user.home")
    }

    @AfterTest
    fun restore() {
        saved?.let { System.setProperty("user.home", it) } ?: System.clearProperty("user.home")
    }

    @Test
    fun `unusable user home falls through to HOME`() {
        val unusable = listOf("?", "/", "home/x", ".", "", "   ", null, "bad\u0000path")
        for (value in unusable) {
            assertEquals(Path.of("/Users/a"), ProcessHome.resolve(value, "/Users/a"), "user.home=$value")
        }
    }

    @Test
    fun `unusable HOME yields no home`() {
        for (value in listOf("rel/home", "", "  ", "/", null, "?", "bad\u0000path")) {
            assertNull(ProcessHome.resolve("?", value), "HOME=$value")
        }
    }

    @Test
    fun `valid user home wins over HOME`() {
        assertEquals(Path.of("/Users/b"), ProcessHome.resolve("/Users/b", "/Users/a"))
    }

    @Test
    fun `install sets the property to the resolved home`() {
        System.setProperty("user.home", "?")
        assertEquals(Path.of("/Users/a"), ProcessHome.install("/Users/a"))
        assertEquals("/Users/a", System.getProperty("user.home"))
    }

    @Test
    fun `install clears the property when there is no home`() {
        System.setProperty("user.home", "?")
        assertNull(ProcessHome.install(null))
        assertNull(System.getProperty("user.home"))
    }
}
