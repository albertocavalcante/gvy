// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import com.github.albertocavalcante.gvy.build.BuildTool
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.bsp.BspBuildTool
import com.github.albertocavalcante.gvy.build.gradle.GradleBuildTool
import com.github.albertocavalcante.gvy.build.maven.MavenBuildTool

/**
 * The build tools the server detects, in priority order.
 *
 * The Build Server Protocol tool is only among them when [bspEnabled]: it runs the command line a `.bsp` connection
 * file names, and that file can come with the workspace. Leaving the tool out, rather than teaching detection to
 * skip it, means no build strategy or other setting can select it. Every tool asks [authority] before it executes.
 */
internal fun analysisBuildTools(bspEnabled: Boolean, authority: ExecutionAuthoritySource): List<BuildTool> =
    listOfNotNull(
        if (bspEnabled) BspBuildTool(authority = authority) else null,
        GradleBuildTool(authority = authority),
        MavenBuildTool(authority = authority),
    )
