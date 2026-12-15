// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.bsp

import ch.epfl.scala.bsp4j.DependencyModulesResult
import ch.epfl.scala.bsp4j.MavenDependencyModule
import ch.epfl.scala.bsp4j.MavenDependencyModuleArtifact
import ch.epfl.scala.bsp4j.SourcesResult
import com.github.albertocavalcante.gvy.build.BspCompatibleBuildTool
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ExecutionGate
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import com.google.gson.Gson
import com.google.gson.JsonElement
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists

/**
 * BSP (Build Server Protocol) build tool for Bazel, sbt, and Mill.
 *
 * Connects to BSP servers that advertise themselves via .bsp directory JSON files.
 * This enables support for build tools without direct API implementations.
 */
class BspBuildTool internal constructor(
    private val authority: ExecutionAuthoritySource = ExecutionAuthoritySource.UNCONFIGURED,
    // Last, so a trailing lambda keeps meaning the client factory.
    private val clientFactory: (BspConnectionDetails, Path) -> BspClient,
) : BspCompatibleBuildTool {

    /** [authority] says whether this session may start the workspace's BSP server; read again on every resolve. */
    constructor(
        authority: ExecutionAuthoritySource = ExecutionAuthoritySource.UNCONFIGURED,
    ) : this(authority, ::BspClient)

    private val logger = KotlinLogging.logger {}

    private companion object {
        private const val MAVEN_DATA_KIND = "maven"
        private val gson = Gson()
    }

    override val name: String = "BSP"

    override fun canHandle(workspaceRoot: Path): Boolean {
        val bspDir = workspaceRoot.resolve(".bsp")
        if (!bspDir.exists()) return false
        return BspConnectionDetails.findConnectionFiles(workspaceRoot).isNotEmpty()
    }

    override fun resolve(workspaceRoot: Path, onProgress: ((String) -> Unit)?): WorkspaceResolution {
        // Refused before the connection file is even read.
        ExecutionGate.require(authority.current())
        val connection = BspConnectionDetails.findFirst(workspaceRoot) ?: run {
            val message = "No BSP connection found in ${workspaceRoot.resolve(".bsp")}"
            logger.warn { message }
            return WorkspaceResolution.failed("BSP_CONNECTION_NOT_FOUND", message)
        }

        logger.info { "Resolving dependencies via BSP server: ${connection.name}" }
        onProgress?.invoke("Connecting to ${connection.name}...")

        return clientFactory(connection, workspaceRoot).use { client ->
            // Asked again here, at the process start: the authority may have been revoked since the check above.
            val permit = ExecutionGate.require(authority.current())
            if (!client.connect(permit, onProgress)) {
                val message = "Failed to connect to BSP server ${connection.name}"
                logger.error { message }
                return@use WorkspaceResolution.failed("BSP_CONNECTION_FAILED", message)
            }

            onProgress?.invoke("Fetching build targets...")
            val targets = client.workspaceBuildTargets()
            if (targets == null) {
                val message = "Failed to discover targets from BSP server ${connection.name}"
                logger.warn { message }
                return@use WorkspaceResolution.failed("BSP_TARGET_DISCOVERY_FAILED", message)
            }
            if (targets.targets.isEmpty()) {
                logger.warn { "No build targets found from BSP server" }
                return@use WorkspaceResolution.empty()
            }

            val targetIds = targets.targets.map { it.id }
            logger.info { "Found ${targetIds.size} build targets" }

            // TODO(#1859): Report incomplete source and dependency metadata explicitly.
            //   See: https://github.com/albertocavalcante/gvy/issues/1859
            onProgress?.invoke("Fetching source directories...")
            val sources = client.buildTargetSources(targetIds)
            val sourceDirectories = extractSourceDirectories(sources)

            onProgress?.invoke("Fetching dependencies...")
            val deps = client.buildTargetDependencyModules(targetIds)
            val dependencies = extractDependencies(deps)

            logger.info { "BSP resolution complete: ${dependencies.size} deps, ${sourceDirectories.size} sources" }
            onProgress?.invoke("${connection.name}: ${dependencies.size} dependencies loaded")

            WorkspaceResolution(dependencies, sourceDirectories)
        }
    }

    private fun extractSourceDirectories(result: SourcesResult?): List<Path> = result?.items
        ?.flatMap { it.sources }
        ?.mapNotNull { source -> uriToPath(source.uri) }
        ?.filter { it.exists() }
        ?.distinct()
        ?: emptyList()

    private fun extractDependencies(result: DependencyModulesResult?): List<Path> = result?.items
        ?.flatMap { it.modules }
        ?.flatMap { module ->
            if (module.dataKind != MAVEN_DATA_KIND) {
                logger.debug { "Skipping dependency module of kind '${module.dataKind}', expected '$MAVEN_DATA_KIND'" }
                return@flatMap emptyList<String>()
            }
            mavenArtifacts(module.data)
                .filter { it.classifier.isNullOrEmpty() }
                .mapNotNull { it.uri }
        }
        ?.mapNotNull { uri -> uriToPath(uri) }
        ?.filter { it.exists() && it.toString().endsWith(".jar") }
        ?.distinct()
        ?: emptyList()

    /** bsp4j delivers `data` as a gson [JsonElement]; in-process servers may hand over the typed object. */
    private fun mavenArtifacts(data: Any?): List<MavenDependencyModuleArtifact> = when (data) {
        is MavenDependencyModule -> data.artifacts.orEmpty()
        is JsonElement -> runCatching { gson.fromJson(data, MavenDependencyModule::class.java)?.artifacts.orEmpty() }
            .onFailure { logger.debug(it) { "Could not decode Maven dependency module data" } }
            .getOrDefault(emptyList())
        else -> emptyList()
    }

    private fun uriToPath(uri: String): Path? = runCatching {
        Paths.get(URI.create(uri))
    }.onFailure {
        logger.debug { "Could not resolve URI: $uri" }
    }.getOrNull()
}
