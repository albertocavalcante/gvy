// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetOrigin
import io.mockk.mockk
import io.mockk.verify
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TargetVersionNoticesTest {
    private val client = mockk<LanguageClient>(relaxed = true)
    private val notices = TargetVersionNotices(
        client = { client },
        workspaceRoot = { Path.of("/w") },
        loaded = { GroovyVersion.parse("4.0.33") },
    )

    private fun target(raw: String, origin: TargetOrigin = TargetOrigin.DEPENDENCY, jenkins: Boolean = false) =
        TargetGroovyVersion(requireNotNull(GroovyVersion.parse(raw)), origin, jenkins || origin == TargetOrigin.JENKINS)

    private fun shown() = mutableListOf<MessageParams>().also { list ->
        verify(atLeast = 0) { client.showMessage(capture(list)) }
    }

    @Test
    fun `an older target is announced once with both versions and its source`() {
        repeat(3) { notices.observe(target("2.4.21")) }

        val messages = shown()
        assertEquals(1, messages.size)
        assertEquals(MessageType.Warning, messages.single().type)
        assertTrue(messages.single().message.contains("Groovy 2.4.21 (from the project's Groovy dependency)"))
        assertTrue(messages.single().message.contains("Groovy 4.0.33"))
        assertEquals(listOf("workspace"), notices.snapshot().map { it.context })
        assertTrue(notices.snapshot().single().mismatch)
    }

    @Test
    fun `a newer target is announced too`() {
        notices.observe(target("6.0.2"))

        assertEquals(1, shown().size)
    }

    @Test
    fun `a matching line or an unknown target says nothing`() {
        notices.observe(target("4.0.30"))
        notices.observe(null)

        assertTrue(shown().isEmpty())
        assertTrue(notices.snapshot().none { it.mismatch })
    }

    @Test
    fun `Jenkins and the workspace are separate contexts, each announced once`() {
        notices.observe(target("2.5.0"))
        notices.observe(target("2.4.21", TargetOrigin.JENKINS))
        notices.observe(target("2.4.21", TargetOrigin.JENKINS))

        val messages = shown()
        assertEquals(2, messages.size)
        assertTrue(messages.last().message.contains("which Jenkins runs"))
    }

    @Test
    fun `an override is named`() {
        notices.observe(target("6.0.2", TargetOrigin.OVERRIDE))

        assertTrue(shown().single().message.contains("from the groovy.language.version setting"))
    }

    @Test
    fun `an override that retargets Jenkins files clears the Jenkins context`() {
        notices.observe(target("2.4.21", TargetOrigin.JENKINS))
        assertTrue(notices.snapshot().single { it.context == "jenkins" }.mismatch)

        notices.observe(target("4.0.33", TargetOrigin.OVERRIDE, jenkins = true))

        val jenkins = notices.snapshot().single { it.context == "jenkins" }
        assertFalse(jenkins.mismatch)
        assertEquals("override", jenkins.source)
    }

    @Test
    fun `the Jenkins notice speaks of pipeline and library files`() {
        notices.observe(target("2.4.21", TargetOrigin.JENKINS))

        assertTrue(
            shown().single().message.startsWith("Jenkins pipeline and shared-library files target Groovy 2.4.21"),
        )
    }

    @Test
    fun `an invalid override is reported once`() {
        repeat(2) { notices.invalidOverride("six") }

        val messages = shown()
        assertEquals(1, messages.size)
        assertTrue(messages.single().message.contains("groovy.language.version"))
        assertTrue(messages.single().message.contains("six"))
    }
}
