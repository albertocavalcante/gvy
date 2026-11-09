package com.github.albertocavalcante.gvy.gls.compilation

import java.nio.file.Path

/** Immutable workspace inputs captured before a compilation is queued. */
internal data class WorkspaceCompilerInputs(
    val fingerprint: String,
    val classpath: List<Path>,
    val sourceRoots: List<Path>,
    val workspaceSources: List<Path>,
    val revision: Long,
)
