// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.annotations.SourceAnnotationCapture
import com.github.albertocavalcante.groovyparser.api.AnalysisCompilerPolicy
import com.github.albertocavalcante.groovyparser.ast.NodeRelationshipTracker
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.visitor.RecursiveAstVisitor
import com.github.albertocavalcante.groovyparser.internal.CompilerMessageSource
import com.github.albertocavalcante.groovyparser.internal.DiagnosticDocument
import com.github.albertocavalcante.groovyparser.internal.ParserDiagnosticConverter
import com.github.albertocavalcante.groovyparser.internal.SyntaxSourceContext
import com.github.albertocavalcante.groovyparser.internal.hasClassDeclaration
import com.github.albertocavalcante.groovyparser.internal.sourceDeclaresClass
import com.github.albertocavalcante.nativeapi.ExcludedSource
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.NativeClasspathInputs
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserSeverity
import groovy.lang.GroovyClassLoader
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.control.customizers.ImportCustomizer
import org.codehaus.groovy.control.io.StringReaderSource
import org.codehaus.groovy.control.messages.ExceptionMessage
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

/**
 * Path to the service provider configuration file for AST transformations.
 * This file is located in META-INF/services/ and lists all global AST transformation classes.
 */
internal const val AST_TRANSFORMATION_SERVICE_FILE =
    "META-INF/services/org.codehaus.groovy.transform.ASTTransformation"

private const val LOG_CLASS_INVENTORY_LIMIT = 16
private const val LOG_CLASS_NAME_LIMIT = 80
private const val LOG_URI_LIMIT = 160
private const val SCRIPT_FALLBACK_REASON =
    "a class was compiled as a Script because its superclass could not be resolved"

/**
 * True when the project class path can supply [name]. Only loads it (no initialisation, no script lookup), so no
 * project code runs; used to tell "a transform from a project jar that analysis never runs" from a real typo.
 */
private fun GroovyClassLoader.hasClass(name: String): Boolean = runCatching { loadClass(name, false, true) }.isSuccess

private fun urlPath(url: URL): Path? = if (url.protocol == "file") {
    runCatching { Path.of(url.toURI()).toAbsolutePath().normalize() }.getOrNull()
} else {
    null
}

private fun sourceUrlDeclaresClass(
    url: URL,
    path: Path?,
    className: String,
    openText: String?,
    request: ParseRequest,
): Boolean {
    val text = openText ?: readSourceUrl(url, path) ?: return true
    val sourceName = path?.fileName?.toString() ?: url.path.substringAfterLast('/')
    return sourceDeclaresClass(text, sourceName, className, request.maxNesting, request.checkCancelled)
}

private fun readSourceUrl(url: URL, path: Path?): String? = runCatching {
    if (path != null) {
        Files.readString(path, StandardCharsets.UTF_8)
    } else {
        url.openStream().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }
}.getOrNull()

/**
 * Lightweight, LSP-free parser facade that produces Groovy ASTs and diagnostics.
 */
