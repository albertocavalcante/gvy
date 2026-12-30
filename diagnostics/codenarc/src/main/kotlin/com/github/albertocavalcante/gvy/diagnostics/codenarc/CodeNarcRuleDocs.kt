// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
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

    /** Rules whose heading carries an extra marker: `## GrailsPublicControllerMethod Rule (disabled)`. */
    private val ANCHOR_OVERRIDES = mapOf("GrailsPublicControllerMethod" to "grailspubliccontrollermethod-rule-disabled")

    private val classPattern = Regex("""<rule\s+class\s*=\s*['"]([^'"]+)['"]""")
    private val logger = KotlinLogging.logger {}

    /**
     * Rule class name to documentation URL, built once from the CodeNarc jar. If the jar's data cannot be read (a
     * minimized or shaded jar, a native image) the map is empty and cached, so diagnostics simply carry no link.
     */
    internal val hrefsByRuleClass: Map<String, String> by lazy { linksFrom(::readResource) }

    /** [build], but an unreadable jar gives an empty map (logged once) instead of an exception. */
    internal fun linksFrom(reader: (String) -> String?): Map<String, String> =
        runCatching { build(reader) }.getOrElse { error ->
            if (error is Error || error is CancellationException) throw error
            logger.warn(error) { "CodeNarc rule documentation links are unavailable" }
            emptyMap()
        }

    /**
     * The documentation URL of a bundled CodeNarc rule, or null for any other rule. The match is on the exact rule
     * class, so a custom rule, even one named like a bundled rule or extending one, gets no link.
     */
    fun hrefFor(rule: Rule): String? = hrefsByRuleClass[rule.javaClass.name]

    /** Builds the map from [reader], which returns a resource's text or null when it is missing. */
    internal fun build(reader: (String) -> String?): Map<String, String> {
        val properties = reader("codenarc-base-rules.properties") ?: error("codenarc-base-rules.properties is missing")
        val namesByClass = properties.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && "=" in it }
            .associate { line -> line.substringAfter("=").trim() to line.substringBefore("=").trim() }
        val hrefs = linkedMapOf<String, String>()
        for (ruleSet in RULE_SETS) {
            val xml = reader("rulesets/$ruleSet.xml")
            if (xml == null) {
                logger.warn { "CodeNarc rule set $ruleSet is missing; its rules get no documentation link" }
                continue
            }
            for (match in classPattern.findAll(xml)) {
                val className = match.groupValues[1]
                val name = namesByClass[className] ?: continue
                val anchor = ANCHOR_OVERRIDES[name]
                    ?: if (name in UNSUFFIXED_ANCHORS) name.lowercase() else "${name.lowercase()}-rule"
                hrefs.putIfAbsent(className, "$SITE/codenarc-rules-$ruleSet.html#$anchor")
            }
        }
        return hrefs
    }

    private fun readResource(path: String): String? =
        Rule::class.java.classLoader.getResourceAsStream(path)?.use { it.readBytes().toString(Charsets.UTF_8) }
}
