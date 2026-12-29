// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

@file:Suppress(
    "TooGenericExceptionCaught", // Plugin resolution uses catch-all for resilience
    "ReturnCount", // Multiple early returns are clearer in search methods
    "NestedBlockDepth", // Plugin resolution has inherent nesting
    "LoopWithTooManyJumpStatements", // Iterating plugins with multiple guard clauses (continue)
)

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.build.MavenSourceArtifactResolver
import com.github.albertocavalcante.gvy.build.SourceArtifactResolver
import com.github.albertocavalcante.gvy.jenkins.config.JenkinsPluginConfiguration
import com.github.albertocavalcante.gvy.jenkins.metadata.BundledJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.BundledJenkinsMetadataLoader
import com.github.albertocavalcante.gvy.jenkins.metadata.JenkinsStepMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MetadataMerger
import com.github.albertocavalcante.gvy.jenkins.metadata.StableStepDefinitions
import com.github.albertocavalcante.gvy.jenkins.updatecenter.JenkinsUpdateCenterClient
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/**
 * Central orchestrator for Jenkins plugin metadata resolution.
 *
 * Implements a functional pipeline strategy where sources are folded:
 * 1. **Bundled**: Base fallback (static stubs)
 * 2. **Stable**: Hardcoded core definitions
 * 3. **Static Metadata**: Loaded from JSON file (Configurable)
 * 4. **User Config & Downloaded**: Plugins specified in plugins.txt or downloaded
 * 5. **Classpath**: Project dependencies (Highest priority)
 */
