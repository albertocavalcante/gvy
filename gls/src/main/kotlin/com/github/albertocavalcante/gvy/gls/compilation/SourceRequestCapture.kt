package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.build.ArtifactStamp
import com.github.albertocavalcante.gvy.gls.sources.BundledSourceCatalog
import com.github.albertocavalcante.gvy.gls.sources.ResolvedExternalSymbol
import com.github.albertocavalcante.gvy.gls.sources.ResolvedSourceRequest
import com.github.albertocavalcante.gvy.gls.sources.SourceContextIdentity
import com.github.albertocavalcante.gvy.gls.sources.SourceDocumentDescriptor
import com.github.albertocavalcante.gvy.gls.sources.SourceLookupContext
import com.github.albertocavalcante.gvy.gls.sources.SourceOrigin
import com.github.albertocavalcante.gvy.gls.sources.SourceFailure
import com.github.albertocavalcante.gvy.gls.sources.parseJarClassResource
import com.github.albertocavalcante.nativeapi.NativeArtifactStamp
import com.github.albertocavalcante.nativeapi.NativeClasspathInputs
import com.github.albertocavalcante.nativeapi.NativeJdkIdentity
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.codehaus.groovy.control.Phases
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Path
import java.security.MessageDigest

internal sealed interface SourceRequestSelection {
    data class Selected(val request: ResolvedSourceRequest) : SourceRequestSelection
    data object BinaryAbsent : SourceRequestSelection
    data object Ambiguous : SourceRequestSelection
    data object ContextUnavailable : SourceRequestSelection
    data class Failed(val failure: SourceFailure) : SourceRequestSelection
}

/** A browser request holds one parse and validates every origin selected during that request. */
internal class SourceRequestSession(
    private val selectType: (String) -> SourceRequestSelection,
    private val current: () -> Boolean,
    private val validate: () -> Boolean,
) {
    fun select(binaryName: String): SourceRequestSelection = selectType(binaryName)

    fun isCurrent(): Boolean = current()

    fun validateCurrent(): Boolean = validate()
}

