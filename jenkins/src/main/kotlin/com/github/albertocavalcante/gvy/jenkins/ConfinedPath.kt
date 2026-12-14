// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Resolves a workspace-supplied [value] against [base], or returns null when it is not confined to [base].
 *
 * A value is refused when it is empty, absolute, not a valid path, or resolves (after normalisation) to [base]
 * itself or outside it. The returned path is normalised. The check is lexical: it does not follow symbolic links.
 */
internal fun resolveConfined(base: Path, value: String): Path? {
    val normalizedBase = base.normalize()
    val resolved = try {
        val candidate = Path.of(value)
        if (value.isEmpty() || candidate.isAbsolute) return null
        normalizedBase.resolve(candidate).normalize()
    } catch (_: InvalidPathException) {
        return null
    }
    return resolved.takeIf { it != normalizedBase && it.startsWith(normalizedBase) }
}