class GroovyParserFacade internal constructor(
    private val parentClassLoader: ClassLoader,
    private val classLoaderFactory: (ClassLoader) -> SdkFallbackGroovyClassLoader,
    private val transformationScanner: AstTransformationScanner,
    /** Internal test seam for compiler messages with no source owner; absent in production. */
    private val observeCompilation: ((CompilationUnit) -> Unit)?,
) {
    internal constructor(
        parentClassLoader: ClassLoader,
        classLoaderFactory: (ClassLoader) -> SdkFallbackGroovyClassLoader,
        observeCompilation: ((CompilationUnit) -> Unit)?,
    ) : this(parentClassLoader, classLoaderFactory, AstTransformationScanner.shared, observeCompilation)

    internal constructor(
        parentClassLoader: ClassLoader,
        classLoaderFactory: (ClassLoader) -> SdkFallbackGroovyClassLoader,
    ) : this(parentClassLoader, classLoaderFactory, AstTransformationScanner.shared, null)

    @JvmOverloads
    constructor(parentClassLoader: ClassLoader = ClassLoader.getPlatformClassLoader()) :
        this(parentClassLoader, ::SdkFallbackGroovyClassLoader)

    companion object {
        /**
         * Shared transform loader that has access to bundled Groovy via the LSP's classloader.
         * This allows Groovy's built-in transformations to work correctly while project-specific
         * transformations are disabled.
         *
         * This is a singleton to prevent resource leaks - GroovyClassLoader extends URLClassLoader
         * which holds native resources. Since no project classpath is added, reusing this instance
         * is safe and efficient.
         */
        private val transformLoader: GroovyClassLoader by lazy {
            GroovyClassLoader(GroovyParserFacade::class.java.classLoader)
        }
    }

    private val logger = KotlinLogging.logger {}

    /**
     * Parse a Groovy source file.
     *
     * If compilation fails at a phase later than CONVERSION and produces a "Script fallback"
     * (where the class extends groovy.lang.Script due to unresolved superclass), this method
     * automatically retries at CONVERSION phase to preserve the original class structure.
     *
     * Neither the exclusion of failing sources nor the retry is silent: [ParseResult.outcome] records them.
     */
    fun parse(request: ParseRequest): ParseResult = parseWithSourceFilter(request, null)

    /** Restricts source-loader lookup to the authoritative membership when it is known. */
    fun parse(request: ParseRequest, allowedSources: Set<Path>?): ParseResult {
        val allowed = allowedSources?.mapTo(HashSet()) { source ->
            runCatching { source.toRealPath() }.getOrElse { source.toAbsolutePath().normalize() }
        }
        return parseWithSourceFilter(request, allowed?.let { paths -> { path -> path in paths } })
    }

    /** Filters workspace source-loader candidates while retaining dependency resources. */
    fun parseWithSourceFilter(
        request: ParseRequest,
        sourceFilter: ((Path) -> Boolean)?,
        locatorBuffers: Map<URI, String> = emptyMap(),
    ): ParseResult {
        val work = CompilationWorkRecorder()
        // Before anything else, so a too-deep source costs one linear lexer scan and no compile work.
        val bounded = NestingBound.apply(request, locatorBuffers)
        bounded.primary?.let {
            // A short or remembered scan never reaches its own check: a cancelled caller still gets cancellation.
            request.checkCancelled()
            return tooDeeplyNestedResult(request, it).copy(compilationWork = work.snapshot())
        }
        // Structural parses and requests that do not ask for classpath stamps preserve only immutable input paths;
        // source navigation must never mistake these unknown observations for a compiled context.
        val inputs = if (!request.captureClasspathInputs || request.compilePhase < Phases.SEMANTIC_ANALYSIS) {
            NativeClasspathInputs(request.classpath, request.sourceRoots)
        } else {
            NativeClasspathInputs.capture(request.classpath, request.sourceRoots, request.checkCancelled)
        }
        val externalTransforms = lazy(LazyThreadSafetyMode.NONE) {
            transformationScanner.scan(inputs.classpath + inputs.sourceRoots).also { transforms ->
                if (transforms.isNotEmpty()) {
                    logger.info { "Disabled ${transforms.size} AST transformations from project classpath" }
                }
            }
        }
        return parse(
            bounded.request.copy(classpath = inputs.classpath, sourceRoots = inputs.sourceRoots),
            excluded = bounded.excluded,
            inputs = inputs,
            lookup = SourceLookup(
                sourceFilter,
                bounded.locatorBuffers,
                work,
                RetrySourceIndexes(request.content),
                externalTransforms = externalTransforms,
            ),
        ).copy(compilationWork = work.snapshot())
    }

    /** [excluded] accumulates the sources set aside by the recursive recompiles so far. */
    private fun parse(
        request: ParseRequest,
        excluded: List<ExcludedSource>,
        inputs: NativeClasspathInputs,
        lookup: SourceLookup,
    ): ParseResult {
        val locatorBuffers = lookup.buffers
        var compileFailure: CompileFailure? = null
        return ParseResultOwner(
            MissingClassStubs.compile(request, lookup.indexes.snapshotFor(request.content)) { retryRequest, stubs ->
                parseInternal(
                    retryRequest,
                    inputs,
                    stubs,
                    lookup.copy(
                        onCompileFailure = { compileFailure = it },
                        reason = stubs?.retryReason ?: lookup.reason,
                    ),
                )
            },
        ).use { owner ->
            val result = owner.result

            val recompile: Recompile = { retry, left, retryLookup -> parse(retry, left, inputs, retryLookup) }
            retryAfterOverflow(request, owner, excluded, lookup, recompile)?.let { return@use owner.publish(it) }

            // Other sources in the unit (open buffers mid-edit, or a broken file on disk, e.g. one extending
            // a class that is not on the classpath) fail the whole compilation unit. That would cost this
            // file its AST, or its type resolution via the CONVERSION retry below, and show their error
            // here. Classes that merely cannot be resolved never get here: they are stubbed above. Compile
            // again without the sources that failed. A failure that cannot be attributed to
            // a source drops the open buffers (most likely mid-edit) and otherwise falls through.
            if (hasOtherSources(request)) {
                val failing = failingOtherSources(request, result, locatorBuffers)
                val newlyFailing = failing.workspace - request.excludedSources
                if (failing.open.isNotEmpty() || newlyFailing.isNotEmpty()) {
                    logger.debug { "Sources with errors excluded from compiling ${request.uri}: $failing" }
                    val recovered = owner.replaceWith {
                        parse(
                            request.copy(
                                openSources = request.openSources.filterKeys { it !in failing.open },
                                workspaceSources = request.workspaceSources.filterNot { it in newlyFailing },
                                excludedSources = request.excludedSources + newlyFailing,
                            ),
                            excluded + failing.excludedSources,
                            inputs,
                            lookup.copy(
                                buffers = locatorBuffers.filterKeys { it !in failing.open },
                                reason = AttemptReason.EXCLUSION,
                            ),
                        )
                    }
                    return@use owner.publish(recovered)
                }
                if (failing.unattributed && (request.openSources.isNotEmpty() || locatorBuffers.isNotEmpty())) {
                    logger.debug { "Unattributed compile errors for ${request.uri}; compiling without open buffers" }
                    val (retry, dropped) = dropUnattributedBuffers(request, locatorBuffers)
                    val recovered = owner.replaceWith {
                        parse(
                            retry,
                            excluded + dropped,
                            inputs,
                            lookup.copy(buffers = emptyMap(), reason = AttemptReason.EXCLUSION),
                        )
                    }
                    return@use owner.publish(recovered)
                }
            }

            val finalResult = retryAtEarlierPhaseIfNeeded(request, owner, inputs, lookup, compileFailure)
            owner.publish(withSourceEvidence(finalResult, excluded))
        }
    }

    private fun retryAtEarlierPhaseIfNeeded(
        request: ParseRequest,
        owner: ParseResultOwner,
        inputs: NativeClasspathInputs,
        lookup: SourceLookup,
        compileFailure: CompileFailure?,
    ): ParseResult {
        val result = owner.result
        // The same text would overflow again at any phase.
        if (result.outcome.fallback == Fallback.STACK_OVERFLOW) return result
        val fallback = when {
            shouldRetryAtConversion(request, result) -> Fallback.SCRIPT_FALLBACK
            shouldRetryOnCompilationFailure(request, result, compileFailure) -> Fallback.COMPILATION_FAILED
            else -> return result
        }
        logger.debug {
            "Detected $fallback for ${request.uri.toString().take(LOG_URI_LIMIT)}, retrying at CONVERSION phase"
        }

        val reason = firstErrorMessage(result) ?: SCRIPT_FALLBACK_REASON
        val ownExceptions = result.compilationUnit.errorCollector.errors.orEmpty()
            .filterIsInstance<ExceptionMessage>()
            .filter { CompilerMessageSource.locator(it) == request.sourceUnitName }
            .map(ParserDiagnosticConverter::textOf).toSet()
        val retainedDiagnostics = result.diagnostics.filter { it.message in ownExceptions }
        val retried = owner.replaceWith {
            parseInternal(
                request.copy(compilePhase = Phases.CONVERSION),
                inputs,
                lookup = lookup.copy(reason = AttemptReason.CONVERSION),
            )
        }
        return retried.copy(
            diagnostics = (retainedDiagnostics + retried.diagnostics).distinct(),
            outcome = retried.outcome.copy(
                requestedPhase = request.compilePhase,
                achievedPhase = Phases.CONVERSION,
                fallback = fallback,
                fallbackReason = ParseOutcome.truncate(reason),
            ),
        )
    }

    /**
     * Determines if we should retry parsing at CONVERSION phase.
     *
     * This handles the case where Groovy's compiler converts a class to a Script when
     * it cannot resolve the superclass (e.g., `extends spock.lang.Specification` when
     * Spock is not on the classpath).
     */
    private fun shouldRetryAtConversion(request: ParseRequest, result: ParseResult): Boolean {
        // Only retry if we compiled past CONVERSION phase
        if (request.compilePhase <= Phases.CONVERSION) {
            logger.debug {
                "shouldRetryAtConversion: false - already at CONVERSION or earlier (phase=${request.compilePhase})"
            }
            return false
        }

        // NOTE: We do NOT check result.isSuccessful here.
        // Groovy often successfully compiles a broken class as a Script, so we must check the AST structure
        // regardless of compilation status.

        var shouldRetry = true

        // Check for Script fallback pattern: single class extending groovy.lang.Script
        val ast = result.ast
        if (ast == null) {
            logger.debug { "shouldRetryAtConversion: false - AST is null" }
            shouldRetry = false
        }

        val classes = ast?.classes.orEmpty()
        if (shouldRetry && classes.isEmpty()) {
            logger.debug { "shouldRetryAtConversion: false - no classes in AST" }
            shouldRetry = false
        }

        if (shouldRetry) {
            logger.trace {
                val names = classes.take(LOG_CLASS_INVENTORY_LIMIT).joinToString { it.name.take(LOG_CLASS_NAME_LIMIT) }
                val omitted = (classes.size - LOG_CLASS_INVENTORY_LIMIT).coerceAtLeast(0)
                "shouldRetryAtConversion: class inventory: [$names] ($omitted omitted)"
            }
        }

        if (shouldRetry && classes.size != 1) {
            logger.debug { "shouldRetryAtConversion: false - ${classes.size} classes (expected 1)" }
            shouldRetry = false
        }

        if (!shouldRetry) return false

        val cls = classes.firstOrNull()
        val isScript = cls?.superClass?.name == "groovy.lang.Script"
        if (shouldRetry && !isScript) {
            logger.debug {
                "shouldRetryAtConversion: false - not a Script for ${cls?.name?.take(LOG_CLASS_NAME_LIMIT)}"
            }
            shouldRetry = false
        }

        // Check if the source code actually contains a class declaration.
        // If it doesn't, this is an intentional script (not a class that got converted to Script).
        if (shouldRetry && !hasClassDeclaration(request.content, request.checkCancelled)) {
            logger.debug { "shouldRetryAtConversion: false - intentional script (no class declaration)" }
            shouldRetry = false
        }

        if (shouldRetry) {
            logger.debug {
                "shouldRetryAtConversion: true - class ${cls?.name?.take(LOG_CLASS_NAME_LIMIT)} was converted to Script"
            }
        }

        return shouldRetry
    }

    private fun shouldRetryOnCompilationFailure(
        request: ParseRequest,
        result: ParseResult,
        failure: CompileFailure?,
    ): Boolean {
        if (request.compilePhase <= Phases.CONVERSION) {
            logger.debug {
                "shouldRetryOnCompilationFailure: false - already at CONVERSION or earlier " +
                    "(phase=${request.compilePhase})"
            }
            return false
        }

        if (failure == null) return false
        val unexpected = result.compilationUnit.errorCollector.errors.orEmpty().any { it is ExceptionMessage }
        val hasError = result.diagnostics.any { it.severity == ParserSeverity.ERROR }
        val explained = result.diagnostics.any { it.code == ParserDiagnosticConverter.PROJECT_TRANSFORM_NOT_RUN }
        return unexpected || (!hasError && !explained) || result.diagnostics.any {
            it.source == "GroovyParser" && it.message.startsWith(COMPILATION_FAILED_MESSAGE_PREFIX)
        }
    }

    private fun createCompilationContext(
        request: ParseRequest,
        config: CompilerConfiguration,
        classLoader: SdkFallbackGroovyClassLoader,
        stubs: MissingClassStubs?,
        locatorBuffers: Map<URI, String>,
    ): Pair<CompilationUnit, SourceUnit> {
        // A separate transform loader keeps transform classes to the server's own, and the unit screens which of
        // them a source may run. transformLoader is a singleton (see companion object) to prevent resource leaks.
        val compilationUnit = AnalysisCompilationUnit(config, classLoader, transformLoader)
        val source = StringReaderSource(request.content, config)
        val sourceUnit = SourceUnit(
            request.sourceUnitName,
            source,
            config,
            classLoader,
            compilationUnit.errorCollector,
        )
        compilationUnit.addSource(sourceUnit).recordOrigin(AstOrigin.REQUESTED)

        addWorkspaceSources(compilationUnit, request, config, classLoader)
        LocatingClassNodeResolver.install(compilationUnit, request, locatorBuffers)
        stubs?.addTo(compilationUnit, config, classLoader)

        // Groovy's compile(phase) restarts from INITIALIZATION on every call, so it cannot be driven phase by
        // phase. Its progress callback runs after each phase instead; throwing from it aborts the compile.
        // CancellationException is not a CompilationFailedException, so it propagates past the catch below.
        // Groovy also reports per-source progress (context is a SourceUnit) from inside a source operation,
        // where it would wrap anything thrown in a GroovyBugError; only the per-phase report is used.
        compilationUnit.progressCallback = CompilationUnit.ProgressCallback { context, _ ->
            if (context is CompilationUnit) request.checkCancelled()
        }
        return compilationUnit to sourceUnit
    }

    private fun parseInternal(
        request: ParseRequest,
        inputs: NativeClasspathInputs,
        stubs: MissingClassStubs? = null,
        lookup: SourceLookup,
    ): ParseResult {
        // Before any work: building the configuration below opens every classpath jar.
        request.checkCancelled()
        val annotationCapture = SourceAnnotationCapture(request)
        try {
            return parseInternalWithCapture(request, inputs, stubs, annotationCapture, lookup)
        } finally {
            annotationCapture.discard()
        }
    }

    private fun parseInternalWithCapture(
        request: ParseRequest,
        inputs: NativeClasspathInputs,
        stubs: MissingClassStubs?,
        annotationCapture: SourceAnnotationCapture,
        lookup: SourceLookup,
    ): ParseResult {
        val config = createCompilerConfiguration(annotationCapture, request, lookup)

        val classLoader = createClassLoader(request, lookup)

        return classLoader.closeOnFailure {
            val (compilationUnit, sourceUnit) = createCompilationContext(
                request,
                config,
                classLoader,
                stubs,
                lookup.buffers,
            )

            val failure = lookup.work.measureAttempt(lookup.reason) { compileCatching(compilationUnit, request) }
            observeCompilation?.invoke(compilationUnit)
            lookup.onCompileFailure(failure)
            val compilationFailed = failure != null

            val tokenIndex = lookup.indexes.tokensFor(request.content)

            // A compile abandoned by a stack overflow leaves the unit half built: its AST is not offered.
            val ast = if (failure?.stackOverflow == true) null else extractAst(compilationUnit, request.sourceUnitName)
            val diagnostics =
                ParserDiagnosticConverter.convert(
                    compilationUnit.errorCollector,
                    request.locatorCandidates,
                    SyntaxSourceContext(
                        lookup.indexes.snapshotFor(request.content),
                        tokenIndex,
                        setOf(request.sourceUnitName),
                    ),
                    document = DiagnosticDocument(request.content, request.sourceUnitName),
                ) { name ->
                    classLoader.hasClass(name)
                }.toMutableList()

            // Only this source's uses: the other sources of the unit get their own notices when they are parsed.
            unexpandedCollectorUses(sourceUnit).mapTo(diagnostics, ::projectCollectorNotice)
            refusedTransformUses(sourceUnit).mapTo(diagnostics, ::refusedTransformNotice)
            addFailureDiagnostic(diagnostics, compilationUnit, failure)

            val tracker = NodeRelationshipTracker()
            val astModel = RecursiveAstVisitor(tracker)
            ast?.let { astModel.visitModule(it, request.uri) }

            val symbolTable = SymbolTable()
            symbolTable.buildFromVisitor(astModel)

            logger.debug {
                "Parsed ${request.uri} -> success=${ast != null && diagnostics.none {
                    it.severity == ParserSeverity.ERROR
                }}, diagnostics=${diagnostics.size}"
            }

            ParseResult(
                ast = ast,
                compilationUnit = compilationUnit,
                sourceUnit = sourceUnit,
                diagnostics = diagnostics,
                symbolTable = symbolTable,
                astModel = astModel,
                tokenIndex = tokenIndex,
                outcome = failure.takeIf { it?.stackOverflow == true }?.let { overflowOutcome(request) }
                    ?: ParseOutcome(requestedPhase = request.compilePhase),
                sourceAnnotations = annotationCapture.finish(ast, compilationFailed),
                classpathInputs = inputs.withCompilerSdk(classLoader.compilerSdk),
            )
        }
    }

    /**
     * The compile's class loader. SdkFallbackGroovyClassLoader prevents discovery of project AST
     * transformations, which would cause NoClassDefFoundError due to classloader isolation (it returns
     * empty results for META-INF/services/...ASTTransformation). Sources excluded for failing the
     * compile are hidden from its source lookup, so they are not loaded back from a source root.
     */
    private fun createClassLoader(request: ParseRequest, lookup: SourceLookup): SdkFallbackGroovyClassLoader {
        val sourceFilter = lookup.filter
        val buffers = lookup.shadowedSources(request)
        val classLoader = classLoaderFactory(parentClassLoader)
        return classLoader.closeOnFailure {
            request.classpath.forEach { classLoader.addClasspath(it.toString()) }
            request.sourceRoots.forEach { classLoader.addClasspath(it.toString()) }
            if (request.compilePhase >= Phases.SEMANTIC_ANALYSIS) classLoader.selectSdkFallback()
            if (lookup.isolated) {
                classLoader.resourceLoader = groovy.lang.GroovyResourceLoader { null }
            } else {
                val excluded = request.excludedSources.mapTo(HashSet(), ::sourceIdentity)
                val bufferPaths = buffers.mapNotNullTo(HashSet()) { uri ->
                    runCatching { sourceIdentity(Path.of(uri)) }.getOrNull()
                }
                val openBuffers = (lookup.buffers + request.openSources + (request.uri to request.content)).entries
                    .mapNotNull { (uri, text) -> runCatching { sourceIdentity(Path.of(uri)) to text }.getOrNull() }
                    .toMap()
                val roots = request.sourceRoots.map(::sourceIdentity)
                val sources = classLoader.resourceLoader
                val declaredCache = ConcurrentHashMap<Pair<String, String>, Boolean>()
                classLoader.resourceLoader = groovy.lang.GroovyResourceLoader { name ->
                    sources.loadGroovySource(name)?.takeIf { url ->
                        val path = urlPath(url)
                        val canonical = path?.let(::sourceIdentity)
                        val accepted = canonical == null || sourceFilter == null ||
                            roots.none(canonical::startsWith) || sourceFilter(canonical)
                        canonical !in excluded && canonical !in bufferPaths && accepted &&
                            declaredCache.computeIfAbsent(url.toExternalForm() to name) {
                                sourceUrlDeclaresClass(url, path, name, openBuffers[canonical], request)
                            }
                    }
                }
            }
            classLoader
        }
    }

    /**
     * Creates a compiler configuration with global AST transformations disabled.
     *
     * This prevents NoClassDefFoundError when the project classpath contains AST transformation
     * classes that conflict with the LSP's bundled Groovy version. For LSP purposes, we only
     * need AST structure for navigation/completion - not transformation execution.
     */
    private fun createCompilerConfiguration(
        annotationCapture: SourceAnnotationCapture,
        request: ParseRequest,
        lookup: SourceLookup,
    ): CompilerConfiguration = CompilerConfiguration().apply {
        targetDirectory = null
        debug = true
        optimizationOptions = mapOf(
            CompilerConfiguration.GROOVYDOC to true,
        )
        sourceEncoding = "UTF-8"

        // AST transformations do not run at CONVERSION; reuse one scan across retries at later phases.
        val externalTransforms = if (request.compilePhase <= Phases.CONVERSION) {
            emptySet()
        } else {
            lookup.externalTransforms.value
        }
        // Policy first (it sets the always-disabled globals and strips code-executing annotations),
        // then widen the disabled set with transforms found on the project classpath.
        addCompilationCustomizers(annotationCapture)
        if (request.defaultStarImports.isNotEmpty() || request.defaultImports.isNotEmpty()) {
            addCompilationCustomizers(
                ImportCustomizer().apply {
                    request.defaultStarImports.forEach { addStarImports(it) }
                    request.defaultImports.forEach { addImports(it) }
                },
            )
        }
        AnalysisCompilerPolicy.apply(this)
        pluginFactory = AnalysisParserPluginFactory(lookup.work)
        disabledGlobalASTTransformations = externalTransforms + disabledGlobalASTTransformations
    }

    private fun addWorkspaceSources(
        compilationUnit: CompilationUnit,
        request: ParseRequest,
        config: CompilerConfiguration,
        classLoader: GroovyClassLoader,
    ) {
        // In MINIMAL mode, skip workspace sources for fast, isolated parsing (Issue #743)
        if (request.parseMode == ParseMode.MINIMAL) {
            logger.trace { "Skipping workspace sources in MINIMAL mode for ${request.uri}" }
            return
        }

        // Unsaved buffers replace their on-disk copies; adding both would declare each class twice.
        // Compared as paths: editors percent-encode URIs differently from Path.toUri().
        val self = fileKey(request.uri)
        val openSources = request.openSources.filterKeys { uri ->
            fileKey(uri) != self && (uri.path ?: "").endsWith(".groovy", ignoreCase = true)
        }
        val openKeys = openSources.keys.mapTo(HashSet()) { fileKey(it) }
        openSources.forEach { (uri, text) ->
            runCatching {
                logger.trace { "Adding open source: $uri" }
                val name = uri.path ?: uri.toString()
                compilationUnit.addSource(
                    SourceUnit(
                        name,
                        StringReaderSource(text, config),
                        config,
                        classLoader,
                        compilationUnit.errorCollector,
                    ),
                ).recordOrigin(AstOrigin.OPEN)
            }.onFailure { throwable ->
                logger.trace { "Failed adding open source $uri: ${throwable.message}" }
            }
        }

        request.workspaceSources
            .filter { path ->
                val key = fileKey(path.toUri())
                key != self &&
                    key !in openKeys &&
                    path.extension.equals("groovy", ignoreCase = true) &&
                    path.isRegularFile()
            }
            .forEach { path ->
                runCatching {
                    logger.trace { "Adding workspace source: $path" }
                    compilationUnit.addSource(path.toFile()).recordOrigin(AstOrigin.WORKSPACE)
                }.onFailure { throwable ->
                    logger.trace { "Failed adding workspace source $path: ${throwable.message}" }
                }
            }
    }
}