/** Binds source lookup to the native parse and ordered inputs that selected its class resource. */
internal class SourceRequestCapture(
    private val snapshots: CompiledSnapshotAccess,
    private val workspace: WorkspaceManager,
    private val bundledSources: BundledSourceCatalog = BundledSourceCatalog(),
) {
    fun capture(
        uri: URI,
        binaryName: String,
        memberName: String? = null,
        checkCancelled: () -> Unit = {},
    ): ResolvedSourceRequest? {
        val environment = environment(uri, checkCancelled = checkCancelled) ?: return null
        return when (val selection = select(environment, binaryName, memberName, environment.validateCurrent)) {
            is SourceRequestSelection.Selected -> selection.request
            is SourceRequestSelection.Failed -> throw ResponseErrorException(
                ResponseError(ResponseErrorCode.RequestFailed, "Dependency class resource could not be verified or read", null),
            )
            else -> null
        }
    }

    fun recapture(binaryName: String, descriptor: SourceDocumentDescriptor): ResolvedSourceRequest? {
        return (select(binaryName, descriptor) as? SourceRequestSelection.Selected)?.request
    }

    fun select(binaryName: String, descriptor: SourceDocumentDescriptor): SourceRequestSelection {
        val uri = descriptor.context.documentUri ?: return SourceRequestSelection.ContextUnavailable
        val environment = environment(uri, descriptor.context) ?: return SourceRequestSelection.ContextUnavailable
        if (!originCurrent(descriptor.origin, environment.bootJdk)) return SourceRequestSelection.ContextUnavailable
        return select(environment, binaryName, null) { environment.validateCurrent() && originCurrent(descriptor.origin, environment.bootJdk) }
    }

    fun openSession(descriptor: SourceDocumentDescriptor, checkCancelled: () -> Unit = {}): SourceRequestSession? {
        val uri = descriptor.context.documentUri ?: return null
        val environment = environment(uri, descriptor.context, checkCancelled) ?: return null
        val origins = linkedSetOf(descriptor.origin)
        val isCurrent = {
            environment.isCurrent() && synchronized(origins) { origins.toList() }.all { originCurrent(it, environment.bootJdk) }
        }
        if (!isCurrent()) return null
        return SourceRequestSession(selectType = { binaryName ->
            if (!isCurrent()) {
                SourceRequestSelection.ContextUnavailable
            } else {
                when (val selection = select(environment, binaryName, null)) {
                    is SourceRequestSelection.Selected -> {
                        synchronized(origins) { origins.add(selection.request.symbol.origin) }
                        if (isCurrent()) {
                            SourceRequestSelection.Selected(
                                ResolvedSourceRequest(
                                    selection.request.symbol,
                                    SourceLookupContext(environment.identity, isCurrent = isCurrent),
                                ),
                            )
                        } else {
                            SourceRequestSelection.ContextUnavailable
                        }
                    }
                    else -> selection
                }
            }
        }, current = isCurrent, validate = { environment.validateCurrent() && isCurrent() })
    }

    private fun environment(
        uri: URI,
        expectedContext: SourceContextIdentity? = null,
        checkCancelled: () -> Unit = {},
    ): CapturedEnvironment? {
        val snapshot = snapshots.capture(uri) ?: return null
        if (snapshot.parseResult.outcome.achievedPhase < Phases.SEMANTIC_ANALYSIS) return null
        val inputs = snapshot.parseResult.classpathInputs ?: return null
        val bootJdk = inputs.bootJdk ?: return null
        val model = workspace.current()
        val compileContext = workspace.compileContextFor(uri, snapshot.sourceText, model)
        val sourcePathsCurrent = {
            val admission = SourceInputAdmission(workspace::isExcludedSource, checkCancelled)
            admission.allows(uri) && model.sourceRoots.filter(admission::allows) == inputs.sourceRoots
        }
        if (compileContext.classpath != inputs.classpath || !sourcePathsCurrent()) return null
        if (compileContext.fingerprint != snapshot.configurationFingerprint) return null
        if (inputs.classpathStamps.any { it == null } || !classpathCurrent(inputs, true, checkCancelled)) return null
        val identity = identity(uri, compileContext, inputs)
        if (expectedContext != null && identity != expectedContext) return null
        val environmentCurrent = {
            snapshots.isCurrent(uri, snapshot) &&
                workspace.compileContextFor(uri, snapshot.sourceText).let {
                    it.fingerprint == compileContext.fingerprint && it.classpath == inputs.classpath
                } && workspace.current().sourceRoots == model.sourceRoots && classpathCurrent(inputs, false, checkCancelled)
        }
        val validateCurrent = {
            environmentCurrent() && sourcePathsCurrent() && classpathCurrent(inputs, true, checkCancelled) && environmentCurrent()
        }
        return CapturedEnvironment(snapshot, compileContext, identity, environmentCurrent, validateCurrent, bootJdk)
            .takeIf { it.isCurrent() }
    }

    private fun select(
        environment: CapturedEnvironment,
        binaryName: String,
        memberName: String?,
        requestCurrent: () -> Boolean = environment.isCurrent,
    ): SourceRequestSelection {
        if (!validBinaryName(binaryName) || !environment.isCurrent()) return SourceRequestSelection.ContextUnavailable
        val loader = environment.snapshot.parseResult.compilationUnit.classLoader
        val resources = try {
            binaryCandidates(binaryName).mapNotNull { candidate ->
                loader.getResource(candidate.replace('.', '/') + ".class")?.toURI()?.let { candidate to it }
            }
        } catch (_: IOException) {
            return SourceRequestSelection.Failed(SourceFailure.IO_FAILURE)
        } catch (_: URISyntaxException) {
            return SourceRequestSelection.Failed(SourceFailure.IO_FAILURE)
        }
        if (resources.isEmpty()) return if (environment.isCurrent()) {
            SourceRequestSelection.BinaryAbsent
        } else {
            SourceRequestSelection.ContextUnavailable
        }
        if (resources.size > 1) return if (environment.isCurrent()) {
            SourceRequestSelection.Ambiguous
        } else {
            SourceRequestSelection.ContextUnavailable
        }
        val (selectedName, resource) = resources.single()
        val origin = origin(resource, selectedName, environment.compileContext, environment.bootJdk) ?: return SourceRequestSelection.ContextUnavailable
        val context = SourceLookupContext(environment.identity, isCurrent = {
            requestCurrent() && originCurrent(origin, environment.bootJdk)
        })
        if (!environment.isCurrent() || !originCurrent(origin, environment.bootJdk)) return SourceRequestSelection.ContextUnavailable
        return SourceRequestSelection.Selected(ResolvedSourceRequest(ResolvedExternalSymbol(selectedName, origin, memberName), context))
    }

    private class CapturedEnvironment(
        val snapshot: CompiledDocumentSnapshot,
        val compileContext: DocumentCompileContext,
        val identity: SourceContextIdentity,
        val isCurrent: () -> Boolean,
        val validateCurrent: () -> Boolean,
        val bootJdk: NativeJdkIdentity,
    )

    private fun classpathCurrent(inputs: NativeClasspathInputs, includeDirectories: Boolean, checkCancelled: () -> Unit): Boolean {
        val sdk = inputs.compilerSdk
        if (sdk != null) {
            if (sdk.container.scheme != "file" || sdk.containerStamp.files != null) return false
            val container = try {
                Path.of(sdk.container)
            } catch (_: IllegalArgumentException) {
                return false
            }
            if (NativeArtifactStamp.observe(container, maxPaths = 1, checkCancelled = checkCancelled) != sdk.containerStamp) return false
        }
        if (includeDirectories) {
            val observed = NativeClasspathInputs.capture(inputs.classpath, emptyList(), checkCancelled)
            return observed.classpathStamps == inputs.classpathStamps && observed.bootJdk == inputs.bootJdk
        }
        if (NativeJdkIdentity.observe(checkCancelled) != inputs.bootJdk) return false
        return inputs.classpath.indices.all { index ->
            checkCancelled()
            val expected = inputs.classpathStamps[index] ?: return@all false
            expected.files != null || NativeArtifactStamp.observe(
                inputs.classpath[index], maxPaths = 1, checkCancelled = checkCancelled,
            ) == expected
        }
    }

    private fun origin(resource: URI, binaryName: String, context: DocumentCompileContext, bootJdk: NativeJdkIdentity): SourceOrigin? {
        bundledSources.selectedOrigin(resource, binaryName)?.let { return it }
        parseJarClassResource(resource)?.let { selected ->
            if (selected.entryName != binaryName.replace('.', '/') + ".class") return null
            val artifacts = (context.selection as? TargetSelection.Selected)?.snapshot?.artifacts.orEmpty()
                .filter { it.path.toAbsolutePath().normalize() == selected.archive }.distinct()
            if (artifacts.size > 1) return null
            val observed = ArtifactStamp.of(selected.archive) ?: return null
            val reported = artifacts.singleOrNull()
            if (reported?.stamp != null && reported.stamp != observed) return null
            return SourceOrigin.Archive(selected.archive, reported?.coordinates, observed)
        }
        if (resource.scheme == "jrt") {
            val module = resource.path?.trimStart('/')?.substringBefore('/')?.takeIf { it.isNotBlank() } ?: return null
            return SourceOrigin.Jdk(bootJdk.imageHome, module)
        }
        return SourceOrigin.Unknown(resource)
    }

    private fun originCurrent(origin: SourceOrigin, bootJdk: NativeJdkIdentity): Boolean = when (origin) {
        is SourceOrigin.Archive -> origin.observedStamp != null && ArtifactStamp.of(origin.binaryJar) == origin.observedStamp
        is SourceOrigin.Jdk -> origin.imageHome == bootJdk.imageHome
        else -> true
    }

    private fun identity(
        uri: URI,
        context: DocumentCompileContext,
        inputs: NativeClasspathInputs,
    ): SourceContextIdentity {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(':'.code.toByte())
            digest.update(bytes)
        }
        add(uri.toString())
        add(context.fingerprint)
        add(inputs.classpath.size.toString())
        inputs.classpath.forEachIndexed { index, path ->
            add(path.toString())
            val stamp = checkNotNull(inputs.classpathStamps[index])
            add(stamp.size.toString())
            add(stamp.lastModifiedMillis.toString())
            add(stamp.files?.toString() ?: "file")
            add(stamp.observedPaths.toString())
        }
        add(inputs.sourceRoots.size.toString())
        inputs.sourceRoots.forEach { add(it.toString()) }
        val sdk = inputs.compilerSdk
        add(if (sdk == null) "no-compiler-sdk" else "compiler-sdk")
        sdk?.let {
            add(it.componentId)
            add(it.container.toString())
            add(it.indexDigest)
            add(it.containerStamp.size.toString())
            add(it.containerStamp.lastModifiedMillis.toString())
            add(it.containerStamp.observedPaths.toString())
        }
        val bootJdk = checkNotNull(inputs.bootJdk)
        add("boot-jdk")
        add(bootJdk.imageHome.toString())
        add(bootJdk.runtimeVersion)
        add(bootJdk.vendor)
        add(bootJdk.modulesStamp.size.toString())
        add(bootJdk.modulesStamp.lastModifiedMillis.toString())
        add(bootJdk.modulesStamp.observedPaths.toString())
        val id = digest.digest().joinToString("") { "%02x".format(it) }
        return SourceContextIdentity("native:$id", uri, context.fingerprint)
    }

    private fun validBinaryName(name: String): Boolean = name.isNotBlank() && name.length <= MAX_BINARY_NAME &&
        name.count { it == '.' } < MAX_NAME_SEGMENTS &&
        name.split('.').all(::validIdentifier)

    private fun binaryCandidates(name: String): List<String> = buildList {
        add(name)
        var candidate = name
        var separator = candidate.lastIndexOf('.')
        while (separator >= 0) {
            candidate = candidate.substring(0, separator) + '$' + candidate.substring(separator + 1)
            add(candidate)
            separator = candidate.lastIndexOf('.')
        }
    }

    private fun validIdentifier(segment: String): Boolean {
        if (segment.isEmpty()) return false
        val first = segment.codePointAt(0)
        if (!Character.isJavaIdentifierStart(first)) return false
        var offset = Character.charCount(first)
        while (offset < segment.length) {
            val codePoint = segment.codePointAt(offset)
            if (!Character.isJavaIdentifierPart(codePoint)) return false
            offset += Character.charCount(codePoint)
        }
        return true
    }

    private companion object {
        const val MAX_BINARY_NAME = 4096
        const val MAX_NAME_SEGMENTS = 64
    }
}
