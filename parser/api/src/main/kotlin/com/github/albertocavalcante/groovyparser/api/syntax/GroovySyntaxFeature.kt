// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

/**
 * One piece of Groovy syntax, the first language level whose compiler accepts it and the first that reads it with
 * its modern meaning. Both values come from the real-compiler oracle (`tests/corpus/groovy-syntax/<id>/case.toml`).
 *
 * @property id Stable identifier. It is also the corpus directory name under `tests/corpus/groovy-syntax/`.
 * @property label Human-readable name for messages, such as "lambda expressions".
 * @property compilesSince First language level that accepts the source and keeps accepting it, or `null` when every
 *   level from 2.4 on accepts it (the construct then only means something else on old levels).
 * @property meaningSince First language level that gives the construct its modern meaning.
 * @property meaningDiffersReason One line on what an older level that accepts the source does with it. Present
 *   exactly when [compilesSince] and [meaningSince] differ, so a construct that older levels read differently can be
 *   explained.
 * @property changesMeaning Whether an older level that accepts the source really reads it differently. A reason can
 *   also only say since when a construct is documented; that is nothing to warn about.
 */
data class GroovySyntaxFeature(
    val id: String,
    val label: String,
    val compilesSince: GroovySyntaxVersion?,
    val meaningSince: GroovySyntaxVersion,
    val meaningDiffersReason: String? = null,
    val changesMeaning: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "A syntax feature needs an id" }
        require(compilesSince == null || compilesSince <= meaningSince) {
            "$id: compilesSince $compilesSince is after meaningSince $meaningSince"
        }
        val differs = (compilesSince ?: GroovySyntaxVersion.V2_4) != meaningSince
        require(differs == (meaningDiffersReason != null)) {
            "$id: a reason is needed exactly when compilesSince and meaningSince differ"
        }
        require(meaningDiffersReason == null || meaningDiffersReason.isNotBlank()) { "$id: blank reason" }
        require(!changesMeaning || meaningDiffersReason != null) { "$id: a change of meaning needs its reason" }
    }

    /**
     * What a project on [target] gets from this construct: [VersionSyntaxFindingKind.UNSUPPORTED] below
     * [compilesSince], [VersionSyntaxFindingKind.MEANING_DIFFERS] from there up to [meaningSince], and `null` (nothing
     * to report) from [meaningSince] on.
     */
    fun kindFor(target: GroovySyntaxVersion): VersionSyntaxFindingKind? = when {
        compilesSince != null && target < compilesSince -> VersionSyntaxFindingKind.UNSUPPORTED
        target < meaningSince -> VersionSyntaxFindingKind.MEANING_DIFFERS
        else -> null
    }
}

/**
 * The compiler-free table of syntax by the versions that accept and give it meaning.
 *
 * Only syntax is listed, not library additions. The table is data; detecting the constructs is the job of a checker,
 * and a feature is listed only when a checker can recognise it from a Groovy 4 parse. Syntax introduced in 5.0 and
 * 6.0 mostly fails to parse as Groovy 4, so it is not listed here. The values equal the oracle's corpus; the
 * agreement test in `parser/native` keeps them equal.
 */
