// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

/**
 * The star imports Jenkins Pipeline adds to every script it compiles: the single list gvy compiles Jenkins files with.
 *
 * Source: [CpsGroovyShellFactory.makeImportCustomizer](https://github.com/jenkinsci/workflow-cps-plugin/blob/05c0cb8fb8271dc462ebb81d497eb77506c83cf5/plugin/src/main/java/org/jenkinsci/plugins/workflow/cps/CpsGroovyShellFactory.java#L102-L105)
 * (lines 102-105 at workflow-cps-plugin commit `05c0cb8`):
 * `ic.addStarImports(NonCPS.class.getPackage().getName())` is `com.cloudbees.groovy.cps`, and
 * `ic.addStarImports("hudson.model", "jenkins.model")` follows. Plugins can add more through
 * `GroovyShellDecorator.customizeImports`; those are not modelled here.
 *
 * ## Class availability
 * A star import makes names visible; it never supplies classes. `@NonCPS` and `Result` resolve only when
 * `com.cloudbees.groovy.cps.NonCPS` and `hudson.model.Result` are on the compile classpath. When they are absent
 * (an offline workspace, no plugin jars) the file compiles, or fails, exactly as it did without these imports: no new
 * error comes from the star imports. An explicit import in the source wins over a star import, so an unrelated
 * `NonCPS` annotation from another package is not confused with the CPS one.
 */
object JenkinsDefaultImports {
    /** Packages imported as `import <package>.*`, in Jenkins' order. */
    val STAR_IMPORTS: List<String> = listOf("com.cloudbees.groovy.cps", "hudson.model", "jenkins.model")
}
