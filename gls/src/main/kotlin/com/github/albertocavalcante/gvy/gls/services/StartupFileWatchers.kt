// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import org.eclipse.lsp4j.FileSystemWatcher
import org.eclipse.lsp4j.jsonrpc.messages.Either

/** Default glob patterns watched dynamically when the LSP client supports `workspace/didChangeWatchedFiles`. */
private val DEFAULT_WATCH_PATTERNS = listOf(
    "**/.codenarc",
    "**/codenarc.xml",
    "**/codenarc.groovy",
    "**/codenarc.properties",
    "**/*.gdsl",
    "**/build.gradle",
    "**/build.gradle.kts",
    "**/settings.gradle",
    "**/settings.gradle.kts",
    "**/pom.xml",
    "**/gradle.properties",
    "**/gradle/libs.versions.toml",
    "**/gradle/wrapper/gradle-wrapper.properties",
    "**/*.gradle.kts",
    "**/*.groovy",
    "**/*.java",
    // The rename guard's workspace walk also reads these; watching them refreshes it sooner.
    "**/*.gvy",
    "**/*.gy",
    "**/*.gsh",
    "**/*.gradle",
    "**/Jenkinsfile",
    "**/*.jenkinsfile",
)

internal fun createFileSystemWatchers(allWatchKinds: Int): List<FileSystemWatcher> =
    DEFAULT_WATCH_PATTERNS.map { pattern -> FileSystemWatcher(Either.forLeft(pattern), allWatchKinds) }
