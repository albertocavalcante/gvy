// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import groovy.lang.Closure
import groovy.lang.ExpandoMetaClass
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codenarc.CodeNarcRunner
import org.codenarc.results.Results
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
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
 * Default implementation of CodeAnalyzer using CodeNarc's runner.
 */
@Suppress("TooGenericExceptionCaught") // CodeNarc interop layer handles all analysis errors
class DefaultCodeAnalyzer internal constructor(private val rulesetFilePathProvider: (String) -> Path) :
    ReportingCodeAnalyzer {

    constructor() : this({ rulesetFileCache.getOrCreate(it) })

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

        private const val DEFAULT_SOURCE_FILE_NAME = "script.groovy"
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

        // Create a unique temp directory for this analysis to avoid collisions and allow using the real filename.
        // Isolate the source file (`src/`) from ruleset/properties config (`config/`) so a file named
        // `ruleset.groovy`, `ruleset.xml`, or `.codenarc-sanitized.properties` cannot collide with CodeNarc config.
        val analysisId = UUID.randomUUID().toString()
        val runDir = Files.createDirectory(baseTempDir.resolve(analysisId))

        return try {
            val analysisDir = Files.createDirectory(runDir.resolve("src"))
            val configDir = Files.createDirectory(runDir.resolve("config"))
            val safeFileName = resolveSafeFileName(fileName)
            val tempSourceFile = analysisDir.resolve(safeFileName)
            val rulesetFile = resolveRulesetFile(configDir, rulesetContent)
            // Efficient write with NIO - direct UTF-8 bytes
            Files.write(tempSourceFile, sourceCode.toByteArray(StandardCharsets.UTF_8))

            // Only a sanitized copy reaches CodeNarc, addressed by URI: a bare path is a classpath resource.
            val propertiesUri = propertiesFile?.let { sanitizedPropertiesUri(configDir, it) }

            val fileAnalyzer = SingleFileSourceAnalyzer(analysisDir, safeFileName, compileProfile)
            val runner = CodeNarcRunner().apply {
                routeSummaryToStderr()
                sourceAnalyzer = fileAnalyzer

                // Set the ruleset file
                ruleSetFiles = rulesetFile.toUri().toString()

                propertiesUri?.let { propertiesFilename = it }
            }

            // Execute analysis on the source code
            val results: Results
            val executionTimeMs = measureTimeMillis {
                results = runner.execute()
            }

            logger.debug {
                "CodeNarc analysis completed for $fileName: ${results.getTotalNumberOfFiles(true)} files, " +
                    "${results.getNumberOfViolationsWithPriority(1, true)} p1 violations, " +
                    "execute=${executionTimeMs}ms"
            }

            AnalysisOutcome(results, fileAnalyzer.skippedRules)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.error(e) { "Failed to execute CodeNarc analysis for $fileName" }
            throw CodeAnalysisException("CodeNarc analysis failed for $fileName", e)
        } finally {
            // Synchronous cleanup to prevent resource leaks
            try {
                runDir.toFile().deleteRecursively()
            } catch (e: Exception) {
                logger.debug { "Temp file cleanup failed for $fileName: ${e.message}" }
            }
        }
    }

    internal fun sanitizedPropertiesUri(analysisDir: Path, propertiesFile: String): String? {
        val sanitized = PropertiesSanitizer.sanitize(Paths.get(propertiesFile)) ?: return null
        val target = analysisDir.resolve(".codenarc-sanitized.properties")
        Files.write(target, sanitized.content.toByteArray(StandardCharsets.UTF_8))
        return target.toUri().toString()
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
        // NOTE: Ruleset caching is a performance optimization; failing to cache must not break analysis.
        //       In this fallback path we create a temporary per-analysis ruleset file inside analysisDir,
        //       which is deleted along with analysisDir in the finally block after analysis completes.
        // TODO: Remove file-based ruleset loading entirely by configuring CodeNarc in-memory (if supported).
        logger.warn(e) { "Failed to cache CodeNarc ruleset file; falling back to per-analysis ruleset" }
        analysisDir.resolve("ruleset.${rulesetExtension(rulesetContent)}").also { tmpRuleset ->
            Files.write(tmpRuleset, rulesetContent.toByteArray(StandardCharsets.UTF_8))
        }
    }
}

private fun CodeNarcRunner.routeSummaryToStderr() {
    // TODO(#1543): Replace the embedding adapter when CodeNarc provides a supported summary-output API.
    //   See: https://github.com/albertocavalcante/gvy/issues/1543
    // CodeNarc's Groovy execute() dynamically calls println. Customize only this instance, preserving
    // process streams and other runners. Subclassing breaks its private-method calls inside closures.
    val runnerMetaClass = ExpandoMetaClass(CodeNarcRunner::class.java, false, true)
    runnerMetaClass.registerInstanceMethod(
        "println",
        object : Closure<Unit>(this) {
            fun doCall(message: Any?) {
                System.err.println(message)
            }
        },
    )
    runnerMetaClass.initialize()
    metaClass = runnerMetaClass
}

internal class RulesetFileCache(private val cacheDir: Path) {
    private val cachedFilesByHash = ConcurrentHashMap<String, Path>()

    companion object {
        // NOTE: MessageDigest.getInstance("SHA-256") is relatively expensive; reuse per-thread instances.
        // TODO: Measure impact under realistic concurrency before adding more complex pooling.
        private val sha256Digest = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
        private val hexFormat = HexFormat.of()
    }

    fun getOrCreate(rulesetContent: String): Path {
        // NOTE: This cache trades a small amount of disk space for significantly faster repeated analysis
        // by avoiding rewriting identical ruleset content for every CodeNarc run.
        // TODO: Replace file-based ruleset loading with a direct in-memory rule set configuration, if supported
        // by CodeNarc, to eliminate temp file IO entirely.
        val hash = sha256Hex(rulesetContent)
        return cachedFilesByHash.computeIfAbsent(hash) {
            val cachedRulesetPath = cacheDir.resolve("$hash.${rulesetExtension(rulesetContent)}")
            if (Files.exists(cachedRulesetPath)) {
                return@computeIfAbsent cachedRulesetPath
            }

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
                try {
                    Files.deleteIfExists(tmpPath)
                } catch (_: Exception) {
                    // Best-effort cleanup; don't mask move failures.
                }
            }

            cachedRulesetPath
        }
    }

    private fun sha256Hex(text: String): String {
        val hashBytes = sha256Digest.get().digest(text.toByteArray(StandardCharsets.UTF_8))
        // NOTE: HexFormat formats with lowercase hex by default.
        //       The hash is an opaque identifier so casing is irrelevant.
        return hexFormat.formatHex(hashBytes)
    }
}

/**
 * Exception thrown when CodeNarc analysis fails.
 */
class CodeAnalysisException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Generated workspace rulesets are XML; CodeNarc picks its loader (XML or Groovy DSL) from the file extension. */
internal fun rulesetExtension(rulesetContent: String): String =
    if (rulesetContent.trimStart().startsWith("<?xml")) "xml" else "groovy"
