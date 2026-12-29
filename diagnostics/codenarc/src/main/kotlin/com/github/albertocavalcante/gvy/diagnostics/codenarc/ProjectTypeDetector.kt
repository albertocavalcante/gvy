// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Interface for detecting the type of a project based on its workspace structure.
 */
interface ProjectTypeDetector {
    /**
     * Detects the project type from the workspace root.
     *
     * @param workspaceRoot The root directory of the workspace
     * @return The detected project type
     */
    fun detect(workspaceRoot: Path): ProjectType

    /**
     * The project type from build files alone, ignoring Jenkins evidence: the profile for a workspace's ordinary
     * Groovy sources when a root `Jenkinsfile` makes [detect] report [ProjectType.JenkinsLibrary] (#1236).
     */
    fun detectBuildType(workspaceRoot: Path): ProjectType =
        detect(workspaceRoot).takeUnless { it is ProjectType.JenkinsLibrary } ?: ProjectType.PlainGroovy

    /** True when the workspace is a Jenkins shared library: a root `vars/` with at least one `*.groovy` script. */
    fun isSharedLibrary(workspaceRoot: Path): Boolean = false
}

/**
 * Default implementation of ProjectTypeDetector that examines common project indicators.
 */
@Suppress("TooGenericExceptionCaught") // Project detection needs robust error handling for file system access
class DefaultProjectTypeDetector : ProjectTypeDetector {

    companion object {
        private val logger = KotlinLogging.logger {}

        private const val JENKINSFILE = "Jenkinsfile"
        private const val VARS_DIR = "vars"

        // Spring Boot indicators
        private val springBootIndicators = listOf(
            "src/main/groovy",
            "src/main/resources/application.properties",
            "src/main/resources/application.yml",
        )
    }

    override fun detect(workspaceRoot: Path): ProjectType {
        logger.debug { "Detecting project type for workspace: $workspaceRoot" }
        if (isJenkinsProject(workspaceRoot)) {
            logger.info { "Detected Jenkins project: $workspaceRoot" }
            return ProjectType.JenkinsLibrary
        }
        return detectBuildType(workspaceRoot)
    }

    override fun isSharedLibrary(workspaceRoot: Path): Boolean = hasVarsGroovyScript(workspaceRoot.resolve(VARS_DIR))

    override fun detectBuildType(workspaceRoot: Path): ProjectType {
        val result = when {
            isGradleProject(workspaceRoot) -> {
                val hasSpock = hasSpockTesting(workspaceRoot)
                logger.info { "Detected Gradle project: $workspaceRoot (spock=$hasSpock)" }
                ProjectType.GradleProject(hasSpock)
            }
            isGrailsProject(workspaceRoot) -> {
                logger.info { "Detected Grails project: $workspaceRoot" }
                ProjectType.GrailsApplication
            }
            isSpringBootProject(workspaceRoot) -> {
                logger.info { "Detected Spring Boot project: $workspaceRoot" }
                ProjectType.SpringBootProject
            }
            isMavenProject(workspaceRoot) -> {
                logger.info { "Detected Maven project: $workspaceRoot" }
                ProjectType.MavenProject
            }
            else -> {
                logger.info { "No specific project type detected, using plain Groovy: $workspaceRoot" }
                ProjectType.PlainGroovy
            }
        }

        return result
    }

    /**
     * Checks if the workspace appears to be a Jenkins pipeline repository or shared library.
     *
     * Accepted evidence (either is sufficient):
     * - a root `Jenkinsfile` regular file;
     * - a root `vars/` directory with at least one direct `*.groovy` child, which is what Jenkins
     *   loads as global variables from a shared library.
     *
     * `resources/`, `src/com/` and `src/org/` are deliberately NOT evidence: they are common in
     * ordinary projects (editor extension assets, legacy source layouts), and selecting the quiet
     * Jenkins CPS-only profile there silently drops the normal Groovy rules (#1200). A shared
     * library without `vars/` can opt in with an explicit workspace ruleset such as `.codenarc`, using
     * the snippet in `docs/user/jenkins.md` ("CodeNarc for Jenkins files"). A copy of
     * `codenarc/rulesets/frameworks/jenkins.groovy` does not work: the workspace interpreter rejects its
     * string properties (#1477). `ruleset('rulesets/jenkins.xml')` alone gives only the 7 CPS rules.
     */
    private fun isJenkinsProject(workspaceRoot: Path): Boolean =
        workspaceRoot.resolve(JENKINSFILE).isRegularFile() || hasVarsGroovyScript(workspaceRoot.resolve(VARS_DIR))