object GroovySyntaxFeatures {
    val LAMBDA = feature("lambda", "lambda expressions", V3_0, V3_0)
    val METHOD_REFERENCE = feature("method-reference", "method references (::)", V3_0, V3_0)
    val NOT_IN = feature("not-in", "the !in operator", V3_0, V3_0)
    val NOT_INSTANCEOF = feature("not-instanceof", "the !instanceof operator", V3_0, V3_0)
    val IDENTITY_COMPARISON = feature("identity-comparison", "identity operators (=== and !==)", V3_0, V3_0)
    val ELVIS_ASSIGNMENT = feature("elvis-assignment", "the elvis assignment operator (?=)", V3_0, V3_0)
    val SAFE_INDEX = feature("safe-index", "safe indexing (?[ ])", V3_0, V3_0)
    val DO_WHILE = feature("do-while", "do/while loops", V3_0, V3_0)
    val VAR_DECLARATION = feature(
        "var-declaration",
        "local variables declared with var",
        null,
        V3_0,
        "2.x already compiles var x = 1 with var as an ordinary type name; the keyword meaning is 3.0",
    ).copy(changesMeaning = true)
    val TRY_WITH_RESOURCES = feature("try-with-resources", "try-with-resources", V3_0, V3_0)
    val ARRAY_INITIALIZER = feature("array-initializer", "Java-style array initializers", V3_0, V3_0)
    val INTERFACE_DEFAULT_METHOD = feature(
        "interface-default-method",
        "default methods in interfaces",
        V3_0,
        V3_0,
    )
    val FOR_CLASSIC_COMMA = feature("for-classic-comma", "commas in a classic for loop header", V3_0, V3_0)
    val FOR_MULTI_ASSIGNMENT = feature(
        "for-multi-assignment",
        "multiple assignment in a for loop initializer",
        V3_0,
        V3_0,
    )
    val NESTED_CODE_BLOCK = feature("nested-code-block", "nested code blocks", V3_0, V3_0)
    val DECIMAL_NO_LEADING_ZERO = feature(
        "decimal-no-leading-zero",
        "decimal numbers without a leading zero (.5)",
        V3_0,
        V3_0,
    )
    val INNER_CLASS_NEW = feature(
        "inner-class-new",
        "Java-style inner class creation (outer.new Inner())",
        null,
        V3_0,
        "2.x already compiles Outer.new Inner() with a plain class name; 3.0 documents it as supported syntax",
    )
    val INTERSECTION_CAST_LAMBDA = feature(
        "intersection-cast-lambda",
        "intersection casts of lambdas",
        V3_0,
        V3_0,
    )
    val VAR_MULTI_ASSIGNMENT = feature("var-multi-assignment", "multiple assignment with var", V3_0, V3_0)

    val SWITCH_ARROW = feature("switch-arrow", "arrow cases in switch (->)", V4_0, V4_0)
    val SWITCH_EXPRESSION = feature("switch-expression", "switch expressions", V4_0, V4_0)
    val RECORD = feature(
        "record",
        "record declarations",
        V3_0,
        V4_0,
        "3.0 compiles it as a method named Point returning a type called record; records exist from 4.0",
    ).copy(changesMeaning = true)
    val SEALED = feature("sealed", "sealed types", V4_0, V4_0)
    val NON_SEALED = feature("non-sealed", "non-sealed types", V4_0, V4_0)
    val PERMITS = feature("permits", "permits clauses", V4_0, V4_0)
    val RANGE_EXCLUSIVE_LEFT = feature("range-exclusive-left", "left-exclusive ranges (<..)", V4_0, V4_0)

    /** Every feature, ordered by version and then by declaration order. */
    val all: List<GroovySyntaxFeature> = listOf(
        LAMBDA,
        METHOD_REFERENCE,
        NOT_IN,
        NOT_INSTANCEOF,
        IDENTITY_COMPARISON,
        ELVIS_ASSIGNMENT,
        SAFE_INDEX,
        DO_WHILE,
        VAR_DECLARATION,
        TRY_WITH_RESOURCES,
        ARRAY_INITIALIZER,
        INTERFACE_DEFAULT_METHOD,
        FOR_CLASSIC_COMMA,
        FOR_MULTI_ASSIGNMENT,
        NESTED_CODE_BLOCK,
        DECIMAL_NO_LEADING_ZERO,
        INNER_CLASS_NEW,
        INTERSECTION_CAST_LAMBDA,
        VAR_MULTI_ASSIGNMENT,
        SWITCH_ARROW,
        SWITCH_EXPRESSION,
        RECORD,
        SEALED,
        NON_SEALED,
        PERMITS,
        RANGE_EXCLUSIVE_LEFT,
    )

    private val byId: Map<String, GroovySyntaxFeature> = all.associateBy { it.id }

    init {
        check(byId.size == all.size) { "Duplicate syntax feature id" }
    }

    /** The feature with this [id], or `null` when the table has none. */
    fun find(id: String): GroovySyntaxFeature? = byId[id]

    /** Features that produce a finding for a project on [target]: errors and warnings both. */
    fun affectedBy(target: GroovySyntaxVersion): List<GroovySyntaxFeature> = all.filter { it.kindFor(target) != null }

    private fun feature(
        id: String,
        label: String,
        compilesSince: GroovySyntaxVersion?,
        meaningSince: GroovySyntaxVersion,
        meaningDiffersReason: String? = null,
    ) = GroovySyntaxFeature(id, label, compilesSince, meaningSince, meaningDiffersReason)
}

private val V3_0 = GroovySyntaxVersion.V3_0
private val V4_0 = GroovySyntaxVersion.V4_0
