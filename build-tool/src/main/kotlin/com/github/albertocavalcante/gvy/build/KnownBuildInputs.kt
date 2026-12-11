// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import java.nio.file.Path
import java.util.Collections

/** Exact Gradle projects and scripts observed in a successful model. */
class KnownBuildInputs(projectDirectories: Collection<Path>, buildScripts: Collection<Path>) {
    val projectDirectories: List<Path> = Collections.unmodifiableList(projectDirectories.toList())
    val buildScripts: List<Path> = Collections.unmodifiableList(buildScripts.toList())

    companion object {
        val EMPTY = KnownBuildInputs(emptyList(), emptyList())
    }
}

/** Fences a watcher's short in-memory input update against dependency generation changes. */
class BuildInputFence {
    private var generation = 0L
    private var inputs = KnownBuildInputs.EMPTY

    @Synchronized
    fun advance(value: Long, clear: Boolean = false) {
        require(value >= generation) { "Dependency generation cannot go backwards" }
        generation = value
        if (clear) inputs = KnownBuildInputs.EMPTY
    }

    @Synchronized
    fun install(value: Long, candidate: KnownBuildInputs): Boolean {
        if (generation != value) return false
        inputs = candidate
        return true
    }

    @Synchronized
    fun snapshot(): KnownBuildInputs = inputs
}
