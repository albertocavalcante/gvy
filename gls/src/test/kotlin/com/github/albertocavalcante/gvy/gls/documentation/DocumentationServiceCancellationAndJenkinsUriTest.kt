// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.jenkins.JenkinsPluginManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import org.codehaus.groovy.ast.ASTNode
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.URI

class DocumentationServiceCancellationAndJenkinsUriTest {

    @Test
    fun `DocumentationService rethrows CancellationException from provider`() {
        val provider = mockk<PluggableDocProvider> {
            every { name } returns "cancelling-provider"
            every { priority } returns 10
            every { canHandle(any(), any()) } returns true
            every { generateDoc(any(), any(), any()) } throws CancellationException("cancelled")
        }
        val service = DocumentationService(listOf(provider))
        val node = mockk<ASTNode>()
        val model = mockk<GroovyAstModel>()

        assertThrows(CancellationException::class.java) {
            service.getDocumentation(node, model, URI.create("file:///Sample.groovy"))
        }
    }

    @Test
    fun `JenkinsDocProvider handles opaque URIs safely and ignores plain groovy files without context`() {
        val provider = JenkinsDocProvider(mockk<JenkinsPluginManager>(), jenkinsContext = null)
        val node = mockk<ASTNode>()

        assertFalse(provider.canHandle(node, URI.create("untitled:Untitled-1")))
        assertFalse(provider.canHandle(node, URI.create("file:///src/main/groovy/App.groovy")))
    }
}
