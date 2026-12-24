package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.UnusedImportDetector
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.Formatter
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionParams
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * Main provider for code actions (quick fixes) in Groovy files.
 * Supports:
 * - Missing import resolution (unambiguous only)
 * - Formatting actions
 * - Deterministic lint fixes from CodeNarc
 */
class CodeActionProvider(
    private val compilationService: GroovyCompilationService,
    private val documentProvider: DocumentProvider,
    formatter: Formatter,
) {
    private val logger = KotlinLogging.logger {}

    // Reuse action provider instances to reduce object allocation
    private val formattingAction = FormattingAction(formatter)
    private val importAction = ImportAction(compilationService)
    private val verdictMemory = SpockVerdictMemory()

    /** Drops the remembered Spock verdicts of a closed document (#1387). */
    fun forgetDocument(uri: URI) = verdictMemory.forget(uri.toString())

    /**
     * The Groovy and Java files of [packageName] across every workspace source root the compile uses, plus the
     * source's own directory (its file need not sit where its `package` says), on disk or open, as one sorted
     * string; null when a directory cannot be listed. The package comes from the AST, not the directory, so
     * nested source roots cannot misplace it.
     */
    private fun packageFileSet(path: String, packageName: String): String? {
        val directory = runCatching { Path.of(path).parent }.getOrNull()?.let(::real) ?: return null
        val packagePath = packageName.split('.').filter(String::isNotEmpty)
        val roots = compilationService.workspaceManager.getSourceRoots().map(::real)
        val directories = (roots.map { root -> packagePath.fold(root) { dir, part -> dir.resolve(part) } } + directory)
            .map { it.normalize() }
            .distinct()
        val onDisk = directories.map { listSources(it) ?: return null }.flatten()
        val open = documentProvider.getAllUris()
            .mapNotNull { uri -> runCatching { real(Path.of(uri)) }.getOrNull() }
            .filter { it.parent in directories && isSourceFile(it) }
        return (onDisk + open).map(Path::toString).toSortedSet().joinToString(",")
    }

    /** The source files directly in [directory]; empty when it does not exist, null when it cannot be read. */
    private fun listSources(directory: Path): List<Path>? = when {
        !Files.isDirectory(directory) -> emptyList()
        else -> runCatching {
            Files.list(directory).use { entries ->
                entries.filter { Files.isRegularFile(it) && isSourceFile(it) }.map(::real).toList()
            }
        }.getOrNull()
    }

    /** The real path when it exists, else the absolute normalized path, so roots and sources compare alike. */
    private fun real(path: Path): Path =
        runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }

    private fun isSourceFile(path: Path): Boolean =
        path.fileName.toString().let { it.endsWith(".groovy") || it.endsWith(".java") }

    /** A source's current text by normalized path: the open buffer when there is one, else the file. */
    private fun currentSourceText(path: String): String? {
        val file = runCatching { Path.of(path) }.getOrNull() ?: return null
        documentProvider.getSnapshot(file.toUri())?.let { return it.content }
        return runCatching {
            file.takeIf { Files.isRegularFile(it) && Files.size(it) <= MAX_SOURCE_BYTES }?.let(Files::readString)
        }.getOrNull()
    }
    private val lintFixAction = LintFixAction()

    /**
     * Provides code actions for the given context.
     * Only returns deterministic, safe actions; ambiguous or risky fixes are declined.
     */
    suspend fun provideCodeActions(params: CodeActionParams): List<CodeAction> {
        val uri = URI.create(params.textDocument.uri)
        logger.debug { "Providing code actions for ${params.textDocument.uri}" }

        // Get document content
        val snapshot = documentProvider.getSnapshot(uri) ?: run {
            logger.debug { "Document not found in provider: $uri" }
            return emptyList()
        }

        val content = snapshot.content
        val compiled = compilationService.getCompiledSnapshot(uri)
        val removableImports by lazy {
            compiled?.takeIf { it.sourceText == content }?.parseResult?.let { parsed ->
                parsed.ast?.let { UnusedImportDetector.detectUnusedImports(it, parsed.sourceAnnotations) }
                    .orEmpty().mapNotNull { parsed.sourceAnnotations.importRange(it) }
                    .filter { it.start.line == it.end.line }
                    .groupBy { it.start.line }
                    .mapNotNull { (line, ranges) -> ranges.singleOrNull()?.let { line to it } }
                    .toMap()
            }.orEmpty()
        }
        val actions = buildList {
            if (compiled != null && compiled.sourceText == content) {
                addAll(
                    SpockTableAction.createActions(
                        SpockTableRequest(
                            params.textDocument.uri,
                            content,
                            compiled.parseResult.ast,
                            params.range,
                            params.context.only,
                            snapshot.version,
                            isPartial = !compiled.parseResult.isSuccessful,
                            verdicts = verdictMemory.access(
                                params.textDocument.uri,
                                compilationService.workspaceManager.fingerprintFor(uri),
                                compiled.parseResult.outcome,
                                ::currentSourceText,
                                ::packageFileSet,
                            ),
                        ),
                    ),
                )
            }

            // Add formatting action if available
            formattingAction.createFormattingAction(params.textDocument.uri, content)?.let(::add)

            // Add import actions for missing symbols
            addAll(
                importAction.createImportActions(
                    params.textDocument.uri,
                    params.context.diagnostics,
                    content,
                ),
            )

            // Native and CodeNarc unused-import hints share the same held, verified source edit.
            if (params.context.only.isNullOrEmpty() || params.context.only.any {
                    it.isEmpty() || CodeActionKind.QuickFix == it || CodeActionKind.QuickFix.startsWith("$it.")
                }) {
                addAll(params.context.diagnostics.mapNotNull { diagnostic ->
                    if (diagnostic.code?.left !in UNUSED_IMPORT_CODES) return@mapNotNull null
                    val range = removableImports[diagnostic.range.start.line] ?: return@mapNotNull null
                    UnusedImportAction.create(params.textDocument.uri, diagnostic, range, content, snapshot.version)
                })
            }

            // Other lint fixes keep their existing handlers.
            addAll(
                lintFixAction.createLintFixActions(
                    params.textDocument.uri,
                    params.context.diagnostics.filter { diagnostic ->
                        diagnostic.code?.left !in UNUSED_IMPORT_CODES
                    },
                    content,
                ),
            )
        }

        logger.debug { "Returning ${actions.size} code actions for ${params.textDocument.uri}" }
        val current = documentProvider.getSnapshot(uri) === snapshot &&
            (compiled == null || compilationService.isCompiledSnapshotCurrent(uri, compiled))
        return if (current) actions else emptyList()
    }
}

private const val MAX_SOURCE_BYTES = 1_000_000L
private val UNUSED_IMPORT_CODES = setOf("UnusedImport", "unused-import")
