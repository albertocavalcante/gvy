// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.version.CompilerMismatch
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetOrigin
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.services.LanguageClient
import java.nio.file.Path

/** Machine-readable code of the `groovy/status` warning that a target Groovy version differs from the loaded one. */
const val TARGET_VERSION_MISMATCH_STATUS = "TARGET_GROOVY_VERSION_MISMATCH"

/**
 * Tells the user once per target context (the workspace, and Jenkins files) that their files target a Groovy line
 * other than the compiler gvy loaded, and keeps the server status in step while that holds.
 *
 * It is told of the target of each file that is compiled ([observe]), so a context that has no file open says
 * nothing. A context with no known target, or with a matching line, says nothing and clears its status. The notice
 * text names both versions and where the target came from, so changing the override shows a new notice.
 */
internal class TargetVersionNotices(
    private val client: () -> LanguageClient?,
    private val workspaceRoot: () -> Path?,
    private val status: (StatusNotification) -> Unit,
    private val loaded: () -> GroovyVersion? = CompilerMismatch::loadedCompiler,
) {
    private val shown = ShownNotices()
    private val active = mutableMapOf<String, String>()

    /** Called for each compiled file with its [target], or null when none is known. */
    fun observe(target: TargetGroovyVersion?) {
        val context = if (target?.origin == TargetOrigin.JENKINS) JENKINS_CONTEXT else WORKSPACE_CONTEXT
        val notice = CompilerMismatch.of(target, loaded())?.notice
        val statusChange = synchronized(this) { update(context, notice) } ?: return
        notice?.let { announce(it) }
        status(statusChange)
    }

    /** Records [notice] for [context]; returns the status to send when the set of active notices changed. */
    private fun update(context: String, notice: String?): StatusNotification? {
        val previous = if (notice == null) active.remove(context) else active.put(context, notice)
        if (previous == notice) return null
        return if (active.isEmpty()) {
            StatusNotification(Health.Ok, true, "Ready")
        } else {
            StatusNotification(
                Health.Warning,
                true,
                active.toSortedMap().values.joinToString(" "),
                errorCode = TARGET_VERSION_MISMATCH_STATUS,
            )
        }
    }

    private fun announce(notice: String) {
        val root = workspaceRoot() ?: Path.of("")
        if (shown.firstShown(root, listOf(notice)).isEmpty()) return
        client()?.showMessage(MessageParams(MessageType.Warning, notice))
    }

    private companion object {
        const val WORKSPACE_CONTEXT = "workspace"
        const val JENKINS_CONTEXT = "jenkins"
    }
}
