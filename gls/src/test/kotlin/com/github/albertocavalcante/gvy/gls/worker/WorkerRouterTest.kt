// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.worker

import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionRange
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionSource
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WorkerRouterTest {

    @Test
    fun `selects worker matching resolved groovy version and required features`() {
        val router = WorkerRouter(
            listOf(
                descriptor(
                    id = "worker-ast",
                    range = GroovyVersionRange(
                        parseVersion("2.5.0"),
                        parseVersion("4.0.0"),
                    ),
                    features = setOf(WorkerFeature.AST),
                ),
                descriptor(
                    id = "worker-symbols",
                    range = GroovyVersionRange(
                        parseVersion("3.0.0"),
                        parseVersion("4.0.0"),
                    ),
                    features = setOf(WorkerFeature.AST, WorkerFeature.SYMBOLS),
                ),
            ),
        )

        val selected = router.select(
            groovyVersionInfo("3.0.9"),
            requiredFeatures = setOf(WorkerFeature.SYMBOLS),
        )

        assertEquals("worker-symbols", selected?.id)
    }

    @Test
    fun `returns null when no worker matches`() {
        val router = WorkerRouter(
            listOf(
                descriptor(
                    id = "worker-legacy",
                    range = GroovyVersionRange(
                        parseVersion("2.0.0"),
                        parseVersion("2.5.0"),
                    ),
                    features = emptySet(),
                ),
            ),
        )

        val selected = router.select(
            groovyVersionInfo("3.0.0"),
            requiredFeatures = emptySet(),
        )

        assertNull(selected)
    }

    private fun groovyVersionInfo(version: String) = GroovyVersionInfo(
        version = parseVersion(version),
        source = GroovyVersionSource.DEPENDENCY,
    )

    private fun parseVersion(version: String): GroovyVersion =
        requireNotNull(GroovyVersion.parse(version)) { "Invalid Groovy version: $version" }

    private fun descriptor(id: String, range: GroovyVersionRange, features: Set<WorkerFeature>) = WorkerDescriptor(
        id = id,
        supportedRange = range,
        capabilities = WorkerCapabilities(features = features),
        connector = WorkerConnector.InProcess,
    )
}

class DefaultWorkerDescriptorTest {
    private fun info(raw: String) =
        GroovyVersionInfo(requireNotNull(GroovyVersion.parse(raw)), GroovyVersionSource.DEPENDENCY)

    @Test
    fun `the default worker supports only the loaded compiler line`() {
        val router = WorkerRouter(defaultWorkerDescriptors("4.0.33"))

        assertEquals("in-process-default", router.select(info("4.0.0"))?.id)
        assertEquals("in-process-default", router.select(info("4.0.33"))?.id)
        assertEquals("in-process-default", router.select(info("4.0.99-SNAPSHOT"))?.id)
        assertEquals("in-process-default", router.select(info("4.0.0-rc-1"))?.id)
        assertEquals("in-process-default", router.select(info("4.0.0-beta-2"))?.id)
    }

    @Test
    fun `other lines select no worker, so the default session still parses them`() {
        val router = WorkerRouter(defaultWorkerDescriptors("4.0.33"))

        listOf("2.4.21", "3.0.25", "4.1.0", "5.0.0", "6.0.2").forEach { version ->
            assertNull(router.select(info(version)), version)
        }
    }

    @Test
    fun `the range follows the compiler that is loaded`() {
        val worker = defaultWorkerDescriptors("5.0.8").single()

        // The bound sits below 5.0.0, so pre-releases of the line are inside it.
        assertEquals("5.0.0-alpha-1", worker.supportedRange.minInclusive.raw)
        assertEquals(true, worker.supportedRange.contains(requireNotNull(GroovyVersion.parse("5.0.8"))))
        assertEquals(false, worker.supportedRange.contains(requireNotNull(GroovyVersion.parse("4.0.33"))))
    }
}
