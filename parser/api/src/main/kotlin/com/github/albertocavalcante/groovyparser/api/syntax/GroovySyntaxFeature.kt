// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

/**
 * One piece of Groovy syntax and the first language level that accepts it.
 *
 * @property id Stable identifier. It is also the corpus directory name under `tests/corpus/groovy-syntax/`.
 * @property since First language level whose compiler accepts the syntax.
 * @property label Human-readable name for messages, such as "lambda expressions".
 */
data class GroovySyntaxFeature(val id: String, val since: GroovySyntaxVersion, val label: String) {
    init {
        require(id.isNotBlank()) { "A syntax feature needs an id" }
    }
}

/**
 * The compiler-free table of syntax by the version that introduced it.
 *
 * Only syntax is listed, not library additions: a construct belongs here when an older compiler rejects the source
 * text itself. The table is data; detecting the constructs is the job of a checker. It lists every feature the
 * checker can recognise from a Groovy 4 parse. Syntax introduced in 5.0 and 6.0 mostly fails to parse as Groovy 4,
 * so it is not listed here.
 */
object GroovySyntaxFeatures {
    val LAMBDA = feature("lambda", GroovySyntaxVersion.V3_0, "lambda expressions")
    val METHOD_REFERENCE = feature("method-reference", GroovySyntaxVersion.V3_0, "method references (::)")
    val NOT_IN = feature("not-in", GroovySyntaxVersion.V3_0, "the !in operator")
    val NOT_INSTANCEOF = feature("not-instanceof", GroovySyntaxVersion.V3_0, "the !instanceof operator")
    val IDENTITY_COMPARISON =
        feature("identity-comparison", GroovySyntaxVersion.V3_0, "identity operators (=== and !==)")
    val ELVIS_ASSIGNMENT = feature("elvis-assignment", GroovySyntaxVersion.V3_0, "the elvis assignment operator (?=)")
    val SAFE_INDEX = feature("safe-index", GroovySyntaxVersion.V3_0, "safe indexing (?[ ])")
    val DO_WHILE = feature("do-while", GroovySyntaxVersion.V3_0, "do/while loops")
    val VAR_DECLARATION = feature("var-declaration", GroovySyntaxVersion.V3_0, "local variables declared with var")
    val TRY_WITH_RESOURCES = feature("try-with-resources", GroovySyntaxVersion.V3_0, "try-with-resources")
    val ARRAY_INITIALIZER = feature("array-initializer", GroovySyntaxVersion.V3_0, "Java-style array initializers")
    val INTERFACE_DEFAULT_METHOD = feature(
        "interface-default-method",
        GroovySyntaxVersion.V3_0,
        "default methods in interfaces",
    )

    val SWITCH_ARROW = feature("switch-arrow", GroovySyntaxVersion.V4_0, "arrow cases in switch (->)")
    val SWITCH_EXPRESSION = feature("switch-expression", GroovySyntaxVersion.V4_0, "switch expressions")
    val RECORD = feature("record", GroovySyntaxVersion.V4_0, "record declarations")
    val SEALED = feature("sealed", GroovySyntaxVersion.V4_0, "sealed types")
    val NON_SEALED = feature("non-sealed", GroovySyntaxVersion.V4_0, "non-sealed types")
    val PERMITS = feature("permits", GroovySyntaxVersion.V4_0, "permits clauses")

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
        SWITCH_ARROW,
        SWITCH_EXPRESSION,
        RECORD,
        SEALED,
        NON_SEALED,
        PERMITS,
    )

    private val byId: Map<String, GroovySyntaxFeature> = all.associateBy { it.id }

    init {
        check(byId.size == all.size) { "Duplicate syntax feature id" }
    }

    /** The feature with this [id], or `null` when the table has none. */
    fun find(id: String): GroovySyntaxFeature? = byId[id]

    /** Features a project on [target] cannot use: those first accepted by a later level. */
    fun newerThan(target: GroovySyntaxVersion): List<GroovySyntaxFeature> = all.filter { it.since > target }

    private fun feature(id: String, since: GroovySyntaxVersion, label: String) = GroovySyntaxFeature(id, since, label)
}
