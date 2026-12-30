// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.diagnostics.codenarc.CodeNarcDiagnosticProvider
import com.github.albertocavalcante.gvy.diagnostics.codenarc.HierarchicalRulesetResolver
import com.github.albertocavalcante.gvy.gls.codenarc.WorkspaceConfiguration
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.DiagnosticProviderAdapter
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.UnusedImportDiagnosticProvider
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.CustomRulesProvider
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.builtin.BuiltinRules
import com.github.albertocavalcante.gvy.jenkins.JenkinsFileDetector
import com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots
import java.net.URI
import java.nio.file.Path

/**
 * Builds a [DiagnosticsService] with the configured providers and CodeNarc behind [rulesetResolver].
 * Has no side effects: whoever owns the service decides whether reloads reach its resolver.
 */
internal fun buildDiagnosticsService(
    compilationService: GroovyCompilationService,
    serverConfiguration: ServerConfiguration,
    rulesetResolver: HierarchicalRulesetResolver,
    workspaceRoot: Path?,
    patternRoots: WorkspaceRoots,
): DiagnosticsService {
    val workspaceContext = WorkspaceConfiguration(workspaceRoot, serverConfiguration)

    val providers = buildList {
        val codeNarcProvider = CodeNarcDiagnosticProvider(workspaceContext, rulesetResolver = rulesetResolver)
        val codeNarcAdapter = DiagnosticProviderAdapter(
            delegate = codeNarcProvider,
            id = "codenarc",
            enabledByDefault = serverConfiguration.codeNarcEnabled,
        )
        add(codeNarcAdapter)

        val customRulesProvider = CustomRulesProvider(
            rules = BuiltinRules.getAllRules(),
            compilationService = compilationService,
            ruleConfig = serverConfiguration.diagnosticRuleConfig,
            configuration = serverConfiguration,
            patternRoots = patternRoots,
        )
        add(customRulesProvider)

        // Unused import detection with DiagnosticTag.Unnecessary for IDE dimming
        val unusedImportProvider = UnusedImportDiagnosticProvider(compilationService)
        add(unusedImportProvider)
    }

    return DiagnosticsService(providers, serverConfiguration.diagnosticConfig)
}

/**
 * The CodeNarc resolver's Jenkins pipeline predicate: [patterns], with patterns containing `/` matched relative to
 * the innermost of [patternRoots] that contains the file, the folders the diagnostics service was built with.
 * Without a folder those patterns never match.
 */
internal fun jenkinsPipelineFilePredicate(patterns: List<String>, patternRoots: WorkspaceRoots): (URI) -> Boolean {
    val detector = JenkinsFileDetector(patterns)
    return { uri -> detector.isJenkinsFile(uri, patternRoots) }
}

/**
 * The folders Jenkins file patterns containing `/` match against: every folder the client opened, plus the startup
 * [workspaceRoot], which a client that sends only a root URI has no folder for.
 */
internal fun jenkinsPatternRoots(workspaceFolders: List<Path>, workspaceRoot: Path?): WorkspaceRoots =
    WorkspaceRoots(workspaceFolders + listOfNotNull(workspaceRoot))
