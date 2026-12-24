// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.version

import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TargetVersionResolverTest {
    private val pipeline = URI.create("file:///w/Jenkinsfile")
    private val other = URI.create("file:///w/src/A.groovy")

    private fun info(raw: String, source: GroovyVersionSource) =
        GroovyVersionInfo(requireNotNull(GroovyVersion.parse(raw)), source)

    private fun resolver(selection: GroovyVersionInfo?) =
        TargetVersionResolver({ selection }, isJenkinsFile = { it == pipeline })

    @Test
    fun `an override wins, even for a Jenkins file`() {
        val resolver = resolver(info("5.0.0", GroovyVersionSource.OVERRIDE))

        assertEquals(TargetOrigin.OVERRIDE, resolver.forFile(pipeline)?.origin)
        assertEquals("5.0.0", resolver.forFile(other)?.display)
    }

    @Test
    fun `a Jenkins file targets 2_4_21 over the workspace dependency`() {
        val target = resolver(info("4.0.33", GroovyVersionSource.DEPENDENCY)).forFile(pipeline)

        assertEquals("2.4.21", target?.display)
        assertEquals(TargetOrigin.JENKINS, target?.origin)
    }

    @Test
    fun `a Jenkins file has a target even when nothing else is known`() {
        assertEquals(TargetOrigin.JENKINS, resolver(null).forFile(pipeline)?.origin)
        assertEquals(
            TargetOrigin.JENKINS,
            resolver(info("4.0.33", GroovyVersionSource.RUNTIME)).forFile(pipeline)?.origin,
        )
    }

    @Test
    fun `other files take the dependency version`() {
        val target = resolver(info("3.0.25", GroovyVersionSource.DEPENDENCY)).forFile(other)

        assertEquals("3.0.25", target?.display)
        assertEquals(TargetOrigin.DEPENDENCY, target?.origin)
    }

    @Test
    fun `the runtime fallback is not a target`() {
        assertNull(resolver(info("4.0.33", GroovyVersionSource.RUNTIME)).forFile(other))
        assertNull(resolver(null).forFile(other))
    }
}
