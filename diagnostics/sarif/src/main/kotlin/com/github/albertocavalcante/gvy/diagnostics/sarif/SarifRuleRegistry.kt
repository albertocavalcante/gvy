// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.sarif

/**
 * Registry for SARIF rule metadata.
 *
 * Provides rule descriptions, help URIs, and other metadata for SARIF output.
 * CodeNarc rules are mapped to their documentation on codenarc.org.
 */
object SarifRuleRegistry {

    private val codeNarcRules: Map<String, SarifRule> by lazy {
        CodeNarcSarifCatalog.build()
    }

    private val compilerRules: Map<String, SarifRule> = mapOf(
        "CompilationError" to SarifRule(
            id = "CompilationError",
            name = "Groovy Compilation Error",
            shortDescription = SarifMessage(
                text = "A Groovy compilation error occurred",
            ),
            fullDescription = SarifMessage(
                text = "The Groovy compiler encountered an error while parsing or compiling the source code. " +
                    "This typically indicates syntax errors, missing imports, or type mismatches.",
            ),
            helpUri = "https://groovy-lang.org/documentation.html",
            defaultConfiguration = SarifRuleConfiguration(level = SarifLevel.ERROR),
            properties = SarifRuleProperties(category = "compiler"),
        ),
        "CompilationWarning" to SarifRule(
            id = "CompilationWarning",
            name = "Groovy Compilation Warning",
            shortDescription = SarifMessage(
                text = "A Groovy compilation warning occurred",
            ),
            helpUri = "https://groovy-lang.org/documentation.html",
            defaultConfiguration = SarifRuleConfiguration(level = SarifLevel.WARNING),
            properties = SarifRuleProperties(category = "compiler"),
        ),
    )

    /**
     * Gets a rule by ID, looking up in CodeNarc rules first, then compiler rules.
     */
    fun getRule(ruleId: String): SarifRule? = codeNarcRules[ruleId] ?: compilerRules[ruleId]

    /**
     * Gets all known CodeNarc rules.
     */
    fun getCodeNarcRules(): Collection<SarifRule> = codeNarcRules.values

    /**
     * Gets all known compiler rules.
     */
    fun getCompilerRules(): Collection<SarifRule> = compilerRules.values

    /**
     * Gets all known rules.
     */
    fun getAllRules(): Collection<SarifRule> = codeNarcRules.values + compilerRules.values
}