internal data class SourceLookup(
    val filter: ((Path) -> Boolean)?,
    val buffers: Map<URI, String>,
    val work: CompilationWorkRecorder,
    val indexes: RetrySourceIndexes,
    val reason: AttemptReason = AttemptReason.INITIAL,
    val onCompileFailure: (CompileFailure?) -> Unit = {},
    /** No Groovy source is looked up by class name: the compile holds only the sources added to the unit. */
    val isolated: Boolean = false,
    val externalTransforms: Lazy<Set<String>> = lazyOf(emptySet()),
) {
    // In MINIMAL mode open sources are added on demand. Hide their disk copies from Groovy's
    // earlier source-root lookup so the locator can supply the current buffer.
    fun shadowedSources(request: ParseRequest): Set<URI> =
        if (request.parseMode == ParseMode.MINIMAL) buffers.keys + request.openSources.keys else buffers.keys
}

/** A parse result takes normal ownership; cancellation/failure before publication must release its loader. */
@Suppress("TooGenericExceptionCaught") // Cleanup preserves the exact original cancellation, Error or ordinary failure.
private inline fun <T> GroovyClassLoader.closeOnFailure(operation: () -> T): T = try {
    operation()
} catch (failure: Throwable) {
    try {
        close()
    } catch (cleanup: Throwable) {
        if (cleanup !== failure) failure.addSuppressed(cleanup)
    }
    throw failure
}
