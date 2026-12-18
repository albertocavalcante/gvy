// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.albertocavalcante.gvy.gls.e2e.JsonBridge.toJavaObject
import com.github.albertocavalcante.gvy.gls.e2e.JsonBridge.wrapJavaObject
import com.github.albertocavalcante.gvy.gls.testing.api.DiscoverTestsParams
import com.github.albertocavalcante.gvy.gls.testing.api.GroovyLanguageServerProtocol
import com.github.albertocavalcante.gvy.gls.testing.api.RunTestParams
import com.github.albertocavalcante.gvy.gls.testing.api.TestCommand
import com.github.albertocavalcante.gvy.gls.testing.api.TestSuite
import com.github.albertocavalcante.gvy.gls.testing.client.EditorPositionEncoding
import com.github.albertocavalcante.gvy.gls.testing.client.EditorTextEdits
import com.github.albertocavalcante.gvy.gls.testing.client.ScriptedReply
import com.github.albertocavalcante.gvy.gls.testing.client.WaitResult
import com.github.albertocavalcante.gvy.jenkins.extraction.PluginDownloader
import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.PathNotFoundException
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentSymbolCapabilities
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.name

private val logger = KotlinLogging.logger("StepExecutors")

private const val DEFAULT_REQUEST_TIMEOUT_MS = 30_000L
private const val DEFAULT_SHUTDOWN_TIMEOUT_MS = 60_000L
private const val INITIALIZE_POLL_INTERVAL_MS = 50L

/** The protocol codec's default Gson; SdkResponseProjection keeps its own private one, so none is shared. */
private val protocolGson = MessageJsonHandler(emptyMap()).gson

internal fun resolveJavaBinary(): String {
    // Use JAVA_HOME if set to ensure we use the same JDK that compiled the code.
    // This is critical in CI where the system Java may be a different version.
    val javaHome = System.getenv("JAVA_HOME")
    return if (!javaHome.isNullOrBlank()) {
        val javaBin = Paths.get(javaHome, "bin", "java")
        if (Files.isExecutable(javaBin)) {
            javaBin.toString()
        } else {
            logger.warn { "JAVA_HOME set but $javaBin is not executable, falling back to PATH" }
            "java"
        }
    } else {
        "java"
    }
}

// ============================================================================
// Custom Request Routing
// ============================================================================

/**
 * Sealed class for type-safe routing of custom @JsonRequest methods.
 *
 * The extended client interface supplies result metadata for product custom methods.
 * These legacy routes retain typed discovery and execution DTOs through the
 * [GroovyLanguageServerProtocol] proxy; other extensions use raw JSON results.
 *
 * @see [LSP4J extending the protocol](https://github.com/eclipse-lsp4j/lsp4j#extending-the-protocol)
 */
sealed class CustomRequest<T> {
    abstract val method: String

    /**
     * Invoke this custom request on the typed server proxy.
     *
     * @param server The typed language server proxy
     * @param params Raw parameters from the scenario (will be converted to proper type)
     * @return CompletableFuture with the typed response
     */
    abstract fun invoke(server: GroovyLanguageServerProtocol, params: Any?): CompletableFuture<T>

    /**
     * Custom request: groovy/discoverTests
     */
    data object DiscoverTests : CustomRequest<List<TestSuite>>() {
        override val method = "groovy/discoverTests"

        @Suppress("UNCHECKED_CAST")
        override fun invoke(server: GroovyLanguageServerProtocol, params: Any?): CompletableFuture<List<TestSuite>> {
            val typedParams = params.toDiscoverTestsParams()
            return server.discoverTests(typedParams)
        }
    }

    /**
     * Custom request: groovy/runTest
     */
    data object RunTest : CustomRequest<TestCommand>() {
        override val method = "groovy/runTest"

        @Suppress("UNCHECKED_CAST")
        override fun invoke(server: GroovyLanguageServerProtocol, params: Any?): CompletableFuture<TestCommand> {
            val typedParams = params.toRunTestParams()
            return server.runTest(typedParams)
        }
    }

    companion object {
        /**
         * Look up a CustomRequest by method name.
         *
         * @return The CustomRequest if this is a known custom method, null otherwise
         */
        fun fromMethod(method: String): CustomRequest<*>? = when (method) {
            DiscoverTests.method -> DiscoverTests
            RunTest.method -> RunTest
            else -> null
        }
    }
}

/**
 * Convert raw params Map to [DiscoverTestsParams].
 */
@Suppress("UNCHECKED_CAST")
private fun Any?.toDiscoverTestsParams(): DiscoverTestsParams {
    val map = this as? Map<String, Any?> ?: error("Expected Map for DiscoverTestsParams, got: $this")
    return DiscoverTestsParams(
        workspaceUri = map["workspaceUri"] as? String ?: error("Missing workspaceUri in DiscoverTestsParams"),
    )
}

/**
 * Convert raw params Map to [RunTestParams].
 */
@Suppress("UNCHECKED_CAST")
private fun Any?.toRunTestParams(): RunTestParams {
    val map = this as? Map<String, Any?> ?: error("Expected Map for RunTestParams, got: $this")
    return RunTestParams(
        uri = map["uri"] as? String ?: error("Missing uri in RunTestParams"),
        suite = map["suite"] as? String ?: error("Missing suite in RunTestParams"),
        test = map["test"] as? String,
        debug = map["debug"] as? Boolean ?: false,
    )
}

interface StepExecutor<T : ScenarioStep> {
    fun execute(step: T, context: ScenarioContext, nextStep: ScenarioStep? = null)
}

/** Resolves `{{...}}` placeholders in the client's replies and converts them to the client's Gson-based form. */
internal fun scriptedReplies(replies: Map<String, ClientReply>, context: ScenarioContext): Map<String, ScriptedReply> =
    replies.mapValues { (_, reply) ->
        val error = reply.error
        if (error != null) {
            ScriptedReply.Error(
                code = error.code,
                message = context.interpolateString(error.message),
                // An explicit `data: null` is the same as no data, so the error object carries no `data` member.
                data = error.data?.takeUnless { it is JsonNull }
                    ?.let { context.interpolateNode(it) }?.let(JsonBridge::toGson),
            )
        } else {
            val result = context.interpolateNode(requireNotNull(reply.result))
            ScriptedReply.Result(result?.let(JsonBridge::toGson) ?: com.google.gson.JsonNull.INSTANCE)
        }
    }

