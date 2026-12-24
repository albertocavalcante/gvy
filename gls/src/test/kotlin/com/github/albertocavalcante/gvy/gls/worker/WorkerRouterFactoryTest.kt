// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.worker

import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.test.parseGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionSource
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WorkerRouterFactoryTest {

    @Test
    fun `uses configured worker descriptors when provided`() {
        val config = ServerConfiguration.fromMap(
            mapOf(
                "groovy.workers" to listOf(
                    mapOf(
                        "id" to "legacy",
                        "minVersion" to "2.0.0",
                        "maxVersion" to "2.4.0",
                        "connector" to "in-process",
                    ),
                ),
            ),
        )

        val router = WorkerRouterFactory.fromConfig(config)
        val info = GroovyVersionInfo(parseGroovyVersion("2.3.0"), GroovyVersionSource.RUNTIME)

        val selected = router.select(info)

        assertNotNull(selected)
        assertEquals("legacy", selected.id)
    }

    @Test
    fun `invalid maxVersion rejects descriptor`() {
        val config = ServerConfiguration.fromMap(
            mapOf(
                "groovy.workers" to listOf(
                    mapOf(
                        "id" to "legacy",
                        "minVersion" to "2.0.0",
                        "maxVersion" to "invalid",
                        "connector" to "in-process",
                    ),
                ),
            ),
        )

        val router = WorkerRouterFactory.fromConfig(config)
        val info = GroovyVersionInfo(parseGroovyVersion("4.0.0"), GroovyVersionSource.RUNTIME)

        val selected = router.select(info)

        assertNotNull(selected)
        assertEquals("in-process-default", selected.id)
    }

    @Test
    fun `inverted version range rejects descriptor`() {
        val config = ServerConfiguration.fromMap(
            mapOf(
                "groovy.workers" to listOf(
                    mapOf(
                        "id" to "legacy",
                        "minVersion" to "3.0.0",
                        "maxVersion" to "2.0.0",
                        "connector" to "in-process",
                    ),
                ),
            ),
        )

        val router = WorkerRouterFactory.fromConfig(config)
        val inverted = router.select(GroovyVersionInfo(parseGroovyVersion("3.0.0"), GroovyVersionSource.RUNTIME))
        val loaded = router.select(GroovyVersionInfo(parseGroovyVersion("4.0.33"), GroovyVersionSource.RUNTIME))

        // The inverted descriptor is dropped, so only the default worker (the loaded 4.0 line) can be selected.
        assertNull(inverted)
        assertNotNull(loaded)
        assertEquals("in-process-default", loaded.id)
    }

    @Test
    fun `duplicate ids ignore later entries`() {
        val config = ServerConfiguration.fromMap(
            mapOf(
                "groovy.workers" to listOf(
                    mapOf(
                        "id" to "duplicate",
                        "minVersion" to "2.0.0",
                        "maxVersion" to "2.4.0",
                        "connector" to "in-process",
                    ),
                    mapOf(
                        "id" to "duplicate",
                        "minVersion" to "3.0.0",
                        "maxVersion" to "4.0.0",
                        "connector" to "in-process",
                    ),
                ),
            ),
        )

        val router = WorkerRouterFactory.fromConfig(config)
        val info = GroovyVersionInfo(parseGroovyVersion("3.5.0"), GroovyVersionSource.RUNTIME)

        val selected = router.select(info)

        assertNull(selected)
    }
}
