// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsPluginManager
import com.github.albertocavalcante.gvy.jenkins.extraction.PluginDownloader
import com.github.albertocavalcante.gvy.jenkins.plugins.PluginConfiguration
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class JenkinsMetadataServiceTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `initialize downloads and registers plugins from plugins file`(): Unit = runBlocking {
        // Arrange
        val pluginManager = mockk<JenkinsPluginManager>(relaxed = true)
        val downloader = mockk<PluginDownloader>()

        val pluginsFile = tempDir.resolve("plugins.txt")
        Files.writeString(pluginsFile, "workflow-aggregator:2.6\nkubernetes:1.30.0")

        val config = JenkinsConfiguration(pluginsFile = pluginsFile.toString())

        val service = JenkinsMetadataService(
            pluginManager = pluginManager,
            configuration = config,
            pluginDownloader = downloader,
        )

        val jarPath1 = tempDir.resolve("workflow-aggregator.jar")
        val jarPath2 = tempDir.resolve("kubernetes.jar")

        coEvery { downloader.download("workflow-aggregator", "2.6") } returns jarPath1
        coEvery { downloader.download("kubernetes", "1.30.0") } returns jarPath2

        // Act
        service.initialize()

        // Assert
        coVerify {
            downloader.download("workflow-aggregator", "2.6")
            pluginManager.registerPluginJar("workflow-aggregator", jarPath1)

            downloader.download("kubernetes", "1.30.0")
            pluginManager.registerPluginJar("kubernetes", jarPath2)
        }
    }

    @Test
    fun `editor plugin file is resolved relative to the workspace and overrides the legacy setting`(): Unit =
        runBlocking {
            val pluginManager = mockk<JenkinsPluginManager>(relaxed = true)
            val downloader = mockk<PluginDownloader>()
            val configDir = Files.createDirectories(tempDir.resolve("config"))
            Files.writeString(configDir.resolve("plugins.txt"), "editor-plugin:1")
            val oldFile = Files.writeString(tempDir.resolve("legacy.txt"), "old-plugin:2")
            val jar = tempDir.resolve("editor-plugin.jar")
            coEvery { downloader.download("editor-plugin", "1") } returns jar
            val config = JenkinsConfiguration(
                pluginConfig = PluginConfiguration(pluginsTxtPath = "config/plugins.txt"),
                pluginsFile = oldFile.toString(),
            )

            JenkinsMetadataService(pluginManager, config, downloader, workspaceRoot = tempDir).initialize()

            coVerify(exactly = 1) { downloader.download("editor-plugin", "1") }
            coVerify(exactly = 1) { pluginManager.registerPluginJar("editor-plugin", jar) }
            coVerify(exactly = 0) { downloader.download("old-plugin", any()) }
        }

    @Test
    fun `auto discovery does not initiate plugin downloads`(): Unit = runBlocking {
        val pluginManager = mockk<JenkinsPluginManager>(relaxed = true)
        val downloader = mockk<PluginDownloader>()
        Files.writeString(tempDir.resolve("plugins.txt"), "discovered-plugin:1")
        JenkinsMetadataService(
            pluginManager,
            JenkinsConfiguration(),
            downloader,
            workspaceRoot = tempDir,
        ).initialize()

        coVerify(exactly = 0) { downloader.download(any(), any()) }
    }

    @Test
    fun `configured static metadata loads without a plugin file`(): Unit = runBlocking {
        val pluginManager = mockk<JenkinsPluginManager>(relaxed = true)
        val downloader = mockk<PluginDownloader>()
        Files.writeString(tempDir.resolve("metadata.json"), """{"steps":{},"globalVariables":{}}""")
        val config = JenkinsConfiguration(jenkinsMetadataFile = "metadata.json")

        JenkinsMetadataService(pluginManager, config, downloader, workspaceRoot = tempDir).initialize()

        coVerify(exactly = 1) { pluginManager.registerStaticMetadata(any()) }
        coVerify(exactly = 0) { downloader.download(any(), any()) }
    }

    @Test
    fun `initialize does nothing if plugins file is missing`(): Unit = runBlocking {
        val pluginManager = mockk<JenkinsPluginManager>(relaxed = true)
        val downloader = mockk<PluginDownloader>()
        val config = JenkinsConfiguration(pluginsFile = "non/existent/path.txt")

        val service = JenkinsMetadataService(
            pluginManager = pluginManager,
            configuration = config,
            pluginDownloader = downloader,
        )

        service.initialize()

        coVerify(exactly = 0) { downloader.download(any(), any()) }
    }
}
