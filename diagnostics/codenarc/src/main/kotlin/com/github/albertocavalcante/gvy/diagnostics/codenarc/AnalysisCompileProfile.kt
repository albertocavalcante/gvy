// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

/**
 * How the later-phase compile of one file is set up ([AnalysisPhaseSource]). The ruleset resolver picks it per file,
 * together with the file's profile, so a file that does not get the Jenkins profile never sees a Jenkins name.
 */
sealed interface AnalysisCompileProfile {
    /** Groovy's own default imports and module jars only. */
    data object PlainGroovy : AnalysisCompileProfile

    /**
     * As Jenkins Pipeline compiles a script, as far as the server can model it without plugin jars: Jenkins' default
     * imports, and the server's own declarations of the Pipeline annotations those imports name
     * ([JenkinsPipelineAnnotations]). The imports come from the server's Jenkins module, which this module does not
     * depend on; the composition root passes them in. No plugin class and no workspace class is added (#2751).
     */
    data class JenkinsPipeline(
        /** Packages imported as `import <package>.*`. */
        val starImports: List<String> = emptyList(),
        /** Classes imported as `import <class>`. */
        val classImports: List<String> = emptyList(),
    ) : AnalysisCompileProfile
}
