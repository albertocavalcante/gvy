// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

@file:Suppress(
    "TooGenericExceptionCaught", // XML parsing and classpath scanning use catch-all for resilience
    "ReturnCount", // Multiple early returns are clearer in search/resolution methods
    "NestedBlockDepth", // Maven repository resolution has inherent complexity
)

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.concurrent.Counter
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gdsl.GdslExecutor
import com.github.albertocavalcante.gvy.gdsl.GdslLoadResults
import com.github.albertocavalcante.gvy.gdsl.GdslLoader
import com.github.albertocavalcante.gvy.jenkins.gdsl.JenkinsGdslAdapter
import com.github.albertocavalcante.gvy.jenkins.metadata.BundledJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.GlobalVariableMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.JenkinsStepMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.SymbolKind
import com.github.albertocavalcante.gvy.jenkins.metadata.TypedCatalogue
import com.github.albertocavalcante.gvy.jenkins.metadata.TypedSymbol
import com.github.albertocavalcante.gvy.jenkins.metadata.VersionedMetadataLoader
import com.github.albertocavalcante.gvy.jenkins.metadata.projectGlobals
import com.github.albertocavalcante.gvy.jenkins.metadata.projectOptions
import com.github.albertocavalcante.gvy.jenkins.metadata.projectSteps
import com.github.albertocavalcante.gvy.jenkins.metadata.toTypedSymbol
import com.github.albertocavalcante.gvy.jenkins.plugins.PluginDiscoveryService
import com.github.albertocavalcante.gvy.jenkins.scanning.JenkinsClasspathScanner
import com.github.albertocavalcante.gvy.jenkins.stubs.JenkinsStubGenerator
import com.github.albertocavalcante.gvy.jenkins.stubs.JenkinsStubSets
import com.github.albertocavalcante.gvy.jenkins.stubs.JenkinsStubsLocation
import com.github.albertocavalcante.gvy.jenkins.stubs.StubSetFileOps
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Test seams for stub generation. Production code uses the defaults.
 *
 * @param warn receives warnings about workspace state; `null` logs them through the context logger.
 */
internal class StubHooks(
    val cacheRoot: Path? = null,
    val generator: JenkinsStubGenerator = JenkinsStubGenerator(),
    val defaultCacheRoot: () -> Path = JenkinsStubsLocation::defaultCacheRoot,
    val warn: ((String) -> Unit)? = null,
    val clock: () -> Instant = Instant::now,
    val fileOps: StubSetFileOps = StubSetFileOps(),
)

/** Inputs used to load and scan metadata, with an optional repository lookup for deterministic tests. */
internal class MetadataSources(
    val bundledMetadataLoader: () -> MergedJenkinsMetadata,
    val classpathScanner: (List<Path>) -> BundledJenkinsMetadata,
    val mavenRepositoryLookupOverride: (() -> Path?)? = null,
)

/**
 * Manages the Jenkins pipeline context, including classpath and GDSL metadata.
 * Keeps Jenkins-specific compilation separate from general Groovy sources.
 *
 * Generated stubs are never written inside [workspaceRoot].
 *
 * File patterns containing `/` match relative to the innermost of [workspaceRoot] and the other open workspace
 * folders that contains the file.
 */
