// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.version.CompilerMismatch
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.services.LanguageClient
import java.nio.file.Path

/** What one target context currently targets, as `groovy/runtimeFacts` reports it. */
data class TargetVersionState(
    /** `workspace` or `jenkins`. */
    val context: String,
    val version: String,
    /** `override`, `jenkins` or `dependency`. */
    val source: String,
    val loadedCompiler: String,
    /** Whether the target's `major.minor` differs from the loaded compiler's. */
    val mismatch: Boolean,
)

/**
 * Tells the user once per target context (the workspace, and Jenkins files) that their files target a Groovy line
 * other than the compiler gvy loaded, and records the current state of each context for `groovy/runtimeFacts`.
 *
 * It is told of the target of each file that is compiled ([observe]), so a context that has no file open says
 * nothing. A context is the kind of file, not what decided its version, so an override that retargets Jenkins files
 * updates the Jenkins context. A context with no known target, or with a matching line, says nothing and shows no
 * mismatch. The notice text names both versions and where the target came from, so changing the override shows a
 * new notice.
 */
internal class TargetVersionNotices(
    private val client: () -> LanguageClient?,
    private val workspaceRoot: () -> Path?,
    private val overrideSetting: () -> String? = { null },
    private val loaded: () -> GroovyVersion? = CompilerMismatch::loadedCompiler,
) {
    private val shown = ShownNotices()
    private val states = java.util.TreeMap<String, TargetVersionState>()
    private val notices = mutableMapOf<String, String>()
    private var checkedOverride: String? = null

    /** Called for each compiled file with its [target], or null when none is known. */
    fun observe(target: TargetGroovyVersion?, jenkinsFile: Boolean = target?.jenkinsFile == true) {
        checkOverride()
        val context = if (jenkinsFile) JENKINS_CONTEXT else WORKSPACE_CONTEXT
        val loadedVersion = loaded()
        val mismatch = CompilerMismatch.of(target, loadedVersion)
        val notice = mismatch?.notice
        val changed = synchronized(this) { record(context, target, loadedVersion, mismatch != null, notice) }
        if (changed && notice != null) announce(notice)
    }

    /** The state of each context seen so far, ordered by context. */
    @Synchronized
    fun snapshot(): List<TargetVersionState> = states.values.toList()

    /** Tells the user, once per value, that the `groovy.language.version` setting is not a Groovy version. */
    fun invalidOverride(raw: String) = announce(
        "The groovy.language.version setting \"$raw\" is not a Groovy version, so it is ignored.",
    )

    private fun checkOverride() {
        val raw = overrideSetting()?.takeIf { it.isNotBlank() }
        val first = synchronized(this) { (raw != checkedOverride).also { checkedOverride = raw } }
        if (first && raw != null && GroovyVersion.parse(raw) == null) invalidOverride(raw)
    }

    /** Records the context's state; true when its notice differs from the one it had. */
    private fun record(
        context: String,
        target: TargetGroovyVersion?,
        loadedVersion: GroovyVersion?,
        mismatch: Boolean,
        notice: String?,
    ): Boolean {
        if (target == null || loadedVersion == null) {
            states.remove(context)
        } else {
            states[context] = TargetVersionState(
                context,
                target.display,
                target.origin.code,
                loadedVersion.raw,
                mismatch,
            )
        }
        return if (notice == null) notices.remove(context) != null else notices.put(context, notice) != notice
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
