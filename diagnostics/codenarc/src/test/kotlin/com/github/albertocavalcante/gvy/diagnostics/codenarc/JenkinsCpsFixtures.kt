// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import java.net.URI

/** The compile the server gives Jenkins-profile files: Jenkins' real default imports, from the Jenkins module. */
internal val SERVER_JENKINS_COMPILE = AnalysisCompileProfile.JenkinsPipeline(
    starImports = JenkinsDefaultImports.STAR_IMPORTS,
    classImports = JenkinsDefaultImports.CLASS_IMPORTS,
)

/** The resolver as the server builds it (`GroovyTextDocumentServiceOptions`), with [isJenkinsPipelineFile]. */
internal fun serverRulesetResolver(
    isJenkinsPipelineFile: (URI) -> Boolean = ::hasDefaultJenkinsFileName,
    projectTypeDetector: ProjectTypeDetector = DefaultProjectTypeDetector(),
) = HierarchicalRulesetResolver(
    projectTypeDetector = projectTypeDetector,
    isJenkinsPipelineFile = isJenkinsPipelineFile,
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