class JenkinsContext private constructor(
    private val configuration: JenkinsConfiguration,
    private val workspaceRoot: Path,
    private val pluginManager: JenkinsPluginManager,
    private val stubHooks: StubHooks,
    private val metadataSources: MetadataSources,
    workspaceFolders: List<Path> = emptyList(),
) {
    internal constructor(
        configuration: JenkinsConfiguration,
        workspaceRoot: Path,
        pluginManager: JenkinsPluginManager,
        bundledMetadataLoader: () -> MergedJenkinsMetadata,
        classpathScanner: (List<Path>) -> BundledJenkinsMetadata,
        stubHooks: StubHooks = StubHooks(),
    ) : this(
        configuration,
        workspaceRoot,
        pluginManager,
        stubHooks,
        MetadataSources(bundledMetadataLoader, classpathScanner),
    )

    internal constructor(
        configuration: JenkinsConfiguration,
        workspaceRoot: Path,
        pluginManager: JenkinsPluginManager,
        metadataSources: MetadataSources,
        stubHooks: StubHooks = StubHooks(),
    ) : this(configuration, workspaceRoot, pluginManager, stubHooks, metadataSources)

    /**
     * @param stubsCacheRoot root for generated stubs; defaults to [JenkinsStubsLocation.defaultCacheRoot].
     * @param workspaceFolders the session's other open workspace folders, for file patterns containing `/`.
     */
    constructor(
        configuration: JenkinsConfiguration,
        workspaceRoot: Path,
        pluginManager: JenkinsPluginManager = JenkinsPluginManager(),
        stubsCacheRoot: Path? = null,
        workspaceFolders: List<Path> = emptyList(),
    ) : this(
        configuration = configuration,
        workspaceRoot = workspaceRoot,
        pluginManager = pluginManager,
        stubHooks = StubHooks(cacheRoot = stubsCacheRoot),
        metadataSources = MetadataSources({ sharedBundledMetadata }, JenkinsClasspathScanner()::scan),
        workspaceFolders = workspaceFolders,
    )

    private val logger = KotlinLogging.logger {}
    private val warn: (String) -> Unit = stubHooks.warn ?: { message -> logger.warn { message } }
    private val libraryResolver = SharedLibraryResolver(configuration)
    private val gdslLoader = GdslLoader()
    private val gdslExecutor = GdslExecutor()
    private val gdslAdapter = JenkinsGdslAdapter()
    private val fileDetector = JenkinsFileDetector(configuration.filePatterns)
    private val patternRoots = WorkspaceRoots(listOf(workspaceRoot) + workspaceFolders)
    private val libraryParser = LibraryParser()
    private val pluginDiscovery = PluginDiscoveryService(workspaceRoot, configuration.pluginConfig)

    /**
     * Builds the classpath for Jenkins pipeline files based on library references.
     * If no references are provided, includes all configured libraries.
     */
    fun buildClasspath(
        libraryReferences: List<LibraryReference>,
        projectDependencies: List<Path> = emptyList(),
    ): List<Path> = buildScopedClasspath(libraryReferences, projectDependencies).entries

    /**
     * [buildClasspath], plus the metadata scan key, which can include the optional metadata-only core.
     * Pass [ScopedClasspath.scanKey] to [getAllMetadata] for this file's own metadata.
     */
    internal fun buildScopedClasspath(
        libraryReferences: List<LibraryReference>,
        projectDependencies: List<Path> = emptyList(),
    ): ScopedClasspath {
        val classpath = mutableListOf<Path>()

        classpath.addProjectDependencies(logger, projectDependencies)

        val librariesToInclude = resolveLibrariesToInclude(configuration, libraryResolver, libraryReferences)
        classpath.addLibrariesToClasspath(logger, librariesToInclude)
        classpath.addSharedLibrarySrcDir(logger, workspaceRoot)
        classpath.addRegisteredPluginJars(logger, pluginManager)

        // Stubs follow this classpath's own scan, even if a newer request has been published meanwhile.
        val scanKey = classpath.withMetadataCore(logger) { findLocalJenkinsCore() }
        val scanned = scanClasspath(scanKey)
        warnAboutLegacyStubsDir()
        val pluginStubs = PluginStubs(
            // A failed scan has no library steps of its own: bundled and GDSL only, never another file's scan.
            publish = { stubsDir ->
                publishStubSet(
                    stubsDir,
                    scanned?.let {
                        withGdsl(buildMergedMetadata(it), gdslSnapshot.value?.metadata)
                    },
                    scanKey,
                )
            },
            // Removes sets no cached classpath uses, keeping the one just published (#1367).
            evict = { stubsDir, published ->
                val live = scans.value.byClasspath.values.mapNotNullTo(mutableSetOf()) { it.stubKey.value }
                stubSets(stubsDir).evict(live + setOfNotNull(published?.fileName?.toString()))
            },
        )
        classpath.tryGenerateStubs(logger, stubHooks.generator, ::stubsDirectory, ::shouldGenerateStubs, pluginStubs)

        return ScopedClasspath(classpath, scanKey)
    }

    /**
     * Older versions generated stubs into the workspace; point users at the leftover dir once per
     * workspace per process. Must not resolve the cache root: that can fail, and this runs outside
     * the guarded stub generation.
     */
    private fun warnAboutLegacyStubsDir() {
        val legacy = JenkinsStubsLocation.legacyWorkspaceDir(workspaceRoot) ?: return
        if (JenkinsStubsLocation.claimLegacyWarning(workspaceRoot)) {
            warn(JenkinsStubsLocation.legacyStubsWarning(legacy))
        }
    }

    private fun stubsDirectory(): Path =
        JenkinsStubsLocation.directoryFor(stubHooks.cacheRoot ?: stubHooks.defaultCacheRoot(), workspaceRoot)

    /**
     * Publishes the plugin stub set for [own] (this classpath's metadata, or null after a failed scan) and
     * returns its directory for the classpath. Falls back to the bundled + GDSL set, never to another file's
     * set; null when no set can be written. Records the key so eviction keeps it (#1367).
     */
    private fun publishStubSet(stubsDir: Path, own: MergedJenkinsMetadata?, scanKey: List<Path>): Path? {
        val sets = stubSets(stubsDir)
        val unscanned = { stubHooks.generator.render(getAllMetadata(null)) }
        val dir = own?.let { sets.publishFirst({ stubHooks.generator.render(it) }, unscanned) }
            ?: sets.publishFirst(unscanned)
        scans.value.byClasspath[scanKey]?.stubKey?.set(dir?.fileName?.toString())
        return dir
    }

    /** The plugin stub sets under a workspace stubs directory (#1367). */
    private val stubSets: (Path) -> JenkinsStubSets = { stubsDir ->
        JenkinsStubSets(stubsDir.resolve(STUB_SETS_DIR), stubHooks.generator, stubHooks.clock, stubHooks.fileOps)
    }

    private fun shouldGenerateStubs(classpath: List<Path>): Boolean {
        // Heuristic: If we don't have workflow-cps jar, we definitely need stubs for CpsScript
        val hasWorkflowCps = classpath.any { it.fileName.toString().contains("workflow-cps") }
        return !hasWorkflowCps
    }

    /**
     * Attempts to find a jenkins-core JAR in the local Maven repository.
     * Uses proper Maven repository detection supporting:
     * - M2_REPO environment variable
     * - Custom localRepository in settings.xml
     * - Cross-platform default paths
     */
    private fun findLocalJenkinsCore(): Path? {
        try {
            // A supplied lookup returning null represents an absent repository, without machine-specific fallback.
            val mavenRepo = if (metadataSources.mavenRepositoryLookupOverride != null) {
                metadataSources.mavenRepositoryLookupOverride.invoke()
            } else {
                resolveMavenRepository()
            }
            if (mavenRepo == null) {
                logger.debug { "Could not determine Maven repository location" }
                return null
            }

            val jenkinsCorePath = mavenRepo.resolve("org/jenkins-ci/main/jenkins-core")
            logger.info { "Looking for jenkins-core in: $jenkinsCorePath" }

            if (!Files.exists(jenkinsCorePath)) {
                logger.debug { "jenkins-core directory not found at $jenkinsCorePath" }
                return null
            }

            // Find the latest version directory (prefer semantic versioning)
            val versionDir = Files.list(jenkinsCorePath).use { stream ->
                stream.filter { Files.isDirectory(it) }
                    .max { p1, p2 -> compareVersions(p1.fileName.toString(), p2.fileName.toString()) }
                    .orElse(null)
            }

            if (versionDir == null) {
                logger.warn { "No version directories found in $jenkinsCorePath" }
                return null
            }
            logger.info { "Selected jenkins-core version: ${versionDir.fileName}" }

            // Find the main jar (not sources/javadoc)
            val jar = Files.list(versionDir).use { stream ->
                stream.filter { path ->
                    val name = path.fileName.toString()
                    name.endsWith(".jar") &&
                        !name.endsWith("-sources.jar") &&
                        !name.endsWith("-javadoc.jar") &&
                        !name.endsWith("-tests.jar")
                }
                    .findFirst()
                    .orElse(null)
            }

            if (jar == null) {
                logger.warn { "No JAR found in $versionDir" }
                return null
            }

            logger.info { "Found jenkins-core JAR: $jar" }
            return jar
        } catch (e: Exception) {
            logger.warn(e) { "Failed to lookup local jenkins-core" }
            return null
        }
    }

    /**
     * Resolves the Maven local repository path using standard Maven resolution order:
     * 1. M2_REPO environment variable
     * 2. localRepository in ~/.m2/settings.xml
     * 3. Default: ~/.m2/repository
     */
    private fun resolveMavenRepository(): Path? {
        // 1. Check M2_REPO environment variable
        val m2RepoEnv = System.getenv("M2_REPO")
        if (!m2RepoEnv.isNullOrBlank()) {
            val envPath = Paths.get(m2RepoEnv)
            if (Files.exists(envPath)) {
                logger.debug { "Using M2_REPO environment variable: $envPath" }
                return envPath
            }
        }

        // Get user home (works cross-platform)
        val userHome = System.getProperty("user.home") ?: return null
        val m2Dir = Paths.get(userHome, ".m2")

        // 2. Check settings.xml for localRepository using proper XML parsing
        val settingsFile = m2Dir.resolve("settings.xml").toFile()
        if (settingsFile.exists()) {
            try {
                val dbf = DocumentBuilderFactory.newInstance().apply {
                    setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    setFeature("http://xml.org/sax/features/external-general-entities", false)
                    setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                    setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                    isXIncludeAware = false
                    isExpandEntityReferences = false
                }
                val db = dbf.newDocumentBuilder()
                val nodeList = db.parse(settingsFile).getElementsByTagName("localRepository")
                if (nodeList.length > 0) {
                    val repoPath = nodeList.item(0).textContent.trim()
                    val customPath = Paths.get(repoPath)
                    if (Files.exists(customPath)) {
                        logger.debug { "Using localRepository from settings.xml: $customPath" }
                        return customPath
                    }
                }
            } catch (e: Exception) {
                logger.debug { "Could not parse settings.xml: ${e.message}" }
            }
        }

        // 3. Default location
        val defaultRepo = m2Dir.resolve("repository")
        if (Files.exists(defaultRepo)) {
            logger.debug { "Using default Maven repository: $defaultRepo" }
            return defaultRepo
        }

        return null
    }

    /**
     * Compares version strings with semantic versioning awareness.
     */
    private fun compareVersions(v1: String, v2: String): Int {
        val parts1 = v1.split(VERSION_SEPARATOR)
        val parts2 = v2.split(VERSION_SEPARATOR)

        for (i in 0 until maxOf(parts1.size, parts2.size)) {
            val p1 = parts1.getOrNull(i)?.toIntOrNull() ?: 0
            val p2 = parts2.getOrNull(i)?.toIntOrNull() ?: 0
            if (p1 != p2) return p1.compareTo(p2)
        }
        return 0
    }

    /**
     * Loads the configured GDSL files and publishes the steps and global variables they declare, replacing
     * those of the previous load (this is also the reload path). GDSL is read from its AST, never run.
     * A file that fails to load or read is logged and skipped; the other files still contribute.
     */
    @Synchronized
    fun loadGdslMetadata(): GdslLoadResults {
        val results = gdslLoader.loadAllGdslFiles(configuration.gdslPaths)

        results.failed.forEach { result ->
            logger.warn { "Failed to load Jenkins GDSL: ${result.path} - ${result.error}" }
        }

        if (!configuration.gdslExecutionEnabled) {
            if (results.successful.isNotEmpty()) {
                logger.warn {
                    "GDSL execution disabled; loaded ${results.successful.size} files but skipping execution. " +
                        "Enable with jenkins.gdslExecution.enabled=true to allow script execution."
                }
            }

            gdslSnapshot.set(null)
            return results
        }

        gdslSnapshot.set(GdslSnapshot(readGdsl(results)))
        return results
    }

    /** Contributions of every readable file retain their namespace, context and source identity. */
    private fun readGdsl(results: GdslLoadResults): BundledJenkinsMetadata {
        val steps = mutableMapOf<String, JenkinsStepMetadata>()
        val globals = mutableMapOf<String, GlobalVariableMetadata>()
        var catalogue = TypedCatalogue()
        results.successful.forEachIndexed { fileIndex, result ->
            val content = result.content ?: return@forEachIndexed
            val parsed = gdslExecutor.executeAndCapture(content, result.path)
            if (!parsed.success) {
                logger.warn { "Could not read Jenkins GDSL ${result.path}: ${parsed.error}" }
                return@forEachIndexed
            }
            parsed.warnings.forEach { logger.warn { "Jenkins GDSL ${result.path}: $it" } }
            val metadata = gdslAdapter.convert(
                parsed,
                result.path,
                sourceOrigin = result.path,
                sourceNamespace = java.nio.file.Path.of(result.path).toAbsolutePath().normalize().toUri().toString(),
            )
            steps += metadata.steps
            globals += metadata.globalVariables
            catalogue = catalogue.withLegacyContributions(
                metadata.typedCatalogue.orEmptySymbols().map {
                    it.copy(id = "gdsl:$fileIndex:${it.id}", sourceId = it.sourceId ?: it.id)
                },
            )
            logger.info { "Loaded Jenkins GDSL ${result.path}: ${metadata.steps.size} steps" }
        }
        return BundledJenkinsMetadata(
            steps = steps,
            globalVariables = globals,
            typedCatalogue = catalogue,
        )
    }

    /**
     * Checks if a URI is a Jenkins pipeline file based on configured patterns; patterns containing `/` match the
     * path relative to the innermost workspace folder that contains it.
     */
    fun isJenkinsFile(uri: java.net.URI): Boolean = fileDetector.isJenkinsFile(uri, patternRoots)

    /** Bundled base for this context, loaded on first use and never rebuilt. */
    private val bundledMetadata: MergedJenkinsMetadata by lazy(metadataSources.bundledMetadataLoader)

    /**
     * Result of one classpath scan; [generation] is the request's place in line, taken before it scanned.
     * [view] memoizes the merged view over it for one GDSL snapshot.
     */
    private class ScanSnapshot(val generation: Long, val classpath: List<Path>, val metadata: BundledJenkinsMetadata) {
        val view = SharedValue<MergedSnapshot?>(null)

        /** Key of the plugin stub set this classpath compiles against; eviction keeps it (#1367). */
        val stubKey = SharedValue<String?>(null)
    }

    /**
     * Recent scans by classpath, least recently used first. Immutable: [scanClasspath] replaces the whole
     * cache, so readers never see a partial update.
     */
    private class ScanCache(val byClasspath: Map<List<Path>, ScanSnapshot>) {
        /** [scan] for its classpath unless a newer request's scan is there; the LRU entry beyond the bound goes. */
        fun with(scan: ScanSnapshot): ScanCache {
            val existing = byClasspath[scan.classpath]
            val kept = if (existing != null && existing.generation > scan.generation) existing else scan
            val entries = LinkedHashMap(byClasspath).apply {
                remove(scan.classpath)
                put(scan.classpath, kept)
                while (size > MAX_SCANNED_CLASSPATHS) remove(keys.first())
            }
            return ScanCache(entries)
        }

        /** Marks [classpath] as most recently used. */
        fun touched(classpath: List<Path>): ScanCache {
            val entry = byClasspath[classpath] ?: return this
            if (byClasspath.keys.lastOrNull() == classpath) return this
            val entries = LinkedHashMap(byClasspath).apply {
                remove(classpath)
                put(classpath, entry)
            }
            return ScanCache(entries)
        }
    }

    /** Metadata declared by the configured GDSL files; replaced atomically by [loadGdslMetadata]. */
    private class GdslSnapshot(val metadata: BundledJenkinsMetadata)

    /** Merged view computed for one GDSL snapshot (null = GDSL contributes nothing). */
    private class MergedSnapshot(val gdsl: GdslSnapshot?, val metadata: MergedJenkinsMetadata)

    /** Replaced in [scanClasspath] without the context lock; per classpath, the newest request wins. */
    private val scans = SharedValue(ScanCache(emptyMap()))

    /** Hands out scan request generations, in the order requests start. */
    private val scanRequests = Counter()

    private val gdslSnapshot = SharedValue<GdslSnapshot?>(null)

    /** Memoized view with no scan: bundled metadata and GDSL only. */
    private val unscannedView = SharedValue<MergedSnapshot?>(null)

    /**
     * Combined metadata (bundled + GDSL + the library steps scanned from [classpath]) for a file with that
     * metadata scan key (#1242): its own scanned library steps, never another file's. Null, or a classpath that was
     * never scanned or was evicted, gives the view without scanned steps until the file's next compile scans
     * it again. Reads take no lock and write nothing but memos.
     *
     * Completion and hover call this per request, so each view is memoized: it is rebuilt only when its scan
     * or a GDSL (re)load publishes new metadata. Configuration (plugins, GDSL paths) is fixed per context; a
     * configuration change creates a new context and therefore a new view.
     *
     * HEURISTIC: If plugins.txt exists, filter to only show steps from installed plugins.
     * If no plugins.txt, show all bundled metadata (better UX for users without JCasC).
     */
    fun getAllMetadata(classpath: List<Path>?): MergedJenkinsMetadata =
        viewOf(classpath?.let { scans.value.byClasspath[it] })

    private fun viewOf(scan: ScanSnapshot?): MergedJenkinsMetadata {
        val gdsl = gdslSnapshot.value
        val memo = scan?.view ?: unscannedView
        memo.value?.takeIf { it.gdsl === gdsl }?.let { return it.metadata }

        // Racing callers may compute the same view twice; both results are equal and the
        // expensive bundled load is guarded by its own lazy initializer.
        val view = MergedSnapshot(gdsl, withGdsl(buildMergedMetadata(scan?.metadata), gdsl?.metadata))
        memo.set(view)
        return view.metadata
    }

    private fun buildMergedMetadata(dynamicMetadata: BundledJenkinsMetadata?): MergedJenkinsMetadata {
        val versionedMerged = bundledMetadata

        val finalMetadata = if (dynamicMetadata != null) {
            val scanned = dynamicMetadata.steps.values.map { it.toTypedSymbol() }
            val catalogue = versionedMerged.catalogue.withLegacyContributions(scanned)
            versionedMerged.copy(
                steps = catalogue.projectSteps(
                    SymbolKind.EXECUTABLE_STEP,
                    versionedMerged.steps,
                    versionedMerged.catalogue.symbols.map { it.id }.toSet(),
                    versionedMerged.catalogue,
                ),
                catalogue = catalogue,
            )
        } else {
            versionedMerged
        }

        // Apply plugin filtering ONLY if explicit configuration exists (not just defaults)
        // HEURISTIC: If user hasn't configured plugins.txt or jenkins.plugins, show all bundled
        if (!pluginDiscovery.hasPluginConfiguration()) {
            return finalMetadata
        }

        // Filter metadata to only installed plugins (including defaults if enabled)
        val installedPlugins = pluginDiscovery.getInstalledPluginNames()
        logger.debug { "Filtering metadata to ${installedPlugins.size} installed plugins" }
        // Declarative options were never plugin-filtered; an unattributed (scanned or GDSL) record
        // has no owner to filter by, so it stays available.
        val catalogue = finalMetadata.catalogue.copy(
            symbols = finalMetadata.catalogue.symbols.filter { symbol ->
                val owner = symbol.ownerPlugin
                symbol.kind == SymbolKind.OPTION || owner == null || owner == JENKINS_CORE_PLUGIN || owner == "core" ||
                    owner in installedPlugins
            },
        )
        val previousIds = finalMetadata.catalogue.symbols.map { it.id }.toSet()
        return finalMetadata.copy(
            steps = catalogue.projectSteps(SymbolKind.EXECUTABLE_STEP, finalMetadata.steps, previousIds),
            nestedDescribables = catalogue.projectSteps(
                SymbolKind.NESTED_DESCRIBABLE,
                finalMetadata.nestedDescribables,
                previousIds,
            ),
            catalogue = catalogue,
            globalVariables = catalogue.projectGlobals(finalMetadata.globalVariables, previousIds),
            declarativeOptions = catalogue.projectOptions(SymbolKind.OPTION, "options"),
            directiveEntries = finalMetadata.directiveEntries.keys.associateWith { context ->
                val kind = when (context) {
                    "tools" -> SymbolKind.TOOL
                    "triggers" -> SymbolKind.TRIGGER
                    else -> SymbolKind.DIRECTIVE_ENTRY
                }
                catalogue.projectOptions(kind, context)
            },
        )
    }

    /**
     * Parse and scan classpath for Jenkins metadata.
     *
     * Each classpath's scan is kept (up to [MAX_SCANNED_CLASSPATHS], least recently used evicted), so every
     * Jenkinsfile sees its own library steps through [getAllMetadata] for its classpath (#1242); a known
     * classpath is not rescanned. Every Jenkinsfile compile, completion included, reaches this, so the scan
     * runs without any lock (#1241): a request for another classpath never waits for a scan in progress.
     * Each request takes a generation before it scans; per classpath a scan replaces only an older
     * generation, so the newest request wins whatever order scans finish in, and readers always see exactly
     * one scan.
     *
     * @return this request's own scan result (even when a newer request has been published since), or null
     *   if the scanner failed.
     *
     * The production scanner ([JenkinsClasspathScanner.scan]) never throws: an unreadable jar yields empty
     * metadata, which is published like any other result. Only an injected scanner that throws leaves the
     * previous snapshot in place.
     */
    fun scanClasspath(classpath: List<Path>): BundledJenkinsMetadata? {
        val cached = scans.value.byClasspath[classpath]
        if (cached != null) {
            logger.debug { "Classpath unchanged (${classpath.size} entries), skipping scan" }
            scans.update { it.touched(classpath) }
            return cached.metadata
        }

        val generation = scanRequests.increment()
        val snapshot = classpath.toList()
        val metadata = try {
            logger.info { "Scanning ${classpath.size} classpath entries for Jenkins metadata" }
            metadataSources.classpathScanner(snapshot)
        } catch (e: Exception) {
            logger.error(e) { "Failed to scan classpath" }
            return null
        }
        val scanned = ScanSnapshot(generation, snapshot, metadata)
        scans.update { it.with(scanned) }
        return metadata
    }

    /**
     * Parses library references from Jenkinsfile source.
     */
    fun parseLibraries(source: String): List<LibraryReference> = libraryParser.parseLibraries(source)

    companion object {
        /** Plugin id that bundled metadata uses for Jenkins core contributions. */
        private const val JENKINS_CORE_PLUGIN = "jenkins-core"

        /**
         * Classpaths whose scans are kept, least recently used evicted first. Each entry holds its library
         * steps plus one memoized merged view (about 4 KB over the bundled metadata, measured).
         */
        internal const val MAX_SCANNED_CLASSPATHS = 8

        /**
         * Bundled and enrichment metadata come from immutable classpath resources, so every
         * context in the process shares one deserialized and merged copy.
         */
        internal val sharedBundledMetadata: MergedJenkinsMetadata by lazy { VersionedMetadataLoader().loadMerged() }
    }
}

