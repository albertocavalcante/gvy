// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import com.github.albertocavalcante.groovylsp.markdown.dsl.markdown
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.jenkins.JenkinsContext
import com.github.albertocavalcante.gvy.jenkins.JenkinsPluginManager
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import java.net.URI

/**
 * Documentation provider for Jenkins Pipeline steps.
 *
 * Provides rich documentation for Jenkins-specific constructs like:
 * - Pipeline steps (sh, withCredentials, stage, etc.)
 * - Global variables (env, params, currentBuild)
 * - Plugin-specific steps (kubernetes, docker, etc.)
 *
 * Higher priority (100) than default providers to take precedence.
 */
class JenkinsDocProvider(
    private val jenkinsPluginManager: JenkinsPluginManager = JenkinsPluginManager(),
    private val jenkinsContext: JenkinsContext? = null,
) : PluggableDocProvider {

    private companion object {
        private const val HIGH_PRIORITY = 100
    }

    override val name: String = "Jenkins Documentation Provider"
    override val priority: Int = HIGH_PRIORITY // High priority - check before generic Groovy

    override fun canHandle(node: ASTNode, documentUri: URI): Boolean {
        // Only handle if this looks like a Jenkinsfile
        return jenkinsContext?.isJenkinsFile(documentUri) ?: isLikelyJenkinsFile(documentUri)
    }

    private fun isLikelyJenkinsFile(uri: URI): Boolean {
        val path = uri.path?.lowercase() ?: return false
        return path.endsWith("jenkinsfile") ||
            path.endsWith(".jenkinsfile") ||
            path.contains("/vars/")
    }

    override fun generateDoc(node: ASTNode, model: GroovyAstModel, documentUri: URI): GroovyDocumentation? {
        // Handle method calls (potential Jenkins steps)
        if (node is MethodCallExpression) {
            return generateStepDoc(node)
        }

        return null
    }

    private fun generateStepDoc(methodCall: MethodCallExpression): GroovyDocumentation? {
        val stepName = methodCall.methodAsString ?: return null

        // Synchronous PluggableDocProvider.generateDoc contract bridging into suspend metadata resolution.
        @Suppress("RunBlockingInProduction")
        val metadata = runBlocking {
            jenkinsPluginManager.resolveStepMetadata(stepName)
        }

        return if (metadata != null) {
            val content = markdown {
                h3("`$stepName`")

                metadata.documentation?.let {
                    text(it)
                }

                text("**Plugin:** ${metadata.plugin}")

                if (metadata.parameters.isNotEmpty()) {
                    text("**Parameters:**")
                    list(
                        metadata.parameters.map { (paramName, param) ->
                            "`$paramName`: `${param.type}`${if (param.required == true) " *(required)*" else ""}"
                        },
                    )
                }
            }

            GroovyDocumentation.markdown(
                content = content,
                source = "Jenkins Plugin: ${metadata.plugin}",
            )
        } else {
            // Fallback: provide basic step info
            generateFallbackDoc(stepName)
        }
    }

    private fun generateFallbackDoc(stepName: String): GroovyDocumentation? {
        // Check if it's a known bundled step
        val knownSteps = setOf(
            "sh", "bat", "powershell", "echo", "error", "input",
            "node", "stage", "parallel", "steps", "script",
            "withEnv", "withCredentials", "timeout", "retry", "sleep",
            "dir", "deleteDir", "fileExists", "readFile", "writeFile",
            "checkout", "git", "stash", "unstash",
            "archiveArtifacts", "junit", "publishHTML",
        )

        return if (stepName in knownSteps) {
            GroovyDocumentation.markdown(
                content = markdown {
                    h3("`$stepName`")
                    text("Jenkins Pipeline step.")
                    link("View documentation", "https://www.jenkins.io/doc/pipeline/steps/")
                },
                source = "Jenkins Pipeline",
            )
        } else {
            null
        }
    }

    override fun getQuickNavigateInfo(node: ASTNode): String? {
        if (node is MethodCallExpression) {
            val stepName = node.methodAsString ?: return null
            return "Jenkins step: $stepName"
        }
        return null
    }
}
