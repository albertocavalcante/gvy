// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.diagnostics.codenarc.AnalysisCompileProfile
import com.github.albertocavalcante.gvy.gls.codenarc.WorkspaceConfiguration
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.gvy.jenkins.JenkinsFileDetector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

/** The server's CodeNarc resolver gives Jenkins-profile files Jenkins' default imports, other files none (#2257). */
class CodeNarcJenkinsCompileTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `the server's resolver gives a Jenkinsfile Jenkins' imports and a plain script none`() {
        val configuration = ServerConfiguration()
        val resolver = GroovyTextDocumentServiceOptions().codeNarcRulesetResolverFactory(
            JenkinsFileDetector(configuration.jenkinsConfig.filePatterns)::isJenkinsFile,
        )
        val context = WorkspaceConfiguration(root, configuration)
        val jenkinsfile = Files.writeString(root.resolve("Jenkinsfile"), "echo 'x'\n")
        val script = Files.writeString(Files.createDirectories(root.resolve("scripts")).resolve("tool.groovy"), "")

        assertEquals(
            AnalysisCompileProfile.JenkinsPipeline(
                JenkinsDefaultImports.STAR_IMPORTS,
                JenkinsDefaultImports.CLASS_IMPORTS,
            ),
            resolver.resolve(context, jenkinsfile.toUri()).compileProfile,
        )
        assertEquals(AnalysisCompileProfile.PlainGroovy, resolver.resolve(context, script.toUri()).compileProfile)
    }
}