private fun MutableList<Path>.addProjectDependencies(logger: KLogger, projectDependencies: List<Path>) {
    if (projectDependencies.isEmpty()) return

    addAll(projectDependencies)
    logger.debug { "Added ${projectDependencies.size} project dependencies to Jenkins classpath" }
}

private val VERSION_SEPARATOR = Regex("[.-]")
private val JENKINS_CORE_JAR_PATTERN = Regex("""^jenkins-core-\d+(\.\d+)*\.jar$""")

/**
 * A lone ambient Jenkins core does not establish a compiler dependency closure. It can still contribute
 * bytecode metadata, after the explicitly supplied classpath, without entering the compiler's classpath.
 */
private fun List<Path>.withMetadataCore(logger: KLogger, findLocalJenkinsCore: () -> Path?): List<Path> {
    val existingCore = find { JENKINS_CORE_JAR_PATTERN.matches(it.fileName.toString()) }

    if (existingCore != null) {
        logger.info { "Found existing jenkins-core candidate: $existingCore" }
        return toList()
    }

    logger.info { "No jenkins-core found in explicit classpath" }
    val ambientCore = findLocalJenkinsCore() ?: return toList()
    logger.info { "Using local jenkins-core for metadata scanning only: $ambientCore" }
    return this + listOf(ambientCore)
}