class InitializeStepExecutor : StepExecutor<ScenarioStep.Initialize> {
    override fun execute(step: ScenarioStep.Initialize, context: ScenarioContext, nextStep: ScenarioStep?) {
        val interpolatedOptions = step.initializationOptions?.let { context.interpolateNode(it) }
        val client = context.definition.scenario.client
        // Before `initialize`, so no server request can arrive while the scripted replies are being installed.
        client?.let { context.session.client.scriptReplies(scriptedReplies(it.effectiveReplies(), context)) }
        val params = InitializeParams().apply {
            processId = ProcessHandle.current().pid().toInt()
            // Like VS Code, ask for nested document symbols; a client that does not gets a flat list.
            capabilities = ClientCapabilities().apply {
                textDocument = TextDocumentClientCapabilities().apply {
                    documentSymbol = DocumentSymbolCapabilities().apply { hierarchicalDocumentSymbolSupport = true }
                }
            }
            val finalRootUri = step.rootUri ?: context.workspace.rootUri
            workspaceFolders = listOf(WorkspaceFolder(finalRootUri, context.workspace.rootDir.name))
            initializationOptions = interpolatedOptions?.let {
                // Convert to Java Map/Object for LSP4J
                it.toJavaObject()
            }
        }

        val session = context.session
        val process = session.process
        // Declared capabilities travel as raw JSON so unknown and deliberately invalid shapes reach the server
        // unchanged; without them the typed request below is byte-for-byte what the harness always sent.
        // A client profile supplies the capabilities when the scenario names one.
        val declaredCapabilities = step.effectiveCapabilities(client)?.let { context.interpolateNode(it) }
        // The raw request is kept apart so a timeout cancels the pending request, not just its typed view.
        var rawRequest: CompletableFuture<*>? = null
        val future: CompletableFuture<InitializeResult> = if (declaredCapabilities == null) {
            session.server.initialize(params)
        } else {
            session.endpoint.request("initialize", RawJsonRpcParams(withCapabilities(params, declaredCapabilities)))
                .also { rawRequest = it }
                .thenApply(::expectInitializeResult)
        }

        try {
            context.checkActive()
            val result = awaitInitialize(future, process)

            context.state.initializedResult = result
            // Serialize LSP4J result back to JsonElement using Gson bridge
            context.lastResult = JsonBridge.toJsonElement(result)

            interpolatedOptions?.let {
                context.variables["client.initializationOptions"] = it
            }
        } finally {
            if (!future.isDone) future.cancel(true)
            rawRequest?.let { if (!it.isDone) it.cancel(true) }
        }
    }

    /**
     * The typed parameters as the protocol codec writes them, with the `capabilities` member replaced in place.
     *
     * The declared path re-encodes the parameters through the raw route, so the JSON is semantically equal to the
     * typed path but byte-identical only when strings contain no characters Gson escapes (`<`, `>`, `&`, `=`, `'`).
     */
    private fun withCapabilities(params: InitializeParams, capabilities: JsonElement): JsonObject {
        val typed = Json.parseToJsonElement(protocolGson.toJson(params)).jsonObject
        // The typed form always carries `capabilities`, so this replaces it without moving the key.
        return JsonObject(LinkedHashMap(typed).apply { put("capabilities", capabilities) })
    }

    /** The endpoint decodes the `initialize` reply by method; anything else is a harness wiring fault. */
    private fun expectInitializeResult(response: Any?): InitializeResult = response as? InitializeResult
        ?: error("Expected an InitializeResult for initialize but decoded ${response?.javaClass?.name}")

