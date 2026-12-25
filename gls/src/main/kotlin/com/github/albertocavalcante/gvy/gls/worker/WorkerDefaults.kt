// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.worker

import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionRange
import groovy.lang.GroovySystem

private const val DEFAULT_WORKER_ID = "in-process-default"

/** The range has an inclusive upper bound only; no Groovy line has this many patch releases. */
private const val HIGHEST_PATCH = 9999

/**
 * The default in-process worker runs the compiler loaded into this process, so it supports that compiler's line
 * only: `major.minor.0`, including its pre-releases, up to any patch release of that minor. [loadedVersion] is read
 * at run time. A project on another line is not claimed by this worker, and selection then falls back to the
 * default session as before.
 */
internal fun defaultWorkerDescriptors(loadedVersion: String = GroovySystem.getVersion()): List<WorkerDescriptor> {
    val loaded = parseGroovyVersion(loadedVersion)
    return listOf(
        WorkerDescriptor(
            id = DEFAULT_WORKER_ID,
            supportedRange = GroovyVersionRange(
                minInclusive = parseGroovyVersion("${loaded.major}.${loaded.minor}.0-alpha-1"),
                maxInclusive = parseGroovyVersion("${loaded.major}.${loaded.minor}.$HIGHEST_PATCH"),
            ),
            capabilities = WorkerCapabilities(features = setOf(WorkerFeature.AST, WorkerFeature.SYMBOLS)),
            connector = WorkerConnector.InProcess,
        ),
    )
}

private fun parseGroovyVersion(raw: String): GroovyVersion =
    requireNotNull(GroovyVersion.parse(raw)) { "Failed to parse Groovy version: $raw" }

/**
 * Whether selecting this worker (null: none) parses with the compiler loaded into this process. The built-in worker
 * claims that compiler's line only, and a project on another line gets no worker, but both parse the same way.
 */
internal fun WorkerDescriptor?.parsesWithLoadedCompiler(): Boolean = this == null || id == DEFAULT_WORKER_ID