private fun resolveLibrariesToInclude(
    configuration: JenkinsConfiguration,
    libraryResolver: SharedLibraryResolver,
    libraryReferences: List<LibraryReference>,
): List<SharedLibrary> = if (libraryReferences.isEmpty()) {
    configuration.sharedLibraries
} else {
    libraryResolver.resolveAllWithWarnings(libraryReferences).resolved
}

private fun MutableList<Path>.addLibrariesToClasspath(logger: KLogger, librariesToInclude: List<SharedLibrary>) {
    librariesToInclude.forEach { library ->
        val jarPath = Paths.get(library.jar)
        if (Files.exists(jarPath)) {
            add(jarPath)
            logger.debug { "Added Jenkins library jar to classpath: ${library.jar}" }
        } else {
            logger.warn { "Jenkins library jar not found: ${library.jar}" }
        }

        library.sourcesJar?.let { sourcesJar ->
            val sourcesPath = Paths.get(sourcesJar)
            if (Files.exists(sourcesPath)) {
                add(sourcesPath)
                logger.debug { "Added Jenkins library sources to classpath: $sourcesJar" }
            } else {
                logger.debug { "Jenkins library sources jar not found: $sourcesJar" }
            }
        }
    }
}

private fun MutableList<Path>.addSharedLibrarySrcDir(logger: KLogger, workspaceRoot: Path) {
    val srcDir = workspaceRoot.resolve("src")
    if (Files.exists(srcDir) && Files.isDirectory(srcDir)) {
        add(srcDir)
        logger.debug { "Added Jenkins Shared Library 'src' directory to classpath: $srcDir" }
    }
}