@Suppress("UnusedPrivateProperty") // TODO: updateCenterClient and cacheDir reserved for future use
class JenkinsPluginManager(
    private val sourceResolver: SourceArtifactResolver = MavenSourceArtifactResolver(),
    private val metadataExtractor: JenkinsPluginMetadataExtractor = JenkinsPluginMetadataExtractor(),
    private val updateCenterClient: JenkinsUpdateCenterClient? = null,
    private val pluginConfiguration: JenkinsPluginConfiguration = JenkinsPluginConfiguration(),
    private val cacheDir: Path = MavenSourceArtifactResolver.getDefaultCacheDir().parent.resolve("jenkins-plugins"),
) {

    private val logger = KotlinLogging.logger {}

    // Thread-safe lazy loading
    private val bundledMetadataLoader = BundledJenkinsMetadataLoader()
    private val bundledMetadataMutex = Mutex()
    private var bundledMetadataCache: BundledJenkinsMetadata? = null

    // Cache for extracted metadata from JARs (Jar Path -> Map<StepName, Step>)
    // Using LRU cache to prevent unbounded growth
    private val extractedMetadataCache = object : LinkedHashMap<String, Map<String, JenkinsStepMetadata>>(
        16,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Map<String, JenkinsStepMetadata>>?,
        ): Boolean = size > MAX_CACHE_SIZE
    }
    private val cacheMutex = Mutex()

    // Cache for user-configured plugins (by workspace)
    // Using LRU cache to prevent unbounded growth
    private val userConfigCache = object : LinkedHashMap<Path, List<JenkinsPluginConfiguration.PluginEntry>>(
        16,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Path, List<JenkinsPluginConfiguration.PluginEntry>>?,
        ): Boolean = size > MAX_CACHE_SIZE
    }
    private val userConfigMutex = Mutex()

    // Cache for downloaded plugin JARs
    // Using LRU cache to prevent unbounded growth; guarded by a monitor so synchronous callers
    // (e.g. JenkinsContext classpath assembly) never need runBlocking.
    private val downloadedPluginCache = object : LinkedHashMap<String, Path>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Path>?): Boolean = size > MAX_CACHE_SIZE
    }
    private val downloadedPluginLock = Any()

    companion object {
        /**
         * Maximum size for LRU caches to prevent unbounded growth.
         * Applied to metadata, user config, and downloaded plugin caches.
         */
        private const val MAX_CACHE_SIZE = 100
    }

    // Cache for registered static metadata
    private var staticMetadataCache: BundledJenkinsMetadata? = null
    private val staticMetadataMutex = Mutex()

    /**
     * Manually register a plugin JAR (e.g. from startup downloader).
     */
    suspend fun registerPluginJar(pluginId: String, jarPath: Path) {
        synchronized(downloadedPluginLock) {
            downloadedPluginCache[pluginId] = jarPath
        }
        logger.debug { "Registered plugin JAR for $pluginId: $jarPath" }
    }

    /**
     * Get all registered/downloaded plugin JARs.
     */
    fun getRegisteredPluginJars(): List<Path> = synchronized(downloadedPluginLock) {
        downloadedPluginCache.values.toList()
    }

    /**
     * Register static metadata (e.g. from JSON file).
     */
    suspend fun registerStaticMetadata(metadata: BundledJenkinsMetadata) {
        staticMetadataMutex.withLock {
            // Simplistic merge: overwrite (since we expect one main file)
            // Or we could implement deep merging logic here if needed via MetadataMerger.
            staticMetadataCache = metadata
        }
        logger.debug { "Registered static Jenkins metadata with ${metadata.steps.size} steps" }
    }

    /**
     * Resolve metadata for a Jenkins step using functional pipeline.
     */
    suspend fun resolveStepMetadata(
        stepName: String,
        classpathJars: List<Path> = emptyList(),
        workspaceRoot: Path? = null,
    ): JenkinsStepMetadata? {
        // Define sources from lowest to highest priority
        // Collect candidate steps from each tier (ordered by priority: Lowest -> Highest)
        val candidates = mutableListOf<JenkinsStepMetadata>()

        // 1. Bundled (Lowest)
        getBundledMetadata().getStep(stepName)?.let { candidates.add(it) }

        // 2. Stable Definitions
        StableStepDefinitions.all()[stepName]?.let { candidates.add(it) }

        // 3. Static Metadata (Medium-Low)
        getStaticMetadata()?.getStep(stepName)?.let { candidates.add(it) }

        // 4. User Config & Downloaded (Medium)
        // Check user config first
        if (workspaceRoot != null) {
            findStepInUserConfig(stepName, workspaceRoot)?.let { candidates.add(it) }
        }
        // Then downloaded plugins (fallback heuristic)
        findStepInDownloadedPlugins(stepName)?.let { candidates.add(it) }

        // 5. Classpath (Highest)
        findStepInClasspath(stepName, classpathJars)?.let { candidates.add(it) }

        if (candidates.isEmpty()) return null

        // Reduce using the Semigroup to merge parameters deeply
        // acc = lower priority, next = higher priority. 'combine' ensures next overrides acc where appropriate.
        return candidates.reduce { acc, next ->
            MetadataMerger.mergeStepParameters(acc, next)
        }
    }

    // --- Helper lookup methods (Lazy / Specific) ---

    private suspend fun findStepInClasspath(stepName: String, classpathJars: List<Path>): JenkinsStepMetadata? =
        classpathJars.firstNotNullOfOrNull { jar ->
            getMetadataFromJar(jar)[stepName]
        }

    private suspend fun findStepInUserConfig(stepName: String, workspaceRoot: Path): JenkinsStepMetadata? =
        loadUserPlugins(workspaceRoot).firstNotNullOfOrNull { plugin ->
            plugin.toMavenCoordinates()?.let { coords ->
                resolvePluginJar(coords)?.let { jarPath ->
                    getMetadataFromJar(jarPath)[stepName]
                }
            }
        }

    private suspend fun findStepInDownloadedPlugins(stepName: String): JenkinsStepMetadata? {
        val downloadedJars = getRegisteredPluginJars()
        return downloadedJars.firstNotNullOfOrNull { jarPath ->
            if (withContext(Dispatchers.IO) { Files.exists(jarPath) }) {
                getMetadataFromJar(jarPath)[stepName]
            } else {
                null
            }
        }
    }

    /**
     * Load user-configured plugins from workspace, with caching.
     */
    private suspend fun loadUserPlugins(workspaceRoot: Path): List<JenkinsPluginConfiguration.PluginEntry> {
        val cached = userConfigMutex.withLock { userConfigCache[workspaceRoot] }
        if (cached != null) return cached
        val loaded = withContext(Dispatchers.IO) {
            pluginConfiguration.loadPluginsFromWorkspace(workspaceRoot)
        }
        return userConfigMutex.withLock {
            userConfigCache.getOrPut(workspaceRoot) { loaded }
        }
    }

    /**
     * Resolve a plugin JAR from Maven coordinates.
     */
    private suspend fun resolvePluginJar(coords: JenkinsPluginConfiguration.MavenCoordinates): Path? {
        val key = "${coords.groupId}:${coords.artifactId}:${coords.version}"

        // Check cache first
        val cached = synchronized(downloadedPluginLock) { downloadedPluginCache[key] }
        if (cached != null && withContext(Dispatchers.IO) { Files.exists(cached) }) {
            return cached
        }

        // Try to resolve via source resolver
        return try {
            val jarPath = withContext(Dispatchers.IO) {
                sourceResolver.resolveSourceJar(coords.groupId, coords.artifactId, coords.version)
            }
            if (jarPath != null) {
                synchronized(downloadedPluginLock) {
                    downloadedPluginCache[key] = jarPath
                }
            }
            jarPath
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug(e) { "Failed to resolve plugin JAR: $key" }
            null
        }
    }

    /**
     * Get all available step names from all tiers.
     */
    suspend fun getAllKnownSteps(classpathJars: List<Path> = emptyList()): Set<String> {
        val names = mutableSetOf<String>()
        names.addAll(getBundledMetadata().steps.keys)
        names.addAll(StableStepDefinitions.all().keys)
        getStaticMetadata()?.let { names.addAll(it.steps.keys) }

        classpathJars.forEach { jar ->
            names.addAll(getMetadataFromJar(jar).keys)
        }
        return names
    }

    /**
     * EXTRACT metadata from a JAR (or retrieve from cache), returning a Name->Step Map.
     * Renamed to getMetadataFromJar to reflect retrieval + caching.
     */
    private suspend fun getMetadataFromJar(jarPath: Path): Map<String, JenkinsStepMetadata> {
        val key = jarPath.toString()

        val cached = cacheMutex.withLock {
            extractedMetadataCache[key]
        }
        if (cached != null) return cached

        // Check if this looks like a Jenkins plugin
        val fileName = jarPath.fileName.toString()
        if (!isLikelyJenkinsPlugin(fileName)) {
            return emptyMap()
        }

        val extractedList = withContext(Dispatchers.IO) {
            metadataExtractor.extractFromJar(jarPath, fileName.removeSuffix(".jar"))
        }
        val extractedMap = extractedList.associateBy { it.name }

        cacheMutex.withLock {
            extractedMetadataCache[key] = extractedMap
        }

        return extractedMap
    }

    /**
     * Heuristic to identify likely Jenkins plugins.
     */
    private fun isLikelyJenkinsPlugin(fileName: String): Boolean {
        val lowerName = fileName.lowercase()
        return lowerName.contains("workflow") ||
            lowerName.contains("jenkins") ||
            lowerName.contains("pipeline") ||
            lowerName.contains("plugin") ||
            lowerName.contains("credentials") ||
            lowerName.contains("scm")
    }

    /**
     * Get bundled metadata, loading lazily if needed.
     */
    private suspend fun getBundledMetadata(): BundledJenkinsMetadata {
        val cached = bundledMetadataMutex.withLock { bundledMetadataCache }
        if (cached != null) return cached
        val loaded = try {
            withContext(Dispatchers.IO) { bundledMetadataLoader.load() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "Failed to load bundled Jenkins metadata" }
            // Return empty metadata on failure
            BundledJenkinsMetadata(steps = emptyMap(), globalVariables = emptyMap())
        }
        return bundledMetadataMutex.withLock {
            bundledMetadataCache ?: loaded.also { bundledMetadataCache = it }
        }
    }

    /**
     * Get static metadata, safely.
     */
    private suspend fun getStaticMetadata(): BundledJenkinsMetadata? = staticMetadataMutex.withLock {
        staticMetadataCache
    }

    /**
     * Force refresh of cached metadata.
     */
    suspend fun invalidateCache() {
        cacheMutex.withLock {
            extractedMetadataCache.clear()
        }
        bundledMetadataMutex.withLock {
            bundledMetadataCache = null
        }
        staticMetadataMutex.withLock {
            staticMetadataCache = null
        }
        userConfigMutex.withLock {
            userConfigCache.clear()
        }
        logger.info { "Invalidated Jenkins plugin manager cache" }
    }
}
