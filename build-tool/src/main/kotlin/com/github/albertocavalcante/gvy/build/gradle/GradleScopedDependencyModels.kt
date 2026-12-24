// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

/** Getter-shaped transport only; nullable fields are validated before becoming evidence. */
internal interface GradleScopedDependencyModel {
    val buildDirectory: String?
    val targets: List<GradleSourceSetModel?>?
    val enumerationComplete: Boolean? get() = null
}

internal interface GradleExecutionModel : GradleScopedDependencyModel

internal interface GradleSourceSetModel {
    val projectPath: String?
    val projectDirectory: String?
    val sourceSet: String?
    val configuration: String?

    /** Nominal configuration queried for exact-file coordinate enrichment, not effective graph edges. */
    val enrichmentConfiguration: String?
    val state: String?
    val sourceRoots: List<String?>?
    val sourceFiles: List<String?>? get() = null
    val artifacts: List<GradleClasspathEntryModel?>?
    val executionState: String? get() = null
    val inputFiles: List<String?>? get() = null
    val runtimeClasspath: List<String?>? get() = null
    val runtimeArtifacts: List<GradleClasspathEntryModel?>? get() = null
    val outputDirectories: List<String?>? get() = null
    val preparationTask: String? get() = null
    val compilerTaskState: String? get() = null
    val compilerTaskPath: String? get() = null
    val compilerSourceState: String? get() = null
    val compilerSourceFiles: List<String?>? get() = null
    val compilerClasspathState: String? get() = null
    val compilerClasspath: List<String?>? get() = null
}

internal interface GradleClasspathEntryModel {
    val path: String?
    val coordinateCandidates: List<GradleModuleCoordinatesModel?>?
}

internal interface GradleModuleCoordinatesModel {
    val group: String?
    val module: String?
    val version: String?
}
