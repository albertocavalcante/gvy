// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.build.MavenSourceArtifactResolver
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsPluginManager
import com.github.albertocavalcante.gvy.jenkins.extraction.PluginDownloader
import com.github.albertocavalcante.gvy.jenkins.extraction.PluginSpec
import com.github.albertocavalcante.gvy.jenkins.extraction.PluginsParser
import com.github.albertocavalcante.gvy.jenkins.metadata.JsonMetadataLoader
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path

/**
 * Service to manage Jenkins metadata at startup.
 *
 * Responsibilities:
 * - Load plugin list from configuration
 * - Download plugins via PluginDownloader
 * - Register plugins with JenkinsPluginManager
 */
class JenkinsMetadataService(
    private val pluginManager: JenkinsPluginManager,
    private val configuration: JenkinsConfiguration,
    private val pluginDownloader: PluginDownloader? = null,
    private val workspaceRoot: Path? = null,
) {
    private val logger = KotlinLogging.logger {}

    suspend fun initialize() {
        initializePlugins()
        initializeStaticMetadata()
    }

    private suspend fun initializePlugins() {
        // Use the editor setting when present so the downloaded plugin set matches discovery.
        // The legacy server setting remains a fallback for existing callers.
        val pluginsFileStr = configuration.pluginConfig.pluginsTxtPath?.takeIf { it.isNotBlank() }
            ?: configuration.pluginsFile
        if (pluginsFileStr.isNullOrBlank()) {
            logger.debug { "No plugins file configured" }
            return
        }

        val pluginsFile = resolvePath(pluginsFileStr)
        if (!Files.exists(pluginsFile)) {
            logger.warn { "Configured plugins file does not exist: $pluginsFile" }
            return
        }

        logger.info { "Loading Jenkins plugins from: $pluginsFile" }

        val plugins =
            runCatching { PluginsParser.parse(pluginsFile) }
                .onFailure { throwable ->
                    rethrowIfCancellationOrError(throwable)
                    logger.error(throwable) { "Failed to parse plugins file: $pluginsFile" }
                }
                .getOrNull()

        if (!plugins.isNullOrEmpty()) {
            if (pluginDownloader != null) {
                registerPlugins(plugins, pluginDownloader)
            } else {
                val cacheDir = MavenSourceArtifactResolver.getDefaultCacheDir().parent.resolve("jenkins-plugins")
                PluginDownloader(cacheDir).use { downloader -> registerPlugins(plugins, downloader) }
            }
            logger.info { "Loaded ${plugins.size} plugins from $pluginsFile" }
        }
    }

    private suspend fun registerPlugins(plugins: List<PluginSpec>, downloader: PluginDownloader) {
        plugins.forEach { plugin ->
            runCatching {
                logger.debug { "Downloading plugin: ${plugin.id}" }
                val jarPath = downloader.download(plugin.id, plugin.version)
                pluginManager.registerPluginJar(plugin.id, jarPath)
            }.onFailure { throwable ->
                rethrowIfCancellationOrError(throwable)
                logger.error(throwable) { "Failed to load plugin: ${plugin.id}" }
            }
        }
    }

    private fun resolvePath(configuredPath: String): Path =
        workspaceRoot?.resolve(Path(configuredPath)) ?: Path(configuredPath)

    private suspend fun initializeStaticMetadata() {
        val metadataFileStr = configuration.jenkinsMetadataFile
        if (metadataFileStr.isNullOrBlank()) return

        val metadataFile = resolvePath(metadataFileStr)
        if (!Files.exists(metadataFile)) {
            logger.warn { "Configured metadata file does not exist: $metadataFile" }
            return
        }

        runCatching {
            logger.info { "Loading static Jenkins metadata from: $metadataFile" }
            val metadata = JsonMetadataLoader().load(metadataFile)
            pluginManager.registerStaticMetadata(metadata)
            logger.info { "Successfully registered static Jenkins metadata" }
        }
            .onFailure { throwable ->
                rethrowIfCancellationOrError(throwable)
                logger.error(throwable) { "Failed to load static metadata from: $metadataFile" }
            }
    }
}
