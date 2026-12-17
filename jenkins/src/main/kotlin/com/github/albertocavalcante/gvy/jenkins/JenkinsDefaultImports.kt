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
 * `GroovyShellDecorator.customizeImports`; of those only the shared-library plugin's [CLASS_IMPORTS] are modelled.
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

    /**
     * Classes imported as `import <class>`: the `@Library` annotation, which the shared-library plugin imports into
     * every script so that `@Library('lib') _` needs no import line.
     *
     * Source: [LibraryDecorator.customizeImports](https://github.com/jenkinsci/pipeline-groovy-lib-plugin/blob/c95f70deadb72a2e95c3f530de56d7b35b59a4bf/src/main/java/org/jenkinsci/plugins/workflow/libs/LibraryDecorator.java#L62-L64)
     * (lines 62-64 at pipeline-groovy-lib-plugin commit `c95f70d`): `ic.addImports(Library.class.getName())`. It is a
     * class import, not a star import of its package, so it wins over an explicit import of another `Library` in the
     * script, as Groovy adds it after the script's own imports.
     *
     * Jenkins adds it only to the shell that compiles untrusted (sandboxed) code: `LibraryDecorator` does not override
     * [GroovyShellDecorator.forTrusted](https://github.com/jenkinsci/workflow-cps-plugin/blob/05c0cb8fb8271dc462ebb81d497eb77506c83cf5/plugin/src/main/java/org/jenkinsci/plugins/workflow/cps/GroovyShellDecorator.java#L49-L51)
     * (lines 49-51 at workflow-cps-plugin commit `05c0cb8`), which returns a decorator that does nothing, so code of a
     * trusted (global) shared library does not get this import. gvy does not know yet whether a library is trusted,
     * so it applies the import to every Jenkins file, `vars/` and `src/` included; there a `Library` the code names
     * without importing it resolves in gvy and would not on such a controller.
     */
    val CLASS_IMPORTS: List<String> = listOf("org.jenkinsci.plugins.workflow.libs.Library")
}
