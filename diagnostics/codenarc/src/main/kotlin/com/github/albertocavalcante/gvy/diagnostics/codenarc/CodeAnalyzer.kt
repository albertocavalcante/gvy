// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import io.github.oshai.kotlinlogging.KotlinLogging
import org.codenarc.plugin.FileViolations
import org.codenarc.plugin.disablerules.DisableRulesInCommentsPlugin
import org.codenarc.results.FileResults
import org.codenarc.results.Results
import org.codenarc.ruleset.ListRuleSet
import org.codenarc.ruleset.PropertiesFileRuleSetConfigurer
import org.codenarc.ruleset.RuleSet
import org.codenarc.ruleset.RuleSetUtil
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.system.measureTimeMillis

/**
 * Interface for executing CodeNarc analysis on Groovy source files.
 * This provides a clean abstraction over the CodeNarc execution engine.
 */
interface CodeAnalyzer {
    /**
     * Analyzes the given source code with the specified ruleset.
     *
     * @param sourceCode The Groovy source code to analyze
     * @param fileName The name of the file being analyzed (for reporting)
     * @param rulesetContent The CodeNarc ruleset content (Groovy DSL)
     * @param propertiesFile Optional path to CodeNarc properties file
     * @return The analysis results
     */
    fun analyze(sourceCode: String, fileName: String, rulesetContent: String, propertiesFile: String? = null): Results
}

/**
 * Default implementation of CodeAnalyzer using cached CodeNarc [RuleSet] instances and in-memory source analysis.
 */
