// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import java.nio.file.Path

/** Information messages for a build tool's notices, such as a Maven wrapper it did not run. */
internal fun buildToolNotices(notices: List<String>): List<MessageParams> =
    notices.map { notice -> MessageParams(MessageType.Info, notice) }

/**
 * Remembers which build-tool notices each workspace has shown. Dependencies are resolved again whenever a build file
 * changes, and the same notice on every resolution would only be noise.
 */
internal class ShownNotices {
    private val shown = mutableSetOf<Pair<Path, String>>()

    /** The [notices] that [workspaceRoot] has not shown yet, in order and without repeats; they now count as shown. */
    @Synchronized
    fun firstShown(workspaceRoot: Path, notices: List<String>): List<String> {
        val unseen = mutableListOf<String>()
        for (notice in notices) {
            if (shown.add(workspaceRoot to notice)) unseen += notice
        }
        return unseen
    }
}
