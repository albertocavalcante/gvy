// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

/** How a [GroovySyntaxFeature] fails on a target Groovy version. */
enum class VersionSyntaxFindingKind {
    /** The target's compiler rejects the source: report an error. */
    UNSUPPORTED,

    /** The target's compiler accepts the source but reads it differently from the modern meaning: report a warning. */
    MEANING_DIFFERS,
}
