// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.diagnostics.codenarc.AnalysisCompileProfile
import com.github.albertocavalcante.gvy.diagnostics.codenarc.HierarchicalRulesetResolver
import com.github.albertocavalcante.gvy.gls.codenarc.WorkspaceConfiguration
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

/** The server's CodeNarc resolver gives Jenkins-profile files Jenkins' default imports, other files none (#2257). */
class CodeNarcJenkinsCompileTest {
    @TempDir
    lateinit var root: Path

    private val configuration = ServerConfiguration()

    private val jenkinsProfile = AnalysisCompileProfile.JenkinsPipeline(
        JenkinsDefaultImports.STAR_IMPORTS,
        JenkinsDefaultImports.CLASS_IMPORTS,
    )

    /** The resolver and predicate exactly as the server wires them for [workspaceRoot]. */
    private fun serverResolver(
        workspaceRoot: Path,
        patterns: List<String> = configuration.jenkinsConfig.filePatterns,
    ): HierarchicalRulesetResolver = GroovyTextDocumentServiceOptions().codeNarcRulesetResolverFactory(
        jenkinsPipelineFilePredicate(patterns, WorkspaceRoots.of(workspaceRoot)),
    )

    private fun Path.write(relativePath: String, content: String = ""): Path {
        val file = resolve(relativePath)
        Files.createDirectories(file.parent)
        return Files.writeString(file, content)
    }

    private fun profileOf(
        workspaceRoot: Path,
        file: Path,
        patterns: List<String> = configuration.jenkinsConfig.filePatterns,
    ): AnalysisCompileProfile {
        val context = WorkspaceConfiguration(workspaceRoot, configuration)
        return serverResolver(workspaceRoot, patterns).resolve(context, file.toUri()).compileProfile
    }

    @Test
    fun `the server's resolver gives a Jenkinsfile Jenkins' imports and a plain script none`() {
        val jenkinsfile = root.write("Jenkinsfile", "echo 'x'\n")
        val script = root.write("scripts/tool.groovy")

        assertEquals(jenkinsProfile, profileOf(root, jenkinsfile))
        assertEquals(AnalysisCompileProfile.PlainGroovy, profileOf(root, script))
    }

    @Test
    fun `default vars pattern selects the Jenkins profile only for the workspace's own vars directory`() {
        val application = root.resolve("application")
        val nestedJenkinsfile = application.write("ci/Jenkinsfile", "echo 'x'\n")
        val testVars = application.write("test/vars/deployTest.groovy")
        val packageVars = application.write("src/main/groovy/com/acme/vars/Settings.groovy")
        val library = root.resolve("library")
        val rootVars = library.write("vars/deployApp.groovy", "def call() {}\n")

        assertEquals(jenkinsProfile, profileOf(application, nestedJenkinsfile), "nested Jenkinsfile")
        assertEquals(AnalysisCompileProfile.PlainGroovy, profileOf(application, testVars), "test/vars script")
        assertEquals(AnalysisCompileProfile.PlainGroovy, profileOf(application, packageVars), "vars package")
        assertEquals(jenkinsProfile, profileOf(library, rootVars), "root vars script")
    }

    // Outside a shared library the resolver's own vars/ branch never applies, so only the predicate decides.
    @Test
    fun `a configured pattern with a slash selects the Jenkins profile only under the workspace root`() {
        val patterns = listOf("pipelines/*.groovy")
        val application = root.resolve("application")
        val pipeline = application.write("pipelines/release.groovy", "echo 'x'\n")
        val example = application.write("examples/pipelines/release.groovy", "echo 'x'\n")

        assertEquals(jenkinsProfile, profileOf(application, pipeline, patterns))
        assertEquals(AnalysisCompileProfile.PlainGroovy, profileOf(application, example, patterns))
    }
}
