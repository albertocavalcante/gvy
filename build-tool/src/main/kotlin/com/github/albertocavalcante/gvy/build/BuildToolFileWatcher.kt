// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import java.nio.file.Path

/**
 * Interface for watching build files for changes.
 */
interface BuildToolFileWatcher {
    /**
     * Starts watching for build file changes in the given project directory.
     * @param projectDir The root directory of the project to watch.
     */
    fun startWatching(projectDir: Path)

    /** Replaces model-known inputs only if their dependency generation is still current. */
    fun updateKnownInputs(inputs: KnownBuildInputs, fence: BuildInputFence, generation: Long) = Unit

    /** Submits a client-reported change to the same coalescing path as native events. */
    fun onFileChanged(path: Path) = Unit

    /**
     * Stops watching for changes.
     */
    fun stopWatching()

    /**
     * Checks if the watcher is currently active.
     */
    fun isWatching(): Boolean
}
