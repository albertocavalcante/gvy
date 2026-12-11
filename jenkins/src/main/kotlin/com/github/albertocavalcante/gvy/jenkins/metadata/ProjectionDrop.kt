// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.metadata

import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/** Why a name has no singular legacy view; every candidate stays in the catalogue either way. */
internal enum class ProjectionDrop(val reason: String) {
    AMBIGUOUS("several candidates share the name"),
    ALIAS_CLAIMED("another declaration claims the name as an alias"),
    UNAVAILABLE("it is marked unavailable"),
    CONTEXTUAL("its GDSL context needs contextual resolution"),
    UNKNOWN_OWNER("the legacy view requires an owner and none is known"),
    UNTYPED_PARAMETER("a parameter has no type"),
    DUPLICATE_PARAMETER("two parameters share a name"),
    UNTYPED_GLOBAL("a global has no type"),
}

/** Availability and context checks applied before any unqualified (singular) publication. */
internal fun TypedSymbol.unqualifiedDrop(): ProjectionDrop? = when {
    availability == Availability.UNAVAILABLE -> ProjectionDrop.UNAVAILABLE
    !isActionableUnqualified() -> ProjectionDrop.CONTEXTUAL
    else -> null
}

/** Shape checks for the legacy map views, which cannot hold untyped or repeated parameters. */
internal fun TypedSymbol.legacyShapeDrop(requireOwner: Boolean = false): ProjectionDrop? = when {
    requireOwner && ownerPlugin == null -> ProjectionDrop.UNKNOWN_OWNER
    parameters.any { it.type == null } -> ProjectionDrop.UNTYPED_PARAMETER
    parameters.map { it.name }.distinct().size != parameters.size -> ProjectionDrop.DUPLICATE_PARAMETER
    else -> null
}

/** Records an omitted legacy view so it is diagnosable rather than silent; always returns null. */
internal fun omitted(symbol: TypedSymbol, drop: ProjectionDrop?): Nothing? {
    logger.debug {
        "Jenkins ${symbol.kind} '${symbol.name}' (${symbol.id}) has no legacy view: ${drop?.reason ?: "unknown"}"
    }
    return null
}
