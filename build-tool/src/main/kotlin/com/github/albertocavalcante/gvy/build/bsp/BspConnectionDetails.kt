// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.bsp

import com.github.albertocavalcante.gvy.common.io.ConfinedFiles
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.name

/**
 * BSP connection details parsed from .bsp directory JSON files.
 * BSP servers advertise themselves via JSON files in the .bsp directory.
 */
data class BspConnectionDetails(
    val name: String,
    val version: String,
    val bspVersion: String,
    val languages: List<String>,
    val argv: List<String>,
) {
    companion object {
        private val logger = KotlinLogging.logger {}
        private val jsonParser = Json { ignoreUnknownKeys = true }
        internal const val MAX_BSP_CONFIG_BYTES = 256L * 1024L

        fun findConnectionFiles(workspaceRoot: Path): List<Path> {
            val bspDir = workspaceRoot.resolve(".bsp")
            if (!ConfinedFiles.isConfinedDirectory(workspaceRoot, bspDir)) return emptyList()

            return runCatching {
                Files.list(bspDir).use { stream ->
                    stream.filter {
                        it.extension == "json" && ConfinedFiles.isConfinedRegularFile(workspaceRoot, it)
                    }.toList()
                }
            }.onFailure {
                logger.warn { "Failed to list .bsp directory: ${it.message}" }
            }.getOrDefault(emptyList())
        }

        fun findFirst(workspaceRoot: Path): BspConnectionDetails? =
            findConnectionFiles(workspaceRoot).firstNotNullOfOrNull { file ->
                parse(file)?.also {
                    logger.info { "Found BSP server '${it.name}' v${it.version} from ${file.name}" }
                }
            }

        fun parse(file: Path): BspConnectionDetails? = runCatching {
            ConfinedFiles.readBoundedUtf8(file, MAX_BSP_CONFIG_BYTES)?.let(::parseJson)
        }.onFailure {
            logger.warn { "Failed to parse BSP connection file ${file.name}: ${it.message}" }
        }.getOrNull()

        internal fun parseJson(json: String): BspConnectionDetails? {
            val conn = runCatching {
                jsonParser.decodeFromString<BspConnectionFile>(json)
            }.getOrElse { return null }

            if (conn.argv.isEmpty()) {
                logger.warn { "BSP connection file has empty argv" }
                return null
            }

            return BspConnectionDetails(conn.name, conn.version, conn.bspVersion, conn.languages, conn.argv)
        }
    }

    @Serializable
    private data class BspConnectionFile(
        val name: String,
        val version: String,
        @SerialName("bspVersion") val bspVersion: String,
        val languages: List<String> = emptyList(),
        val argv: List<String>,
    )
}
