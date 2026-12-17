// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules

import com.github.albertocavalcante.gvy.jenkins.JenkinsFileDetector
import com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import java.net.URI

/**
 * Type of analysis performed by a diagnostic rule.
 *
 * This helps users understand the confidence level of diagnostics:
 * - AST-based rules are more precise and have fewer false positives
 * - Heuristic rules use pattern matching and may have false positives
 * - Semantic rules require type information and symbol resolution
 */
enum class DiagnosticAnalysisType {
    /**
     * Rule analyzes the Abstract Syntax Tree (AST).
     * Most precise, fewest false positives.
     * Example: Detecting actual unused variables by traversing AST nodes.
     */
    AST,

    /**
     * Rule uses heuristics like regex patterns or text analysis.
     * May have false positives but faster and simpler.
     * Example: Detecting println statements via regex.
     */
    HEURISTIC,

    /**
     * Rule performs semantic analysis using type information.
     * Most comprehensive but requires full compilation.
     * Example: Type checking, null-safety analysis with flow analysis.
     */
    SEMANTIC,
}

/**
 * Base interface for custom diagnostic rules.
 *
 * Rules analyze source code and emit diagnostics for violations.
 * This follows a simple, composable design inspired by kotlin-lsp and Metals.
 *
 * Design principles:
 * 1. Small API surface - just analyze() method
 * 2. Rule metadata (id, description, severity) for configuration
 * 3. Stateless - rules should not maintain state between invocations
 * 4. Composable - rules can be combined and filtered
 */
interface DiagnosticRule {
    /**
     * Unique identifier for this rule.
     * Used for configuration (enabling/disabling) and reporting.
     * Example: "groovy-null-safety", "jenkins-pipeline-syntax"
     */
    val id: String

    /**
     * Human-readable description of what this rule checks.
     * Example: "Detect potential null pointer exceptions"
     */
    val description: String

    /**
     * Type of analysis this rule performs.
     * Helps users understand confidence level and potential for false positives.
     */
    val analysisType: DiagnosticAnalysisType
        get() = DiagnosticAnalysisType.HEURISTIC

    /**
     * Default severity for violations of this rule.
     * Individual violations can override this.
     */
    val defaultSeverity: DiagnosticSeverity
        get() = DiagnosticSeverity.Warning

    /**
     * Whether this rule is enabled by default.
     * Set to false for experimental or expensive rules.
     */
    val enabledByDefault: Boolean
        get() = true

    /**
     * Analyze source code and return diagnostics for any violations.
     *
     * @param uri The URI of the source file
     * @param content The source code content
     * @param context Additional context for analysis (AST, symbols, etc.)
     * @return List of diagnostics representing violations
     */
    suspend fun analyze(uri: URI, content: String, context: RuleContext): List<Diagnostic>
}

/**
 * Context provided to rules during analysis.
 *
 * NOTE: Keep this minimal to maintain small API surface.
 * Rules that need more context should extract it themselves.
 */
interface RuleContext {
    /**
     * Get the parsed AST if available.
     * Returns null if parsing failed.
     */
    fun getAst(): Any?

    /**
     * Get compilation/parse errors.
     * Useful for rules that should skip analysis on syntax errors.
     */
    fun hasErrors(): Boolean

    /**
     * Whether [uri] is a Jenkins pipeline file.
     *
     * The language server resolves this from the configured `groovy.mode` and
     * `jenkins.filePatterns`; this default only knows the built-in file patterns.
     * It has no workspace root, so the built-in patterns that contain `/` (the
     * shared library `vars` scripts) never match here; file-name patterns such as
     * `Jenkinsfile` still do.
     */
    fun isJenkinsFile(uri: URI): Boolean = DefaultJenkinsFiles.detector.isJenkinsFile(uri, WorkspaceRoots.NONE)
}

private object DefaultJenkinsFiles {
    val detector = JenkinsFileDetector()
}
