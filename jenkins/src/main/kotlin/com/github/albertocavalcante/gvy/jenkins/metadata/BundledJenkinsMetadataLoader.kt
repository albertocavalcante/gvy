// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.metadata

import com.github.albertocavalcante.gvy.jenkins.metadata.json.MetadataJson
import com.github.albertocavalcante.gvy.jenkins.metadata.json.toBundledMetadata
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException

/**
 * Loads bundled Jenkins metadata from resources.
 *
 * This loader reads the `jenkins-stubs-metadata.json` file bundled with the LSP,
 * providing immediate Jenkins step completions without requiring user configuration.
 *
 * Supports:
 * - Pipeline steps (sh, echo, git, etc.)
 * - Global variables (env, params, currentBuild, etc.)
 * - Post build conditions (always, success, failure, etc.)
 * - Declarative options (timestamps, disableConcurrentBuilds, etc.)
 * - Agent types (any, none, label, docker, etc.)
 *
 * @see BundledJenkinsMetadata
 */
class BundledJenkinsMetadataLoader {
    private val logger = KotlinLogging.logger {}
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private const val METADATA_RESOURCE = "/jenkins-stubs-metadata.json"
    }

    /**
     * Load bundled Jenkins metadata from resources.
     *
     * @return Parsed metadata
     * @throws IllegalStateException if metadata resource not found or invalid
     */
    fun load(): BundledJenkinsMetadata {
        logger.debug { "Loading bundled Jenkins metadata from $METADATA_RESOURCE" }

        val resourceStream = javaClass.getResourceAsStream(METADATA_RESOURCE)
            ?: error("Bundled Jenkins metadata not found: $METADATA_RESOURCE")

        return try {
            val jsonString = resourceStream.bufferedReader().use { it.readText() }
            val metadataJson = json.decodeFromString<MetadataJson>(jsonString)
            metadataJson.toBundledMetadata()
        } catch (e: SerializationException) {
            failLoad(e)
        } catch (e: IOException) {
            failLoad(e)
        } catch (e: IllegalArgumentException) {
            failLoad(e)
        }
    }

    private fun failLoad(e: Exception): Nothing {
        logger.error(e) { "Failed to load bundled Jenkins metadata" }
        throw IllegalStateException("Failed to parse bundled Jenkins metadata: ${e.message}", e)
    }
}