    private fun awaitInitialize(future: CompletableFuture<InitializeResult>, process: Process?): InitializeResult {
        val start = System.nanoTime()
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(DEFAULT_REQUEST_TIMEOUT_MS)
        val pollNanos = TimeUnit.MILLISECONDS.toNanos(INITIALIZE_POLL_INTERVAL_MS)
        while (!future.isDone) {
            check(process == null || process.isAlive) {
                "Language server process exited prematurely with code ${process?.exitValue()} " +
                    "while waiting for initialization"
            }
            val remaining = timeoutNanos - (System.nanoTime() - start)
            if (remaining <= 0) {
                throw TimeoutException("Timed out waiting for initialize response ($DEFAULT_REQUEST_TIMEOUT_MS ms)")
            }
            try {
                return future.get(minOf(remaining, pollNanos), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                // Check process liveness periodically; a completed reply wakes this wait immediately.
            }
        }
        return future.get()
    }
}

class InitializedStepExecutor : StepExecutor<ScenarioStep.Initialized> {
    override fun execute(step: ScenarioStep.Initialized, context: ScenarioContext, nextStep: ScenarioStep?) {
        context.session.server.initialized(InitializedParams())
    }
}

class ShutdownStepExecutor : StepExecutor<ScenarioStep.Shutdown> {
    override fun execute(step: ScenarioStep.Shutdown, context: ScenarioContext, nextStep: ScenarioStep?) {
        val timeout = System.getProperty("groovy.lsp.e2e.shutdownTimeoutMs")
            ?.toLongOrNull() ?: DEFAULT_SHUTDOWN_TIMEOUT_MS

        val start = System.nanoTime()
        context.session.server.shutdown().awaitResponse(timeout, context.checkActive)
        val elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis()
        logger.info { "Shutdown completed in $elapsedMs ms" }
    }
}

class ExitStepExecutor : StepExecutor<ScenarioStep.Exit> {
    override fun execute(step: ScenarioStep.Exit, context: ScenarioContext, nextStep: ScenarioStep?) {
        context.session.exit()
    }
}

/** Closes the server's stdin without a `shutdown` or `exit`, as a client that crashed or was killed would. */
class CloseStdinStepExecutor : StepExecutor<ScenarioStep.CloseStdin> {
    override fun execute(step: ScenarioStep.CloseStdin, context: ScenarioContext, nextStep: ScenarioStep?) {
        context.session.closeServerInput()
    }
}

/** Waits for the server process to exit on its own; the wait is bounded by [ScenarioContext.effectiveTimeoutMs]. */
class AwaitExitStepExecutor : StepExecutor<ScenarioStep.AwaitExit> {
    override fun execute(step: ScenarioStep.AwaitExit, context: ScenarioContext, nextStep: ScenarioStep?) {
        require(step.timeoutMs > 0) { "awaitExit timeoutMs must be positive" }
        val timeout = Duration.ofMillis(context.effectiveTimeoutMs(step.timeoutMs))
        val exitCode = context.session.awaitProcessExit(timeout, step.expectExitCode)
        val result = buildJsonObject { put("exitCode", exitCode) }
        context.lastResult = result
        step.saveAs?.let { context.saveResult(it, result) }
    }
}

/** Writes a file on disk without telling the server, so a scenario can model a change made outside the editor. */
class WriteFileStepExecutor : StepExecutor<ScenarioStep.WriteFile> {
    override fun execute(step: ScenarioStep.WriteFile, context: ScenarioContext, nextStep: ScenarioStep?) {
        val root = context.workspace.diskRoot(step.root)
        val path = context.interpolateString(step.path)
        // Validate the path before touching cursors, so a rejected step leaves no marker behind.
        val target = DiskFiles.resolve(root, path)
        val uri = target.toUri().toString()
        val interpolated = InlineFiles.normalizeLineEndings(context.interpolateString(step.text))
        val text = context.stripCursorMarkers(uri, interpolated)
        DiskFiles.write(root, path, text)
        context.lastResult = buildJsonObject {
            put("uri", uri)
            put("path", target.toString())
        }
    }
}

/** Deletes a file on disk without telling the server. */
class DeleteFileStepExecutor : StepExecutor<ScenarioStep.DeleteFile> {
    override fun execute(step: ScenarioStep.DeleteFile, context: ScenarioContext, nextStep: ScenarioStep?) {
        val root = context.workspace.diskRoot(step.root)
        val target = DiskFiles.delete(root, context.interpolateString(step.path))
        val uri = target.toUri().toString()
        context.forgetCursors(uri)
        context.lastResult = buildJsonObject {
            put("uri", uri)
            put("path", target.toString())
        }
    }
}

class OpenDocumentStepExecutor : StepExecutor<ScenarioStep.OpenDocument> {
    override fun execute(step: ScenarioStep.OpenDocument, context: ScenarioContext, nextStep: ScenarioStep?) {
        val uri = context.resolveUri(step.uri, step.path)
        // Interpolate first so marker positions refer to the text the server receives.
        val text = step.text
            ?.let { context.stripCursorMarkers(uri, context.interpolateString(it)) }
            ?: fileContents(uri)
        val languageId = context.interpolateString(step.languageId)

        val textDocument = TextDocumentItem().apply {
            this.uri = uri
            this.languageId = languageId
            this.version = step.version
            this.text = text
        }

        context.session.server.textDocumentService.didOpen(DidOpenTextDocumentParams(textDocument))
        context.documentVersions.opened(uri, step.version)

        context.lastResult = buildJsonObject {
            put("uri", uri)
            put("languageId", languageId)
            put("version", step.version)
            put("text", text)
        }
    }
}

/** Reads the fixture for an open without explicit buffer text. */
private fun fileContents(uri: String): String = try {
    java.nio.file.Files.readString(java.nio.file.Path.of(java.net.URI.create(uri)))
} catch (failure: java.io.IOException) {
    throw java.io.IOException("Cannot read fixture for '$uri'", failure)
}

class ChangeDocumentStepExecutor : StepExecutor<ScenarioStep.ChangeDocument> {
    override fun execute(step: ScenarioStep.ChangeDocument, context: ScenarioContext, nextStep: ScenarioStep?) {
        val uri = context.resolveUri(step.uri, step.path)

        // If text field is provided and contentChanges is empty, treat as full-document replacement
        val changes: List<TextDocumentContentChangeEvent> =
            if (step.text != null && step.contentChanges.isEmpty()) {
                val interpolatedText = context.stripCursorMarkers(uri, context.interpolateString(step.text))
                // Full document replacement - use simpler constructor (no range = replace all)
                listOf(TextDocumentContentChangeEvent(interpolatedText))
            } else {
                step.contentChanges.map { change ->
                    val text = context.interpolateString(change.text)
                    CursorMarkers.requireNone(text, "changeDocument.contentChanges")
                    val lsp4jRange = change.range?.let {
                        Range(
                            Position(it.start.line, it.start.character),
                            Position(it.end.line, it.end.character),
                        )
                    }
                    @Suppress("DEPRECATION")
                    TextDocumentContentChangeEvent(lsp4jRange, change.rangeLength ?: 0, text)
                }
            }

        val version = context.sendChanges(uri, changes, step.version)

        context.lastResult = buildJsonObject {
            put("uri", uri)
            put("version", version)
            put("changes", JsonBridge.toJsonElement(changes))
        }
    }
}

/** Deliver editor text verbatim. Only authored scenario text may contain placeholders and cursor markers. */
private fun ScenarioContext.sendChanges(
    uri: String,
    changes: List<TextDocumentContentChangeEvent>,
    explicitVersion: Int? = null,
): Int {
    val version = documentVersions.next(uri, explicitVersion)
    val identifier = VersionedTextDocumentIdentifier(uri, version)
    session.server.textDocumentService.didChange(DidChangeTextDocumentParams(identifier, changes))
    return version
}

class SaveDocumentStepExecutor : StepExecutor<ScenarioStep.SaveDocument> {
    override fun execute(step: ScenarioStep.SaveDocument, context: ScenarioContext, nextStep: ScenarioStep?) {
        val uri = context.resolveUri(step.uri, step.path)
        val identifier = TextDocumentIdentifier(uri)
        val params = DidSaveTextDocumentParams(identifier).apply {
            text = step.text?.let { context.interpolateString(it) }?.also {
                CursorMarkers.requireNone(it, "saveDocument.text")
            }
        }
        context.session.server.textDocumentService.didSave(params)
        context.lastResult = JsonBridge.toJsonElement(params)
    }
}

class CloseDocumentStepExecutor : StepExecutor<ScenarioStep.CloseDocument> {
    override fun execute(step: ScenarioStep.CloseDocument, context: ScenarioContext, nextStep: ScenarioStep?) {
        val uri = context.resolveUri(step.uri, step.path)
        val params = DidCloseTextDocumentParams(TextDocumentIdentifier(uri))
        context.session.server.textDocumentService.didClose(params)
        context.documentVersions.closed(uri)
        context.lastResult = JsonBridge.toJsonElement(params)
    }
}

// TODO(#1694): Observe transport I/O failures and retire failed pending requests.
//   See: https://github.com/albertocavalcante/gvy/issues/1694
class SendNotificationStepExecutor : StepExecutor<ScenarioStep.SendNotification> {
    override fun execute(step: ScenarioStep.SendNotification, context: ScenarioContext, nextStep: ScenarioStep?) {
        val paramsNode = context.interpolateNode(step.params)
        context.session.endpoint.notify(step.method, paramsNode?.let(::RawJsonRpcParams))
        context.lastResult = paramsNode ?: JsonNull
    }
}

class SendRequestStepExecutor : StepExecutor<ScenarioStep.SendRequest> {
    override fun execute(step: ScenarioStep.SendRequest, context: ScenarioContext, nextStep: ScenarioStep?) {
        send(step, context)
    }

