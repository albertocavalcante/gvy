// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Resolves a workspace-supplied [value] against [base], or returns null when it is not confined to [base].
 *
 * A value is refused when it is empty, absolute, not a valid path, or resolves (after normalisation) to [base]
 * itself or outside it. A segment that ends in a dot or a space is refused too: Windows strips those, so `...`
 * would name [base] itself. The returned path is absolute and normalised. The check is lexical: it does not follow
 * symbolic links.
 */
internal fun resolveConfined(base: Path, value: String): Path? {
    val absoluteBase = base.toAbsolutePath().normalize()
    val resolved = try {
        // The base's own file system: `Path.of` would build a default-file-system path that cannot be resolved
        // against a base that lives elsewhere.
        val candidate = base.fileSystem.getPath(value)
        if (value.isEmpty() || candidate.isAbsolute) null else absoluteBase.resolve(candidate).normalize()
    } catch (_: InvalidPathException) {
        null
    }
    return resolved?.takeIf { it.isStrictlyInside(absoluteBase) }
}

private fun Path.isStrictlyInside(base: Path): Boolean {
    if (this == base || !startsWith(base)) return false
    return base.relativize(this).none { segment -> segment.toString().last() in STRIPPED_ON_WINDOWS }
}

private const val STRIPPED_ON_WINDOWS = ". "
