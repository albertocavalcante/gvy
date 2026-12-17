// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codenarc.rule.Rule

/**
 * Where CodeNarc documents each bundled rule (#2750). The documentation has one page per rule set,
 * `https://codenarc.org/codenarc-rules-RULESET.html`, with one anchor per rule, `#<rulename lowercased>-rule`.
 *
 * The mapping is derived from data the pinned CodeNarc jar ships, not typed by hand: `rulesets/RULESET.xml` lists
 * the rule classes of a rule set and `codenarc-base-rules.properties` gives each class its rule name. A rule is looked
 * up by its class, so a custom or workspace rule that reuses a bundled rule's name gets no link.
 */
internal object CodeNarcRuleDocs {
    private const val SITE = "https://codenarc.org"

    /** The rule sets CodeNarc ships (the `rulesets` XML files). A test checks this against the jar. */
    internal val RULE_SETS = listOf(
        "basic", "braces", "comments", "concurrency", "convention", "design", "dry", "enhanced", "exceptions",
        "formatting", "generic", "grails", "groovyism", "imports", "jdbc", "jenkins", "junit", "logging", "naming",
        "security", "serialization", "size", "unnecessary", "unused",
    )

    /**
     * Rules whose heading in CodeNarc 3.7.0's docs lacks the usual ` Rule` suffix, so the published anchor has no
     * `-rule` either (the docs' own rule index links to the suffixed anchor, which does not exist).
     */
    private val UNSUFFIXED_ANCHORS = setOf("ThrowExceptionFromFinallyBlock", "MissingBlankLineBeforeAnnotatedField")

    private val classPattern = Regex("""<rule\s+class\s*=\s*['"]([^'"]+)['"]""")

    /** Rule class name to documentation URL, built once from the CodeNarc jar. */
    internal val hrefsByRuleClass: Map<String, String> by lazy { build() }

    /** The documentation URL of a bundled CodeNarc rule, or null for any other rule. */
    fun hrefFor(rule: Rule): String? = hrefsByRuleClass[rule.javaClass.name]

    private fun build(): Map<String, String> {
        val namesByClass = readResource("codenarc-base-rules.properties").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && "=" in it }
            .associate { line -> line.substringAfter("=").trim() to line.substringBefore("=").trim() }
        val hrefs = linkedMapOf<String, String>()
        for (ruleSet in RULE_SETS) {
            for (match in classPattern.findAll(readResource("rulesets/$ruleSet.xml"))) {
                val className = match.groupValues[1]
                val name = namesByClass[className] ?: continue
                val suffix = if (name in UNSUFFIXED_ANCHORS) "" else "-rule"
                hrefs.putIfAbsent(className, "$SITE/codenarc-rules-$ruleSet.html#${name.lowercase()}$suffix")
            }
        }
        return hrefs
    }

    private fun readResource(path: String): String {
        val stream = Rule::class.java.classLoader.getResourceAsStream(path)
            ?: error("CodeNarc resource $path is missing from the classpath")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