    /** Retain the typed response for editor operations while preserving the usual JSON assertion view. */
    internal fun send(step: ScenarioStep.SendRequest, context: ScenarioContext): Any? {
        val paramsNode = context.interpolateNode(step.params)
        val timeout = context.effectiveTimeoutMs(step.timeoutMs ?: DEFAULT_REQUEST_TIMEOUT_MS)

        logger.info { "Sending request '${step.method}' with params: $paramsNode" }

        // Keep typed DTO routing for legacy test discovery and execution methods.
        // Standard LSP methods and other registered extensions use the generic endpoint;
        // the extended client interface supplies their response metadata.
        //
        // @see https://github.com/eclipse-lsp4j/lsp4j#extending-the-protocol
        val customRequest = CustomRequest.fromMethod(step.method)

        val response = if (customRequest != null) {
            logger.info { "Using typed proxy for custom method '${step.method}'" }
            val future = customRequest.invoke(context.session.groovyServer, paramsNode?.toJavaObject())
            logger.info { "Custom request future created for '${step.method}', waiting for response..." }
            val result = future.awaitResponse(timeout, context.checkActive)
            logger.info { "Custom request '${step.method}' completed successfully" }
            result
        } else {
            val future = context.session.endpoint.request(step.method, paramsNode?.let(::RawJsonRpcParams))
            logger.info { "Request future created for '${step.method}', waiting for response..." }
            val result = future.awaitResponse(timeout, context.checkActive)
            logger.info { "Request '${step.method}' completed successfully" }
            result
        }

        logger.info { "Decoded SDK response for ${step.method}: $response (type=${response?.javaClass?.simpleName})" }
        val normalized = SdkResponseProjection.project(response)
        context.lastResult = normalized
        logger.info { "Response for ${step.method}: $normalized" }

        step.saveAs?.let { name ->
            logger.info { "Saving result as '$name': $normalized" }
            context.saveResult(name, normalized)
        }

        if (step.extract.isNotEmpty()) {
            val javaObject = normalized.toJavaObject()
            val document = JsonPath.using(context.jsonPathConfig).parse(javaObject)

            step.extract.forEach { extraction ->
                val value = try {
                    document.read<Any?>(extraction.jsonPath)
                } catch (ex: PathNotFoundException) {
                    throw AssertionError("Extraction jsonPath '${extraction.jsonPath}' not found in response", ex)
                }
                context.setVariable(extraction.variable, wrapJavaObject(value))
            }
        }
        return response
    }
}

class WaitNotificationStepExecutor : StepExecutor<ScenarioStep.WaitNotification> {
    override fun execute(step: ScenarioStep.WaitNotification, context: ScenarioContext, nextStep: ScenarioStep?) {
        step.checks.forEach { ScenarioCheckValidation.validate(it, context) }
        // Optimization: Peek ahead if optional and next step is also a wait
        if (step.optional && nextStep is ScenarioStep.WaitNotification &&
            nextStep.checks.none { hasFutureValue(it, step.saveAs) }
        ) {
            val nextStepPredicate: (Any?) -> Boolean = { payload ->
                // payload comes from HarnessLanguageClient. Currently it is Any? (LSP4J uses Objects).
                // We need to convert it to JsonElement to check.
                val jsonPayload = waitPredicateBoundary { wrapJavaObject(payload) }
                nextStep.checks.all { check ->
                    evaluateWaitCheck(context, jsonPayload, check)
                }
            }

            if (context.session.client.peekNotificationStrict(nextStep.method, nextStepPredicate)) {
                logger.info {
                    "Skipping optional step '${step.method}' - next step's notification '${nextStep.method}' already available"
                }
                return
            }
        }

        val requestedTimeout = step.timeoutMs ?: 30_000L
        val timeout = if (XfailOutcome.isReadinessWait(step.method)) {
            requestedTimeout
        } else {
            context.effectiveTimeoutMs(requestedTimeout)
        }
        val checkFailureReasons = mutableListOf<String>()
        var matchedPayload: JsonElement? = null

        val earlySkipPredicate: (() -> Boolean)? = if (
            step.optional && nextStep is ScenarioStep.WaitNotification &&
            nextStep.checks.none { hasFutureValue(it, step.saveAs) }
        ) {
            val nextStepPredicate: (Any?) -> Boolean = { payload ->
                val jsonPayload = waitPredicateBoundary { wrapJavaObject(payload) }
                nextStep.checks.all { check ->
                    evaluateWaitCheck(context, jsonPayload, check)
                }
            }
            { context.session.client.peekNotificationStrict(nextStep.method, nextStepPredicate) }
        } else {
            null
        }

        val waitResult = context.session.client.awaitNotificationStrict(
            step.method,
            timeout,
            { payload ->
                checkFailureReasons.clear()
                val jsonPayload = waitPredicateBoundary { wrapJavaObject(payload) }
                val matched = step.checks.all { check ->
                    val success = evaluateWaitCheck(context, jsonPayload, check)
                    if (!success) {
                        val failureReason = "Check failed"
                        checkFailureReasons.add("${check.jsonPath} ${check.expect.type}: $failureReason")
                        logger.debug { "Notification check failed: $failureReason" }
                    }
                    success
                }
                if (matched) matchedPayload = jsonPayload
                matched
            },
            earlySkipPredicate,
        )

        if (waitResult.skipped) {
            logger.info { "Skipping optional step '${step.method}' - next notification arrived" }
            return
        }

        if (waitResult.envelope == null) {
            if (step.optional) return
            throw TimeoutException(timeoutMessage(step.method, waitResult))
        }

        val payloadNode = checkNotNull(matchedPayload) { "Matched notification has no captured payload" }
        context.lastResult = payloadNode
        step.saveAs?.let { context.saveResult(it, payloadNode) }
        step.checks.forEach { check ->
            evaluateFinalWaitCheck(context, payloadNode, check)
        }
    }
}

private val WAIT_PLACEHOLDER = "\\{\\{([^}]+)}}".toRegex()

private fun hasFutureValue(check: JsonCheck, savedName: String?): Boolean {
    if (savedName == null) return false
    val expressions = listOf(check.jsonPath, check.expect.value.toString()) + check.expect.values.map { it.toString() }
    return expressions.any { text ->
        WAIT_PLACEHOLDER.findAll(text).any { it.groupValues[1].trim().substringBefore('.') == savedName }
    }
}

private class WaitPredicateFailure(cause: Throwable) : IllegalStateException("Notification predicate failed", cause)

private fun evaluateWaitCheck(context: ScenarioContext, payload: JsonElement, check: JsonCheck): Boolean =
    waitPredicateBoundary { context.evaluateCheck(payload, check, quiet = true) }

private fun evaluateFinalWaitCheck(context: ScenarioContext, payload: JsonElement, check: JsonCheck) {
    try {
        context.evaluateCheck(payload, check)
    } catch (failure: TimeoutException) {
        throw WaitPredicateFailure(failure)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        throw failure
    } catch (failure: java.io.InterruptedIOException) {
        if (failure !is java.net.SocketTimeoutException) Thread.currentThread().interrupt()
        throw failure
    } catch (failure: java.nio.channels.ClosedByInterruptException) {
        Thread.currentThread().interrupt()
        throw failure
    } catch (failure: java.util.concurrent.ExecutionException) {
        propagateWrappedPredicateFailure(failure)
    } catch (failure: java.util.concurrent.CompletionException) {
        propagateWrappedPredicateFailure(failure)
    }
}

private inline fun <T> waitPredicateBoundary(action: () -> T): T = try {
    action()
} catch (failure: AssertionError) {
    throw WaitPredicateFailure(failure)
} catch (failure: TimeoutException) {
    throw WaitPredicateFailure(failure)
} catch (failure: java.io.InterruptedIOException) {
    if (failure !is java.net.SocketTimeoutException) Thread.currentThread().interrupt()
    throw failure
} catch (failure: java.nio.channels.ClosedByInterruptException) {
    Thread.currentThread().interrupt()
    throw failure
} catch (failure: java.util.concurrent.ExecutionException) {
    propagateWrappedPredicateFailure(failure)
} catch (failure: java.util.concurrent.CompletionException) {
    propagateWrappedPredicateFailure(failure)
}

private const val MAX_WAIT_FAILURE_NODES = 32

private fun propagateWrappedPredicateFailure(failure: Throwable): Nothing {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    val wrappers = mutableListOf<Throwable>()
    var cause: Throwable = failure
    while (cause is java.util.concurrent.ExecutionException || cause is java.util.concurrent.CompletionException) {
        if (wrappers.size >= MAX_WAIT_FAILURE_NODES || !seen.add(cause)) throw WaitPredicateFailure(failure)
        wrappers.add(cause)
        cause = try {
            cause.cause ?: throw WaitPredicateFailure(failure)
        } catch (interrupted: java.io.InterruptedIOException) {
            if (interrupted is java.net.SocketTimeoutException) throw WaitPredicateFailure(failure)
            Thread.currentThread().interrupt()
            propagateGetterControl(interrupted, failure, wrappers)
        } catch (interrupted: java.nio.channels.ClosedByInterruptException) {
            Thread.currentThread().interrupt()
            propagateGetterControl(interrupted, failure, wrappers)
        } catch (control: java.util.concurrent.CancellationException) {
            propagateGetterControl(control, failure, wrappers)
        } catch (control: InterruptedException) {
            Thread.currentThread().interrupt()
            propagateGetterControl(control, failure, wrappers)
        } catch (control: Error) {
            if (control is AssertionError) {
                val fallback = WaitPredicateFailure(failure)
                fallback.addSuppressed(control)
                throw fallback
            }
            propagateGetterControl(control, failure, wrappers)
        } catch (ordinary: Exception) {
            throw WaitPredicateFailure(failure)
        }
    }
    val critical = cause is java.util.concurrent.CancellationException || cause is InterruptedException ||
        (cause is java.io.InterruptedIOException && cause !is java.net.SocketTimeoutException) ||
        cause is java.nio.channels.ClosedByInterruptException || (cause is Error && cause !is AssertionError)
    if (!critical) throw WaitPredicateFailure(failure)
    if (cause is InterruptedException || cause is java.io.InterruptedIOException ||
        cause is java.nio.channels.ClosedByInterruptException
    ) {
        Thread.currentThread().interrupt()
    }
    if (!retainSuppressed(cause, wrappers)) throw WaitPredicateFailure(failure)
    throw cause
}

/** Keep both the inspected graph and getter control when bounded copying is impossible. */
private fun propagateGetterControl(control: Throwable, original: Throwable, wrappers: List<Throwable>): Nothing {
    if (!retainSuppressed(control, wrappers)) {
        val fallback = WaitPredicateFailure(original)
        fallback.addSuppressed(control)
        throw fallback
    }
    throw control
}

/** Bounds retained references; JVM suppressed getters may allocate their pre-existing arrays. */
private fun retainSuppressed(cause: Throwable, wrappers: List<Throwable>): Boolean {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    seen.add(cause)
    val existing = cause.suppressed
    if (existing.size >= MAX_WAIT_FAILURE_NODES) return false
    existing.forEach { seen.add(it) }
    val additions = mutableListOf<Throwable>()
    for (wrapper in wrappers) {
        val suppressed = wrapper.suppressed
        if (suppressed.size > MAX_WAIT_FAILURE_NODES) return false
        for (item in suppressed) {
            if (wrappers.any { it === item }) return false
            if (seen.add(item)) {
                if (seen.size > MAX_WAIT_FAILURE_NODES) return false
                additions.add(item)
            }
        }
    }
    for (item in additions) {
        cause.addSuppressed(item)
        if (cause.suppressed.none { it === item }) return false
    }
    return true
}

private const val REPORTED_NOTIFICATIONS = 3
private const val REPORTED_PAYLOAD_CHARS = 600

/**
 * Names what the server did send, so a timeout shows its real state (for example a failed
 * dependency resolution status) instead of only the method that never matched.
 */
internal fun timeoutMessage(method: String, result: WaitResult): String = buildString {
    append("Timeout waiting for notification '").append(method).append("' after ").append(result.elapsedMs)
    append(" ms")
    val rejected = result.matchedMethodButFailed.takeLast(REPORTED_NOTIFICATIONS)
    if (rejected.isEmpty()) {
        append("; no unconsumed '").append(method).append("' notification arrived")
    } else {
        append("; last '").append(method).append("' notifications failing the checks: ")
        append(rejected.joinToString(" | ") { describe(it.envelope.payload) })
    }
    if (method != STATUS_METHOD) {
        result.receivedDuringWait.lastOrNull { it.method == STATUS_METHOD }?.let {
            append("; last '").append(STATUS_METHOD).append("' during the wait: ").append(describe(it.payload))
        }
    }
}

private const val STATUS_METHOD = "groovy/status"

private fun describe(payload: Any?): String = wrapJavaObject(payload).toString().take(REPORTED_PAYLOAD_CHARS)

class AssertStepExecutor : StepExecutor<ScenarioStep.Assert> {
    override fun execute(step: ScenarioStep.Assert, context: ScenarioContext, nextStep: ScenarioStep?) {
        val sourceNode = when {
            step.source == null -> context.lastResult ?: error("No previous result available for assertion")
            step.source == CLIENT_REQUESTS_SOURCE -> context.clientRequests()
            context.savedResults.containsKey(step.source) -> context.savedResults.getValue(step.source)
            context.variables.containsKey(step.source) -> context.variables.getValue(step.source)
            else -> error("Unknown result or variable '${step.source}' referenced in assert step")
        }
        step.checks.forEach { check ->
            try {
                val evaluate = {
                    context.evaluateCheck(sourceNode, check)
                    Unit
                }
                val observer = context.namedAssertion
                if (observer == null) evaluate() else observer(check, evaluate)
            } catch (e: AssertionError) {
                logger.error { "Assertion failed in step: $step" }
                logger.error { "Source node: $sourceNode" }
                throw e
            }
        }
    }
}

class WaitStepExecutor : StepExecutor<ScenarioStep.Wait> {
    override fun execute(step: ScenarioStep.Wait, context: ScenarioContext, nextStep: ScenarioStep?) {
        Thread.sleep(step.duration)
        logger.info { "Waited for ${step.duration} ms" }
    }
}

class DownloadPluginStepExecutor : StepExecutor<ScenarioStep.DownloadPlugin> {
    override fun execute(step: ScenarioStep.DownloadPlugin, context: ScenarioContext, nextStep: ScenarioStep?) {
        val pluginId = step.id
        val version = step.version

        // Define cache dir relative to project or in standard location
        // For E2E tests, we use a shared cache to speed up tests
        val cacheDir = Path.of(System.getProperty("user.home"), ".gls", "jenkins-cache")

        if (step.source != PluginSource.JENKINS_RELEASES) {
            throw UnsupportedOperationException(
                "Plugin source '${step.source}' is not yet supported. Only JENKINS_RELEASES is implemented.",
            )
        }

        val downloader = PluginDownloader(cacheDir)

        try {
            logger.info { "Downloading plugin $pluginId:$version" }
            val path = runBlocking {
                downloader.download(pluginId, version)
            }

            step.saveAs?.let { variableName ->
                context.setVariable(variableName, wrapJavaObject(path.toString()))
            }
            context.lastResult = buildJsonObject {
                put("plugin", pluginId)
                put("version", version)
                put("path", path.toString())
            }
        } catch (e: Exception) {
            throw AssertionError("Failed to download plugin $pluginId:$version", e)
        }
    }
}

class GoldenAssertStepExecutor(private val environment: Map<String, String?> = System.getenv()) :
    StepExecutor<ScenarioStep.GoldenAssert> {

    companion object {
        private const val WORKSPACE_PLACEHOLDER = "{{workspace}}"
    }

    override fun execute(step: ScenarioStep.GoldenAssert, context: ScenarioContext, nextStep: ScenarioStep?) {
        val actualPathString = context.interpolateString(step.actual)
        val expectedRelPath = context.interpolateString(step.expected)
        val actualFile = Path.of(actualPathString)

        // Resolve golden file relative to the configured directory or default
        // Supports both direct path (Gradle) and marker file (Bazel)
        val goldenDir = resolveResourceDir("groovy.lsp.e2e.goldenDir")?.let { Path.of(it) }
            ?: Path.of("e2e/resources/golden").toAbsolutePath()

        val updateSnapshot = System.getProperty("groovy.lsp.e2e.updateGolden") == "true"
        val expectedFile = resolveArtifactPath(goldenDir, expectedRelPath, "golden", forUpdate = updateSnapshot)

        // Ensure actual file exists
        if (!Files.exists(actualFile)) {
            throw AssertionError("Actual file not found for golden assert: $actualFile")
        }

        // Get workspace path for placeholder substitution. Use real path to resolve symlinks (e.g. /var -> /private/var on macOS)
        val realRootDir = context.workspace.rootDir.toRealPath()
        val workspacePath = realRootDir.toString()
        val workspaceUri = realRootDir.toUri().toString().trimEnd('/')

        fun interpolateExpected(content: String): String = content
            .replace("file://$WORKSPACE_PLACEHOLDER", workspaceUri)
            .replace(WORKSPACE_PLACEHOLDER, workspacePath)

        // Logic to update golden files
        if (updateSnapshot) {
            requireLocalArtifactUpdateAllowed(
                environment = environment,
                kind = "golden files",
                markerProperty = "groovy.lsp.e2e.goldenDir.marker",
                updateProperty = "groovy.lsp.e2e.updateGolden",
                properties = System::getProperty,
            )
            logger.warn { "Updating golden file: $expectedFile" }
            Files.createDirectories(expectedFile.parent)

            // For text/JSON files, normalize paths to placeholders for portability
            if (step.mode != GoldenMode.BINARY) {
                val actualContent = Files.readString(actualFile)
                // Replace absolute paths with {{workspace}} placeholder
                val normalizedContent = actualContent
                    .replace(workspaceUri, "file://$WORKSPACE_PLACEHOLDER")
                    .replace(workspacePath, WORKSPACE_PLACEHOLDER)
                Files.writeString(expectedFile, normalizedContent)
            } else {
                Files.copy(actualFile, expectedFile, StandardCopyOption.REPLACE_EXISTING)
            }
            return
        }

        if (!Files.exists(expectedFile)) {
            throw AssertionError(
                "Golden file not found: $expectedFile. Run with -Dgroovy.lsp.e2e.updateGolden=true to create it.",
            )
        }

        // Binary goldens may contain arbitrary bytes; decode only the modes that compare text.
        val actualContent by lazy { Files.readString(actualFile) }
        val expectedContent by lazy { Files.readString(expectedFile) }

        when (step.mode) {
            GoldenMode.JSON -> {
                // Compare as JSON trees to ignore formatting differences
                // Interpolate {{workspace}} placeholder in expected content for portability
                val interpolatedExpected = interpolateExpected(expectedContent)

                val mapper = ObjectMapper()
                val actualJson = mapper.readTree(actualContent)
                val expectedJson = mapper.readTree(interpolatedExpected)

                if (actualJson != expectedJson) {
                    val baseMsg = "JSON content mismatch for $expectedRelPath!"
                    val userMsg = step.message?.let { "$it\n" } ?: ""
                    // TODO(#520): Enable ANSI colors and improve assertion diffs in CI logs
                    //   See: https://github.com/albertocavalcante/gvy/issues/520
                    // If different, show diff
                    throw AssertionError(
                        "${userMsg}${baseMsg}\nExpected (interpolated):\n$interpolatedExpected\nActual:\n$actualContent",
                    )
                }
            }

            GoldenMode.JSON_NORMALIZED -> {
                // Compare as JSON with path normalization
                // Replace workspace paths with {{workspace}} placeholder for deterministic comparison
                val normalizedActual = actualContent.replace(workspaceUri, "file://{{workspace}}")
                    .replace(workspacePath, "{{workspace}}")

                val mapper = ObjectMapper()
                val actualJson = mapper.readTree(normalizedActual)
                val expectedJson = mapper.readTree(expectedContent)

                if (actualJson != expectedJson) {
                    val baseMsg = "JSON content mismatch for $expectedRelPath!"
                    val userMsg = step.message?.let { "$it\n" } ?: ""
                    throw AssertionError(
                        "${userMsg}${baseMsg}\nExpected:\n$expectedContent\nActual (normalized):\n$normalizedActual",
                    )
                }
            }

            GoldenMode.NDJSON -> {
                // NDJSON (newline-delimited JSON) comparison
                // Each line is a separate JSON object - used by LSIF format
                val mapper = ObjectMapper()

                val actualLines = actualContent.lines().filter { it.isNotBlank() }
                val expectedLines = expectedContent.lines().filter { it.isNotBlank() }

                if (actualLines.size != expectedLines.size) {
                    throw AssertionError(
                        "NDJSON line count mismatch for $expectedRelPath! " +
                            "Expected ${expectedLines.size} lines, got ${actualLines.size} lines",
                    )
                }

                for (i in actualLines.indices) {
                    val actualLine = actualLines[i]
                    // Interpolate {{workspace}} placeholder in expected content
                    val expectedLine = interpolateExpected(expectedLines[i])

                    val actualJson = mapper.readTree(actualLine)
                    val expectedJson = mapper.readTree(expectedLine)

                    if (actualJson != expectedJson) {
                        val baseMsg = "NDJSON content mismatch at line ${i + 1} for $expectedRelPath!"
                        val userMsg = step.message?.let { "$it\n" } ?: ""
                        throw AssertionError(
                            "${userMsg}${baseMsg}\nExpected (interpolated):\n$expectedLine\nActual:\n$actualLine",
                        )
                    }
                }
            }

            GoldenMode.TEXT -> {
                val interpolatedExpected = interpolateExpected(expectedContent)
                if (actualContent != interpolatedExpected) {
                    throw AssertionError(
                        "Text content mismatch for $expectedRelPath!\nExpected:\n$interpolatedExpected\nActual:\n$actualContent",
                    )
                }
            }

            GoldenMode.BINARY -> {
                if (Files.mismatch(actualFile, expectedFile) != -1L) {
                    throw AssertionError("Binary content mismatch for $expectedRelPath!")
                }
            }
        }
        logger.info { "Golden verification passed for ${expectedFile.fileName}" }
    }
}

// ============================================================================
// High-level DSL Step Executors
// ============================================================================

/**
 * The LSP position for a high-level step: [position] (typically `"{{cursor.name}}"`) or [line]/[character],
 * which default to 0.
 */
internal fun ScenarioContext.resolvePosition(position: JsonElement?, line: Int?, character: Int?): JsonObject {
    require(position == null || (line == null && character == null)) {
        "Specify either position or line/character, not both"
    }
    if (position == null) {
        return buildJsonObject {
            put("line", line ?: 0)
            put("character", character ?: 0)
        }
    }
    val resolved = interpolateNode(position)
    val resolvedLine = ((resolved as? JsonObject)?.get("line") as? JsonPrimitive)?.intOrNull
    val resolvedCharacter = ((resolved as? JsonObject)?.get("character") as? JsonPrimitive)?.intOrNull
    require(resolvedLine != null && resolvedCharacter != null) {
        "position must resolve to {line, character}, got $resolved"
    }
    return buildJsonObject {
        put("line", resolvedLine)
        put("character", resolvedCharacter)
    }
}

/**
 * Executor for high-level Completion step.
 * Translates to textDocument/completion request with assertions.
 */
class CompletionStepExecutor : StepExecutor<ScenarioStep.Completion> {
    override fun execute(step: ScenarioStep.Completion, context: ScenarioContext, nextStep: ScenarioStep?) {
        val uri = context.resolveUri(step.uri, step.path)

        // Build the completion request params
        val params = buildJsonObject {
            put(
                "textDocument",
                buildJsonObject {
                    put("uri", uri)
                },
            )
            put("position", context.resolvePosition(step.position, step.line, step.character))
        }

        // Execute the request
        val requestStep = ScenarioStep.SendRequest(
            method = "textDocument/completion",
            params = params,
            saveAs = null,
            extract = emptyList(),
            timeoutMs = null,
        )
        SendRequestStepExecutor().execute(requestStep, context, nextStep)

        // Run assertions if any
        if (step.checks.isNotEmpty()) {
            val assertStep = ScenarioStep.Assert(source = null, checks = step.checks)
            AssertStepExecutor().execute(assertStep, context, nextStep)
        }
    }
}

/**
 * Executor for high-level CodeAction step.
 * Translates to textDocument/codeAction request with assertions.
 */
class CodeActionStepExecutor : StepExecutor<ScenarioStep.CodeAction> {
    override fun execute(step: ScenarioStep.CodeAction, context: ScenarioContext, nextStep: ScenarioStep?) {
        val uri = context.resolveUri(step.uri, step.path)

        // Build the code action request params
        val params = buildJsonObject {
            put(
                "textDocument",
                buildJsonObject {
                    put("uri", uri)
                },
            )
            // LSP requires range for code actions. Default to (0,0)-(0,0) if not specified,
            // though meaningful code actions typically require a specific selection range.
            val range = step.range ?: TestRange(TestPosition(0, 0), TestPosition(0, 0))
            put(
                "range",
                buildJsonObject {
                    put(
                        "start",
                        buildJsonObject {
                            put("line", range.start.line)
                            put("character", range.start.character)
                        },
                    )
                    put(
                        "end",
                        buildJsonObject {
                            put("line", range.end.line)
                            put("character", range.end.character)
                        },
                    )
                },
            )
            put(
                "context",
                buildJsonObject {
                    put("diagnostics", buildJsonArray {})
                },
            )
        }

        // Execute the request
        val requestStep = ScenarioStep.SendRequest(
            method = "textDocument/codeAction",
            params = params,
            saveAs = null,
            extract = emptyList(),
            timeoutMs = null,
        )
        SendRequestStepExecutor().execute(requestStep, context, nextStep)

        // Run assertions if any
        if (step.checks.isNotEmpty()) {
            val assertStep = ScenarioStep.Assert(source = null, checks = step.checks)
            AssertStepExecutor().execute(assertStep, context, nextStep)
        }
    }
}

/**
 * Executor for high-level Formatting step.
 * Translates to textDocument/formatting request with assertions.
 */
class FormattingStepExecutor : StepExecutor<ScenarioStep.Formatting> {
    override fun execute(step: ScenarioStep.Formatting, context: ScenarioContext, nextStep: ScenarioStep?) {
        val uri = context.resolveUri(step.uri, step.path)
        val original = if (step.applyEdits) openedText(context, uri) else null
        val params = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", uri) })
            put(
                "options",
                buildJsonObject {
                    put("tabSize", step.tabSize)
                    put("insertSpaces", step.insertSpaces)
                },
            )
        }
        val request = ScenarioStep.SendRequest(method = "textDocument/formatting", params = params)
        val response = SendRequestStepExecutor().send(request, context)
        val formatted = original?.let { applyEdits(context, it, response) }

