// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Each project profile must point directly to a shipped ruleset, without a missing-resource fallback. */
class RulesetProfileResourcesTest {
    @Test
    fun `plain Groovy loads the default ruleset`(@TempDir root: Path) {
        assertProfile(root, ProjectType.PlainGroovy, DEFAULT_RULESET)
    }

    @Test
    fun `Jenkins loads the Jenkins ruleset`(@TempDir root: Path) {
        Files.createFile(root.resolve("Jenkinsfile"))
        assertProfile(root, ProjectType.JenkinsLibrary, JENKINS_RULESET)
    }

    @Test
    fun `Grails loads the default ruleset`(@TempDir root: Path) {
        Files.createDirectory(root.resolve("grails-app"))
        assertProfile(root, ProjectType.GrailsApplication, DEFAULT_RULESET)
    }

    @Test
    fun `Spring Boot loads the default ruleset`(@TempDir root: Path) {
        Files.writeString(root.resolve("pom.xml"), "org.springframework.boot:spring-boot-starter")
        assertProfile(root, ProjectType.SpringBootProject, DEFAULT_RULESET)
    }

    @Test
    fun `ordinary Gradle loads the default ruleset`(@TempDir root: Path) {
        Files.createFile(root.resolve("build.gradle"))
        assertProfile(root, ProjectType.GradleProject(hasSpock = false), DEFAULT_RULESET)
    }

    @Test
    fun `Gradle with Spock loads the default ruleset`(@TempDir root: Path) {
        Files.writeString(
            root.resolve("build.gradle"),
            "dependencies { testImplementation 'org.spockframework:spock-core' }",
        )
        assertProfile(root, ProjectType.GradleProject(hasSpock = true), DEFAULT_RULESET)
    }

    @Test
    fun `Maven loads the default ruleset`(@TempDir root: Path) {
        Files.createFile(root.resolve("pom.xml"))
        assertProfile(root, ProjectType.MavenProject, DEFAULT_RULESET)
    }

    private fun assertProfile(root: Path, expectedType: ProjectType, expectedResource: String) {
        val detector = DefaultProjectTypeDetector()
        assertEquals(expectedType, detector.detect(root))

        val resources = ClasspathResourceLoader()
        val requested = mutableListOf<String>()
        val resolver = HierarchicalRulesetResolver(
            projectTypeDetector = detector,
            resourceLoader = ResourceLoader { path ->
                requested += path
                assertNotNull(resources.load(path), "Mapped ruleset resource does not exist: $path")
            },
        )
        val context = object : WorkspaceContext {
            override val root: Path = root
            override fun getConfiguration(): DiagnosticConfiguration = object : DiagnosticConfiguration {
                override val isEnabled = true
                override val propertiesFile: String? = null
                override val autoDetectConfig = true
            }
        }

        val configuration = resolver.resolve(context)
        assertEquals(listOf(expectedResource), requested)
        assertEquals("resource:$expectedResource", configuration.source)
        assertEquals(resources.load(expectedResource), configuration.rulesetContent)
    }

    private companion object {
        const val DEFAULT_RULESET = "codenarc/rulesets/base/default.groovy"
        const val JENKINS_RULESET = "codenarc/rulesets/frameworks/jenkins.groovy"
    }
}
