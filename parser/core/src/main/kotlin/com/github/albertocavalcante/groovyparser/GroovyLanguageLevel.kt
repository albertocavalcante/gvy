// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion

/**
 * Represents a Groovy language version level.
 *
 * [GroovyParser] reads the source with the bundled Groovy parser (4.0.x) whatever the level. A level from 2.4 to 6.0
 * makes it also report constructs that the level rejects (errors) or reads differently (warnings), when a syntax
 * version checker is on the class path. See [syntaxVersion].
 *
 * @property version The `major.minor` text of the level.
 * @property features A coarse feature list that predates the verified syntax profile and is wrong for 5.0 and
 *   later. Use `GroovySyntaxFeatures` in `groovyparser.api.syntax` instead.
 */
enum class GroovyLanguageLevel(
    val version: String,
    @Deprecated("Coarse and wrong for 5.0 and later; use GroovySyntaxFeatures from the parser API.")
    val features: Set<Feature>,
) {
    /** Groovy 2.4 - Used by Jenkins pipelines */
    GROOVY_2_4("2.4", setOf(Feature.CLOSURES, Feature.TRAITS)),

    /** Groovy 2.5 - Macro support */
    GROOVY_2_5("2.5", setOf(Feature.CLOSURES, Feature.TRAITS, Feature.MACROS)),

    /** Groovy 3.0 - Lambda syntax, method references */
    GROOVY_3_0(
        "3.0",
        setOf(Feature.CLOSURES, Feature.TRAITS, Feature.MACROS, Feature.LAMBDAS, Feature.METHOD_REFS),
    ),

    /** Groovy 4.0 - Sealed classes, records, switch expressions */
    GROOVY_4_0(
        "4.0",
        setOf(
            Feature.CLOSURES,
            Feature.TRAITS,
            Feature.MACROS,
            Feature.LAMBDAS,
            Feature.METHOD_REFS,
            Feature.SEALED_CLASSES,
            Feature.RECORDS,
            Feature.SWITCH_EXPRESSIONS,
        ),
    ),

    /** Groovy 5.0 - Syntax newer than 4.0 that the bundled parser cannot read is reported as a syntax error */
    GROOVY_5_0(
        "5.0",
        setOf(
            Feature.CLOSURES,
            Feature.TRAITS,
            Feature.MACROS,
            Feature.LAMBDAS,
            Feature.METHOD_REFS,
            Feature.SEALED_CLASSES,
            Feature.RECORDS,
            Feature.SWITCH_EXPRESSIONS,
        ),
    ),

    /** Groovy 6.0 - See [GROOVY_5_0] */
    GROOVY_6_0(
        "6.0",
        setOf(
            Feature.CLOSURES,
            Feature.TRAITS,
            Feature.MACROS,
            Feature.LAMBDAS,
            Feature.METHOD_REFS,
            Feature.SEALED_CLASSES,
            Feature.RECORDS,
            Feature.SWITCH_EXPRESSIONS,
        ),
    ),
    ;

    /** The level as the verified syntax profile names it; the table of syntax by version is keyed by this. */
    val syntaxVersion: GroovySyntaxVersion get() = GroovySyntaxVersion.parse(version)

    companion object {
        /** Language level for Jenkins pipelines (locked to Groovy 2.4) */
        val JENKINS = GROOVY_2_4

        /** Language level for Gradle 7.x */
        val GRADLE_7 = GROOVY_3_0

        /** Language level for Gradle 8.x */
        val GRADLE_8 = GROOVY_4_0

        /** The most commonly used language level */
        val POPULAR = GROOVY_4_0

        /** The current stable language level */
        val CURRENT = GROOVY_4_0
    }
}

/**
 * Language features that may or may not be available depending on language level.
 */
enum class Feature {
    CLOSURES,
    TRAITS,
    MACROS,
    LAMBDAS,
    METHOD_REFS,
    SEALED_CLASSES,
    RECORDS,
    SWITCH_EXPRESSIONS,
}