private fun MutableList<Path>.addRegisteredPluginJars(logger: KLogger, pluginManager: JenkinsPluginManager) {
    val pluginJars = pluginManager.getRegisteredPluginJars()
    pluginJars.forEach { jar ->
        if (Files.exists(jar) && !contains(jar)) {
            add(jar)
            logger.debug { "Added registered plugin JAR to classpath: $jar" }
        }
    }
}

private fun MutableList<Path>.tryGenerateStubs(
    logger: KLogger,
    stubGenerator: JenkinsStubGenerator,
    stubsDirectory: () -> Path,
    shouldGenerateStubs: (List<Path>) -> Boolean,
    pluginStubs: PluginStubs,
) {
    tryGenerateLibraryAnnotationStub(logger, stubGenerator, stubsDirectory)

    runCatching {
        if (!shouldGenerateStubs(this)) return@runCatching
        val stubsDir = stubsDirectory()
        logger.info { "Publishing Jenkins plugin stubs under $stubsDir" }
        val published = pluginStubs.publish(stubsDir)?.also(::add)
        // Eviction is housekeeping: its failure must not cost this compile the set it just published.
        runCatching { pluginStubs.evict(stubsDir, published) }.onFailure { throwable ->
            if (throwable is Error) throw throwable
            // evict handles IO errors itself, so anything reaching here is a bug.
            logger.warn(throwable) { "Failed to evict Jenkins stub sets under $stubsDir" }
        }
    }.onFailure { throwable ->
        if (throwable is Error) throw throwable
        logger.warn(throwable) { "Failed to generate Jenkins stubs" }
    }
}