@Suppress("TooGenericExceptionCaught") // CodeNarc interop layer handles all analysis errors
class DefaultCodeAnalyzer private constructor(
    private val rulesetLeaseProvider: (String) -> RulesetLease,
    private val rulesetFilePathProvider: (String) -> Path,
    private val ruleSetCache: CompiledRuleSetCache,
    private val onRuleSetBuild: () -> Unit = {},
) : ReportingCodeAnalyzer {

    constructor() : this(
        rulesetLeaseProvider = { rulesetFileCache.acquire(it) },
        rulesetFilePathProvider = { rulesetFileCache.getOrCreate(it) },
        ruleSetCache = defaultRuleSetCache,
    )

    internal constructor(rulesetFilePathProvider: (String) -> Path) : this(
        rulesetLeaseProvider = { RulesetLease(rulesetFilePathProvider(it)) },
        rulesetFilePathProvider = rulesetFilePathProvider,
        ruleSetCache = CompiledRuleSetCache(),
    )

    internal constructor(ruleSetCache: CompiledRuleSetCache, onRuleSetBuild: () -> Unit = {}) : this(
        rulesetLeaseProvider = { rulesetFileCache.acquire(it) },
        rulesetFilePathProvider = { rulesetFileCache.getOrCreate(it) },
        ruleSetCache = ruleSetCache,
        onRuleSetBuild = onRuleSetBuild,
    )

    companion object {
        private val logger = KotlinLogging.logger {}

        /**
         * The process-private CodeNarc temp tree, readable by this user only, deleted at shutdown. It also holds the
         * Jenkins Pipeline annotation classes ([JenkinsPipelineAnnotations.directory]).
         */
        internal val baseTempDir: Path = Files.createTempDirectory("codenarc-lsp-")
            .also { registerTreeCleanup(it) }

        private val rulesetCacheDir: Path = Files.createDirectory(baseTempDir.resolve("rulesets"))

        private val rulesetFileCache = RulesetFileCache(cacheDir = rulesetCacheDir)

        private val defaultRuleSetCache = CompiledRuleSetCache()

        private val commentDisablePlugin = DisableRulesInCommentsPlugin()

        private const val DEFAULT_SOURCE_FILE_NAME = "script.groovy"
        private const val SANITIZED_PROPERTIES_FILE_NAME = ".codenarc-sanitized.properties"
    }

    override fun analyze(
        sourceCode: String,
        fileName: String,
        rulesetContent: String,
        propertiesFile: String?,
    ): Results = analyzeWithReport(sourceCode, fileName, rulesetContent, propertiesFile).results

    override fun analyzeWithReport(
        sourceCode: String,
        fileName: String,
        rulesetContent: String,
        propertiesFile: String?,
        compileProfile: AnalysisCompileProfile,
    ): AnalysisOutcome {
        logger.debug { "Starting CodeNarc analysis for file: $fileName" }

        return try {
            // Only a sanitized copy reaches CodeNarc (regular, non-symlink, bounded size).
            val sanitizedProperties = propertiesFile?.let { path ->
                PropertiesSanitizer.sanitize(Paths.get(path))?.content
            }.orEmpty()
            val ruleSet = ruleSetCache.getOrLoad(rulesetContent, sanitizedProperties) {
                loadRuleSet(rulesetContent, sanitizedProperties)
            }
            val safeFileName = resolveSafeFileName(fileName)
            executeAnalyzer(sourceCode, safeFileName, ruleSet, compileProfile)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.error(e) { "Failed to execute CodeNarc analysis for $fileName" }
            throw CodeAnalysisException("CodeNarc analysis failed for $fileName", e)
        }
    }

    private fun loadRuleSet(rulesetContent: String, sanitizedProperties: String): RuleSet {
        onRuleSetBuild()
        CompiledRuleSetCache.ensureRuleRegistryInitialized()
        var configDir: Path? = null
        val ensureConfigDir: () -> Path = {
            configDir ?: Files.createTempDirectory(baseTempDir, "config-").also { configDir = it }
        }
        return try {
            val loaded = resolveRulesetLease(ensureConfigDir, rulesetContent).use { rulesetLease ->
                RuleSetUtil.loadRuleSetFile(rulesetLease.path.toUri().toString())
            }
            val ruleSet = ListRuleSet(loaded.rules)
            if (sanitizedProperties.isNotEmpty()) {
                val target = ensureConfigDir().resolve(SANITIZED_PROPERTIES_FILE_NAME)
                Files.write(target, sanitizedProperties.toByteArray(StandardCharsets.UTF_8))
                PropertiesFileRuleSetConfigurer().configure(ruleSet, target.toUri().toString())
            }
            ruleSet
        } finally {
            try {
                configDir?.toFile()?.deleteRecursively()
            } catch (e: Exception) {
                logger.debug { "Temp config cleanup failed for $configDir: ${e.message}" }
            }
        }
    }

    private fun executeAnalyzer(
        sourceCode: String,
        safeFileName: String,
        ruleSet: RuleSet,
        compileProfile: AnalysisCompileProfile,
    ): AnalysisOutcome {
        val fileAnalyzer = SingleFileSourceAnalyzer(baseTempDir, safeFileName, compileProfile, sourceCode)
        val results: Results
        val executionTimeMs = measureTimeMillis {
            results = fileAnalyzer.analyze(ruleSet)
            applyCommentDisablePlugin(results)
        }

        logger.debug {
            "CodeNarc analysis completed for $safeFileName: ${results.getTotalNumberOfFiles(true)} files, " +
                "${results.getNumberOfViolationsWithPriority(1, true)} p1 violations, " +
                "execute=${executionTimeMs}ms"
        }

        return AnalysisOutcome(results, fileAnalyzer.skippedRules)
    }

    private fun applyCommentDisablePlugin(results: Results) {
        if (results is FileResults) {
            commentDisablePlugin.processViolationsForFile(FileViolations(results))
        }
        results.children.filterIsInstance<Results>().forEach(::applyCommentDisablePlugin)
    }

    internal fun resolveSafeFileName(fileName: String): String = try {
        val candidate = Paths.get(fileName).fileName?.toString()
        if (candidate.isNullOrBlank() || candidate == "." || candidate == "..") {
            DEFAULT_SOURCE_FILE_NAME
        } else {
            candidate
        }
    } catch (_: InvalidPathException) {
        DEFAULT_SOURCE_FILE_NAME
    }

    internal fun resolveRulesetFile(analysisDir: Path, rulesetContent: String): Path = try {
        rulesetFilePathProvider(rulesetContent)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        writeFallbackRuleset(analysisDir, rulesetContent, e)
    }

    private fun resolveRulesetLease(configDir: () -> Path, rulesetContent: String): RulesetLease = try {
        rulesetLeaseProvider(rulesetContent)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        RulesetLease(writeFallbackRuleset(configDir(), rulesetContent, e))
    }

    private fun writeFallbackRuleset(analysisDir: Path, rulesetContent: String, cause: Exception): Path {
        // NOTE: Ruleset caching is a performance optimization; failing to cache must not break analysis.
        //       In this fallback path we create a temporary per-load ruleset file inside analysisDir,
        //       which is deleted along with analysisDir in the finally block after ruleset loading completes.
        logger.warn(cause) { "Failed to cache CodeNarc ruleset file; falling back to per-load ruleset" }
        return analysisDir.resolve("ruleset.${rulesetExtension(rulesetContent)}").also { tmpRuleset ->
            Files.write(tmpRuleset, rulesetContent.toByteArray(StandardCharsets.UTF_8))
        }
    }
}

internal class RulesetLease(val path: Path, private val onClose: () -> Unit = {}) : AutoCloseable {
    private var closed = false

    override fun close() {
        val shouldClose = synchronized(this) {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (shouldClose) {
            onClose()
        }
    }
}

internal class RulesetFileCache(private val cacheDir: Path, private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive: $maxEntries" }
    }