        if (step.checks.isNotEmpty()) {
            AssertStepExecutor().execute(ScenarioStep.Assert(checks = step.checks), context, nextStep)
        }
        if (formatted != null && formatted != original) {
            context.sendChanges(uri, listOf(TextDocumentContentChangeEvent(formatted)))
            context.forgetCursors(uri)
        }
    }

    // Static validation requires an adjacent openDocument. Its result contains the exact didOpen buffer.
    private fun openedText(context: ScenarioContext, uri: String): String {
        val opened = requireNotNull(context.lastResult).jsonObject
        require(opened["uri"] == JsonPrimitive(uri)) {
            "formatting with applyEdits must target the document just opened, got $uri"
        }
        return opened.getValue("text").jsonPrimitive.content
    }

    private fun applyEdits(context: ScenarioContext, original: String, response: Any?): String {
        require(response is List<*>) { "Expected a list of formatting edits" }
        val edits = response.mapIndexed { index, edit ->
            require(edit is TextEdit) { "Expected a TextEdit at index $index" }
            edit
        }
        val encoding = when (val name = context.state.initializedResult?.capabilities?.positionEncoding) {
            null, "utf-16" -> EditorPositionEncoding.UTF16
            "utf-8" -> EditorPositionEncoding.UTF8
            "utf-32" -> EditorPositionEncoding.UTF32
            else -> error("Unsupported formatting position encoding: $name")
        }
        val formatted = EditorTextEdits.apply(original, edits, encoding)
        context.lastResult = buildJsonObject {
            put("edits", requireNotNull(context.lastResult))
            put("text", formatted)
        }
        return formatted
    }
}

/**
 * Executor for high-level Rename step.
 * Translates to textDocument/rename request with assertions.
 */
class RenameStepExecutor : StepExecutor<ScenarioStep.Rename> {
    override fun execute(step: ScenarioStep.Rename, context: ScenarioContext, nextStep: ScenarioStep?) {
        val uri = context.resolveUri(step.uri, step.path)

        // Build the rename request params
        val params = buildJsonObject {
            put(
                "textDocument",
                buildJsonObject {
                    put("uri", uri)
                },
            )
            put("position", context.resolvePosition(step.position, step.line, step.character))
            put("newName", step.newName)
        }

        // Execute the request
        val requestStep = ScenarioStep.SendRequest(
            method = "textDocument/rename",
            params = params,
            saveAs = null,
            extract = emptyList(),
            timeoutMs = null,
        )
        SendRequestStepExecutor().execute(requestStep, context, nextStep)

        // Run assertions if any
        if (step.checks.isNotEmpty()) {
            val assertStep = ScenarioStep.Assert(source = null, checks = step.checks)
            AssertStepExecutor().execute(assertStep, context, nextStep)
        }
    }
}

// TODO(#808): Extract common pattern from high-level step executors.
//   See: https://github.com/albertocavalcante/gvy/issues/808