/**
 * Always needed: no plugin jar supplies the implicit `@Library` import (see
 * [JenkinsStubGenerator.generateLibraryAnnotation]). It lives in its own `implicit` directory so the
 * plugin stubs stay off the classpath when the real plugins are present. Like the plugin stubs, a
 * stub left by an earlier run keeps serving when rewriting it fails.
 */
private fun MutableList<Path>.tryGenerateLibraryAnnotationStub(
    logger: KLogger,
    stubGenerator: JenkinsStubGenerator,
    stubsDirectory: () -> Path,
) {
    runCatching {
        val implicitStubsDir = stubsDirectory().resolve(IMPLICIT_STUBS_DIR)
        try {
            stubGenerator.generateLibraryAnnotation(implicitStubsDir)
        } catch (e: IOException) {
            if (!JenkinsStubGenerator.hasLibraryAnnotationStub(implicitStubsDir)) throw e
            logger.warn(e) { "Failed to regenerate the Jenkins @Library stub; reusing the previous one" }
        }
        add(implicitStubsDir)
    }.onFailure { throwable ->
        if (throwable is Error) throw throwable
        logger.warn(throwable) { "Failed to generate the Jenkins @Library annotation stub" }
    }
}

/** A Jenkinsfile's compile classpath ([entries]) and the key its scanned metadata is kept under. */
internal class ScopedClasspath(val entries: List<Path>, val scanKey: List<Path>)