    private fun hasVarsGroovyScript(varsDir: Path): Boolean {
        if (!varsDir.isDirectory()) return false
        return try {
            Files.list(varsDir).use { entries ->
                entries.anyMatch { it.name.endsWith(".groovy") && it.isRegularFile() }
            }
        } catch (e: IOException) {
            logger.debug(e) { "Failed to list $varsDir for Jenkins shared library detection" }
            false
        } catch (e: UncheckedIOException) {
            logger.debug(e) { "Failed to list $varsDir for Jenkins shared library detection" }
            false
        }
    }

    /**
     * Checks if the workspace appears to be a Grails project.
     */
    private fun isGrailsProject(workspaceRoot: Path): Boolean {
        // Grails-app directory is the strongest indicator
        if (workspaceRoot.resolve("grails-app").exists()) {
            return true
        }

        // Check for Grails-specific files (must have grails.gradle or specific Grails markers)
        val hasGrailsGradle = workspaceRoot.resolve("grails.gradle").exists()
        if (hasGrailsGradle) {
            return true
        }

        // Additional check: look for Grails in build.gradle content
        val buildFile = workspaceRoot.resolve("build.gradle")
        if (buildFile.exists()) {
            try {
                val content = buildFile.readText()
                if (content.contains("grails") &&
                    (content.contains("org.grails") || content.contains("grails-core"))
                ) {
                    return true
                }
            } catch (e: Exception) {
                logger.debug(e) { "Failed to read build.gradle for Grails detection" }
            }
        }

        return false
    }

    /**
     * Checks if the workspace appears to be a Spring Boot project.
     */
    private fun isSpringBootProject(workspaceRoot: Path): Boolean {
        val buildFile = workspaceRoot.resolve("build.gradle")
        if (buildFile.exists()) {
            try {
                val content = buildFile.readText()
                if (content.contains("spring-boot") || content.contains("org.springframework.boot")) {
                    return true
                }
            } catch (e: Exception) {
                logger.debug(e) { "Failed to read build.gradle for Spring Boot detection" }
            }
        }

        val pomFile = workspaceRoot.resolve("pom.xml")
        if (pomFile.exists()) {
            try {
                val content = pomFile.readText()
                if (content.contains("spring-boot") || content.contains("org.springframework.boot")) {
                    return true
                }
            } catch (e: Exception) {
                logger.debug(e) { "Failed to read pom.xml for Spring Boot detection" }
            }
        }

        return springBootIndicators.any { indicator ->
            workspaceRoot.resolve(indicator).exists()
        }
    }

    /**
     * Checks if the workspace is a Gradle project.
     */
    private fun isGradleProject(workspaceRoot: Path): Boolean = workspaceRoot.resolve("build.gradle").exists() ||
        workspaceRoot.resolve("build.gradle.kts").exists() ||
        workspaceRoot.resolve("gradle").exists()

    /**
     * Checks if the workspace is a Maven project.
     */
    private fun isMavenProject(workspaceRoot: Path): Boolean = workspaceRoot.resolve("pom.xml").exists()

    /**
     * Checks if the project uses Spock testing framework.
     */
    private fun hasSpockTesting(workspaceRoot: Path): Boolean {
        val buildFile = workspaceRoot.resolve("build.gradle")
        if (buildFile.exists()) {
            try {
                val content = buildFile.readText()
                if (content.contains("spock-core") || content.contains("org.spockframework")) {
                    return true
                }
            } catch (e: Exception) {
                logger.debug(e) { "Failed to read build.gradle for Spock detection" }
            }
        }

        // Check for Spock specs in the test directory
        val testDir = workspaceRoot.resolve("src/test/groovy")
        if (testDir.exists()) {
            try {
                return testDir.toFile().walk()
                    .filter { it.name.endsWith("Spec.groovy") || it.name.endsWith("Test.groovy") }
                    .any { file ->
                        try {
                            val text = file.readText()
                            text.contains("extends Specification") || text.contains("import spock.")
                        } catch (e: Exception) {
                            logger.debug(e) { "Failed to read file for Spock detection: ${file.name}" }
                            false
                        }
                    }
            } catch (e: Exception) {
                logger.debug(e) { "Failed to scan test directory for Spock specs" }
            }
        }

        return false
    }
}