    private val lock = Any()
    private val cachedFilesByHash = LinkedHashMap<String, Path>(maxEntries, LRU_LOAD_FACTOR, true)
    private val activeLeases = HashMap<Path, Int>()
    private val pendingDeletion = HashSet<Path>()

    companion object {
        internal const val DEFAULT_MAX_ENTRIES = 64
        private const val LRU_LOAD_FACTOR = 0.75f
    }

    fun getOrCreate(rulesetContent: String): Path = acquire(rulesetContent).use { it.path }

    /**
     * Returns a leased path to the cached ruleset file. While the lease is open, LRU eviction defers deleting the
     * underlying file until the last active lease is closed so concurrent analyses never see a missing file.
     */
    @Suppress("TooGenericExceptionCaught")
    fun acquire(rulesetContent: String): RulesetLease {
        // NOTE: This cache trades a bounded amount of disk space for faster repeated analysis
        // by avoiding rewriting identical ruleset content for every CodeNarc run.
        val hash = CompiledRuleSetCache.sha256Hex(rulesetContent)
        val targetPath = cacheDir.resolve("$hash.${rulesetExtension(rulesetContent)}")
        val hit = synchronized(lock) {
            val cached = cachedFilesByHash[hash]
            if (cached != null && Files.exists(cached)) {
                pendingDeletion.remove(cached)
                activeLeases[cached] = (activeLeases[cached] ?: 0) + 1
                cached
            } else {
                // Pin targetPath before writing so no concurrent release can unlink it; keep any existing
                // pendingDeletion marker intact until the write succeeds and re-enters cachedFilesByHash.
                activeLeases[targetPath] = (activeLeases[targetPath] ?: 0) + 1
                null
            }
        }
        if (hit != null) {
            return RulesetLease(hit) { release(hit) }
        }
        try {
            writeRulesetFile(hash, targetPath, rulesetContent)
        } catch (t: Throwable) {
            release(targetPath)
            throw t
        }
        synchronized(lock) {
            pendingDeletion.remove(targetPath)
            cachedFilesByHash[hash] = targetPath
            evictOverflowLocked(keepHash = hash)
        }
        return RulesetLease(targetPath) { release(targetPath) }
    }

    private fun writeRulesetFile(hash: String, cachedRulesetPath: Path, rulesetContent: String) {
        if (Files.exists(cachedRulesetPath)) return
        val tmpPath = cacheDir.resolve("$hash.${UUID.randomUUID()}.tmp")
        Files.write(tmpPath, rulesetContent.toByteArray(StandardCharsets.UTF_8))
        try {
            Files.move(tmpPath, cachedRulesetPath, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: FileAlreadyExistsException) {
            // Another writer (or a previous run) created the cached file after our existence check.
            // The cache file content is keyed by hash, so it's safe to reuse the existing file.
        } catch (_: AtomicMoveNotSupportedException) {
            // NOTE: Some filesystems don't support ATOMIC_MOVE; fall back to a best-effort move.
            // TODO: Use a filesystem capability check (or single-writer lock) to avoid relying on exceptions.
            try {
                Files.move(tmpPath, cachedRulesetPath)
            } catch (_: FileAlreadyExistsException) {
                // Another writer created the cached file between our check and the fallback move.
            }
        } finally {
            deleteQuietly(tmpPath)
        }
    }

    private fun evictOverflowLocked(keepHash: String) {
        val iterator = cachedFilesByHash.entries.iterator()
        while (cachedFilesByHash.size > maxEntries && iterator.hasNext()) {
            val eldest = iterator.next()
            if (eldest.key == keepHash) continue
            iterator.remove()
            val evictedPath = eldest.value
            if ((activeLeases[evictedPath] ?: 0) > 0) {
                pendingDeletion.add(evictedPath)
            } else {
                deleteQuietly(evictedPath)
            }
        }
    }

    private fun release(path: Path) {
        synchronized(lock) {
            val remaining = (activeLeases[path] ?: 0) - 1
            if (remaining > 0) {
                activeLeases[path] = remaining
            } else {
                activeLeases.remove(path)
                if (pendingDeletion.remove(path)) {
                    deleteQuietly(path)
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (_: Exception) {
            // Best-effort cleanup; don't mask analysis or move failures.
        }
    }
}

/**
 * Exception thrown when CodeNarc analysis fails.
 */
class CodeAnalysisException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Generated workspace rulesets are XML; CodeNarc picks its loader (XML or Groovy DSL) from the file extension. */
internal fun rulesetExtension(rulesetContent: String): String =
    if (rulesetContent.trimStart().startsWith("<?xml")) "xml" else "groovy"