/** Publishes a classpath's plugin stub set (returning its directory) and evicts unused sets under a stubs dir. */
private class PluginStubs(val publish: (Path) -> Path?, val evict: (Path, Path?) -> Unit)

private fun TypedCatalogue?.orEmptySymbols(): List<TypedSymbol> = this?.symbols.orEmpty()

/** Subdirectory of the stubs directory holding the content-keyed plugin stub sets (#1367). */
private const val STUB_SETS_DIR = "sets"

/** Subdirectory of the stubs directory holding stubs that are needed even with the real plugins. */
private const val IMPLICIT_STUBS_DIR = "implicit"

/**
 * Keep every raw contribution. Singular projections retain descriptor precedence and defer scoped
 * or ambiguous GDSL names to contextual resolution.
 */
private fun withGdsl(metadata: MergedJenkinsMetadata, gdsl: BundledJenkinsMetadata?): MergedJenkinsMetadata {
    if (gdsl == null) return metadata
    val candidates = gdsl.typedCatalogue.orEmptySymbols()
    if (candidates.isEmpty()) return metadata
    val catalogue = metadata.catalogue.withLegacyContributions(candidates)
    val previousIds = metadata.catalogue.symbols.map { it.id }.toSet()
    val steps = catalogue.projectSteps(SymbolKind.EXECUTABLE_STEP, metadata.steps, previousIds)
    val globals = catalogue.projectGlobals(metadata.globalVariables, previousIds)
    // Legacy completion presents each spelling once, while raw namespaces remain separate.
    val existingNames = metadata.steps.keys + metadata.globalVariables.keys
    return metadata.copy(
        steps = steps.filterKeys { it in metadata.steps || it !in existingNames },
        globalVariables = globals.filterKeys {
            it in metadata.globalVariables || (it !in existingNames && it !in steps)
        },
        catalogue = catalogue,
    )
}
