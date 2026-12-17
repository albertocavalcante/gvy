// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.gvy.jenkins.JenkinsFileDetector
import com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots
import java.net.URI
import java.nio.file.Path

/** The compile the server gives Jenkins-profile files: Jenkins' real default imports, from the Jenkins module. */
internal val SERVER_JENKINS_COMPILE = AnalysisCompileProfile.JenkinsPipeline(
    starImports = JenkinsDefaultImports.STAR_IMPORTS,
    classImports = JenkinsDefaultImports.CLASS_IMPORTS,
)

/**
 * The server's Jenkins pipeline predicate for a workspace opened at [workspaceRoot], built as gls's
 * `jenkinsPipelineFilePredicate` builds it: [patterns] (by default `jenkins.filePatterns`' default), with patterns
 * containing `/` (such as the default glob for `vars` scripts) matched relative to the workspace folder, so
 * `test/vars/x.groovy` is not a pipeline file (#2778).
 */
internal fun serverJenkinsPipelineFile(
    workspaceRoot: Path,
    patterns: List<String> = JenkinsConfiguration.DEFAULT_FILE_PATTERNS,
): (URI) -> Boolean {
    val detector = JenkinsFileDetector(patterns)
    val patternRoots = WorkspaceRoots(listOf(workspaceRoot))
    return { uri -> detector.isJenkinsFile(uri, patternRoots) }
}

/**
 * The resolver as the server builds it (`GroovyTextDocumentServiceOptions`) for a workspace opened at
 * [workspaceRoot], with the server's predicate over [patterns].
 */
internal fun serverRulesetResolver(
    workspaceRoot: Path,
    patterns: List<String> = JenkinsConfiguration.DEFAULT_FILE_PATTERNS,
    projectTypeDetector: ProjectTypeDetector = DefaultProjectTypeDetector(),
) = HierarchicalRulesetResolver(
    projectTypeDetector = projectTypeDetector,
    isJenkinsPipelineFile = serverJenkinsPipelineFile(workspaceRoot, patterns),
    jenkinsCompile = SERVER_JENKINS_COMPILE,
)

/** The bundled Jenkins rules the profile keeps: `rulesets/jenkins.xml` less `ClassNotSerializable` (#2718). */
internal val CPS_RULES = listOf(
    "ClosureInGString",
    "CpsCallFromNonCpsMethod",
    "ExpressionInCpsMethodNotSerializable",
    "ForbiddenCallInCpsMethod",
    "ObjectOverrideOnlyNonCpsMethods",
    "ParameterOrReturnTypeNotSerializable",
)

/**
 * The kept rule that still applies only to files named exactly `Jenkinsfile`: on shared library code its findings were
 * all false positives, so the profile keeps CodeNarc's file name filter for it (see `jenkins.groovy`, #2257).
 */
internal val JENKINSFILE_ONLY_RULES = listOf("ParameterOrReturnTypeNotSerializable")

/** The kept rules that apply to every file with the Jenkins profile, whatever its name (#2257, cause A). */
internal val ALL_FILES_RULES = CPS_RULES - JENKINSFILE_ONLY_RULES.toSet()

/** One file on which, named `Jenkinsfile`, each of the six kept rules fires once. */
internal val ALL_KEPT_FIRE = """
    class Deployer implements Serializable {
        Deployer(script) {
            script.sh('make')
        }

        String toString() { 'deployer' }
    }

    void build(Thread worker) {
        Scanner input = new Scanner('x')
        [3, 1].sort { a, b -> a <=> b }
    }

    def x = 1
    echo "value ${'$'}{-> x}"
""".trimIndent() + "\n"
