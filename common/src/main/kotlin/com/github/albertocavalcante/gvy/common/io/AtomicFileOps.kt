// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.io

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Shared atomic-move helpers for temporary-file publication across modules.
 */
object AtomicFileOps {

    /**
     * Moves [source] to [target], replacing any existing file at [target], using
     * [StandardCopyOption.ATOMIC_MOVE] when supported and falling back to a regular replace move
     * on [AtomicMoveNotSupportedException].
     */
    fun moveAtomicallyWithFallback(source: Path, target: Path): Path = try {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}
