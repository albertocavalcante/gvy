// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.build.ResolutionCodes
import com.github.albertocavalcante.gvy.build.ResolutionFailureDetail
import com.github.albertocavalcante.gvy.build.ResolutionStatus

/** Converts a [ResolutionStatus.Failed] into structured [ErrorDetails] for LSP status notifications. */
internal fun toStartupErrorDetails(status: ResolutionStatus.Failed): ErrorDetails = when (status.code) {
    ResolutionCodes.TOOLCHAIN_PROVISIONING_FAILED ->
        toolchainError(status.details as? ResolutionFailureDetail.ToolchainProvisioning)
    ResolutionCodes.GRADLE_JDK_INCOMPATIBLE ->
        gradleJdkError(status.details as? ResolutionFailureDetail.GradleJdkIncompatible)
    ResolutionCodes.GROOVY_JDK_INCOMPATIBLE ->
        groovyJdkError(status.details as? ResolutionFailureDetail.GroovyJdkIncompatible)
    else -> GenericError(
        errorCode = status.code,
        details = emptyMap(),
        suggestions = emptyList(),
    )
}

/** A detail of another kind, or none, renders the code's default payload. */
private fun toolchainError(detail: ResolutionFailureDetail.ToolchainProvisioning?) = ToolchainProvisioningError(
    requiredVersion = detail?.requiredVersion,
    vendor = detail?.vendor,
    platform = detail?.platform,
)

private fun gradleJdkError(detail: ResolutionFailureDetail.GradleJdkIncompatible?) = GradleJdkIncompatibleError(
    gradleVersion = detail?.gradleVersion ?: "unknown",
    jdkVersion = detail?.jdkVersion ?: 0,
    minGradleVersion = detail?.minGradleVersion ?: "unknown",
    maxJdkVersion = detail?.maxJdkVersion,
    suggestions = detail?.suggestions ?: listOf(
        "Update Gradle wrapper to a newer version",
        "Or configure groovy.java.home to use a compatible JDK",
    ),
)

private fun groovyJdkError(detail: ResolutionFailureDetail.GroovyJdkIncompatible?) = GroovyJdkIncompatibleError(
    groovyVersion = null, // Could be extracted from project if available
    jdkVersion = detail?.jdkVersion ?: detail?.currentJdk ?: 0,
    classFileMajorVersion = detail?.majorVersion ?: 0,
    minGroovyVersion = null, // Could be computed from GroovyCompatibilityService
    maxJdkVersion = null, // Could be computed from GroovyCompatibilityService
    suggestions = detail?.suggestions ?: emptyList(),
)
