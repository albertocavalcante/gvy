// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.extraction

import com.github.albertocavalcante.gvy.build.GroovyLspHome
import com.github.albertocavalcante.gvy.jenkins.resolveConfined
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.net.InetAddress
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Downloads Jenkins plugins from the Jenkins releases repository.
 *
 * URL pattern: https://repo.jenkins-ci.org/releases/org/jenkins-ci/plugins/{id}/{version}/{id}-{version}.hpi
 *
 * Plugins are cached in the specified cache directory to avoid repeated downloads. Each response is
 * streamed to a temporary file with a 256 MiB limit before the completed file is published.
 */
class PluginDownloader internal constructor(
    private val cacheDir: Path,
    private val httpClient: HttpClient,
    private val ownsHttpClient: Boolean,
    private val maxDownloadBytes: Long,
) : Closeable {
    /** Creates a downloader with its own HTTP client lifecycle. */
    constructor(cacheDir: Path) : this(cacheDir, httpClient = null)

    /** When a client is supplied, its lifecycle remains the caller's responsibility. */
    constructor(cacheDir: Path, httpClient: HttpClient?) : this(
        cacheDir,
        httpClient ?: createHttpClient(),
        ownsHttpClient = httpClient == null,
        maxDownloadBytes = MAX_DOWNLOAD_BYTES,
    )

    private val logger = KotlinLogging.logger {}

    init {
        require(maxDownloadBytes > 0)
    }

    companion object {
        private const val JENKINS_RELEASES_BASE = "https://repo.jenkins-ci.org/releases/org/jenkins-ci/plugins"
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val REQUEST_TIMEOUT_MS = 300_000L
        private const val MAX_DOWNLOAD_BYTES = 256L * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        private const val IPV6_BYTE_LENGTH = 16
        private const val IPV6_ULA_MASK = 0xfe
        private const val IPV6_ULA_PREFIX = 0xfc
        private val REDIRECT_STATUSES = setOf(
            HttpStatusCode.MovedPermanently,
            HttpStatusCode.Found,
            HttpStatusCode.SeeOther,
            HttpStatusCode.TemporaryRedirect,
            HttpStatusCode.PermanentRedirect,
        )

        private fun createHttpClient(): HttpClient = HttpClient(CIO) {
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
            }
            install(ContentNegotiation) {
                json()
            }
            // Redirects are followed manually in downloadCandidate so every hop is validated before sending.
            followRedirects = false
        }
    }

    override fun close() {
        if (ownsHttpClient) httpClient.close()
    }

    /**
     * Downloads a plugin, using cache if available.
     *
     * @param pluginId Plugin identifier (e.g., "workflow-basic-steps")
     * @param version Plugin version (e.g., "1058.vcb_fc1e3a_21a_9")
     * @return Path to the downloaded .hpi file
     * @throws IllegalArgumentException if the plugin ID or version is not a safe coordinate segment
     * @throws PluginDownloadException if download fails
     */
    suspend fun download(pluginId: String, version: String): Path {
        currentCoroutineContext().ensureActive()
        validatePluginCoordinates(pluginId, version)
        // TODO(#2992): Keep coordinate identities distinct when IDs and versions both contain hyphens.
        val cachedPath = requireNotNull(resolveConfined(cacheDir, "$pluginId-$version.hpi")) {
            "Plugin cache path must remain inside the cache directory"
        }

        if (hasCachedPlugin(cachedPath)) {
            logger.debug { "Using cached plugin: $cachedPath" }
            return cachedPath
        }

        GroovyLspHome.createDirectories(cacheDir)

        val urls = buildUrls(pluginId, version)
        var lastFailure: Throwable? = null

        for (url in urls) {
            logger.info { "Trying URL: $url" }
            val failure = runCatching { downloadCandidate(url, cachedPath) }.exceptionOrNull()
            if (failure is CancellationException || failure is Error) throw failure
            if (failure != null) {
                logger.debug { "Failed to download from $url: ${failure.message}" }
                lastFailure = failure
            }

            currentCoroutineContext().ensureActive()
            // A concurrent download may also have published a complete entry.
            if (hasCachedPlugin(cachedPath)) return cachedPath
        }

        throw PluginDownloadException(
            "Failed to download $pluginId:$version from any URL. Tried: ${urls.joinToString()}",
            lastFailure,
        )
    }

    private suspend fun downloadCandidate(initialUrl: String, cachedPath: Path) {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            validateUrl(Url(currentUrl))
            var nextRedirectUrl: String? = null
            httpClient.prepareRequest(currentUrl).execute { response ->
                // Defense-in-depth if a caller injected an HttpClient with followRedirects = true.
                validateUrl(response.call.request.url)
                if (response.status in REDIRECT_STATUSES) {
                    nextRedirectUrl = resolveRedirectTarget(currentUrl, response)
                    return@execute
                }
                if (response.status != HttpStatusCode.OK) {
                    logger.debug { "URL returned HTTP ${response.status}: $currentUrl" }
                    return@execute
                }
                streamResponseToCache(response, cachedPath)
            }
            val redirectTarget = nextRedirectUrl ?: return
            if (hop == MAX_REDIRECTS) {
                throw PluginDownloadException("Plugin download exceeded $MAX_REDIRECTS redirects")
            }
            currentUrl = redirectTarget
        }
    }

    private fun resolveRedirectTarget(currentUrl: String, response: HttpResponse): String {
        val location = response.headers[HttpHeaders.Location]
            ?: throw PluginDownloadException("Redirect response missing Location header: $currentUrl")
        val resolved = runCatching { URI(currentUrl).resolve(location).toString() }.getOrElse { failure ->
            throw PluginDownloadException("Invalid redirect Location '$location' from $currentUrl", failure)
        }
        validateUrl(Url(resolved))
        return resolved
    }

    private suspend fun streamResponseToCache(response: HttpResponse, cachedPath: Path) {
        val channel = response.bodyAsChannel()
        val declaredSize = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declaredSize != null && declaredSize > maxDownloadBytes) {
            val failure = PluginDownloadException("Plugin download exceeds the $maxDownloadBytes byte limit")
            channel.cancel(failure)
            throw failure
        }

        val tempFile = Files.createTempFile(cacheDir, "plugin-", ".hpi.tmp")
        runCatching {
            copyBounded(channel, tempFile)
            currentCoroutineContext().ensureActive()
            publishDownload(tempFile, cachedPath)
            logger.info { "Downloaded plugin to: $cachedPath" }
        }.onFailure { failure ->
            // Cancel the response rather than draining an oversized or interrupted body.
            runCatching { channel.cancel(failure) }.let {}
            runCatching { Files.deleteIfExists(tempFile) }.let {}
        }.getOrThrow()
    }

    private fun validateUrl(resolvedUrl: Url) {
        if (resolvedUrl.protocol != URLProtocol.HTTPS) {
            throw PluginDownloadException("Refusing non-HTTPS plugin download URL: ${resolvedUrl.protocol.name}")
        }
        val host = resolvedUrl.host.lowercase().trim('[', ']')
        if (isDisallowedHost(host)) {
            throw PluginDownloadException("Refusing plugin download from local/private host: $host")
        }
    }

    private fun isDisallowedHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
        // Parse only IP literals (avoid triggering DNS lookups in validation / unit tests).
        val looksLikeIp = host.all { it.isDigit() || it == '.' } || host.contains(':')
        if (!looksLikeIp) return false
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
        val bytes = addr.address
        val isIpv6Ula = bytes.size == IPV6_BYTE_LENGTH && (bytes[0].toInt() and IPV6_ULA_MASK) == IPV6_ULA_PREFIX
        val isLocal = addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress
        val isPrivateOrMulticast = addr.isSiteLocalAddress || addr.isMulticastAddress || isIpv6Ula
        return isLocal || isPrivateOrMulticast
    }

    private fun hasCachedPlugin(path: Path): Boolean {
        val attributes = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return false
        }
        if (!attributes.isRegularFile) {
            throw PluginDownloadException("Plugin cache entry is not a regular file: $path")
        }
        if (attributes.size() > maxDownloadBytes) {
            throw PluginDownloadException("Plugin cache entry exceeds the $maxDownloadBytes byte limit: $path")
        }
        return true
    }

    private suspend fun copyBounded(channel: ByteReadChannel, target: Path) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        Files.newOutputStream(target).use { output ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = channel.readAvailable(buffer, 0, buffer.size)
                if (count < 0) break
                if (count > maxDownloadBytes - total) {
                    throw PluginDownloadException("Plugin download exceeds the $maxDownloadBytes byte limit")
                }
                output.write(buffer, 0, count)
                total += count
            }
            channel.closedCause?.let { throw it }
        }
    }

    private fun publishDownload(tempFile: Path, cachedPath: Path) {
        try {
            Files.move(tempFile, cachedPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tempFile, cachedPath, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * Downloads all plugins from a parsed plugins list.
     *
     * @param plugins List of PluginSpec objects from PluginsParser
     * @return Map of plugin ID to downloaded file path
     */
    suspend fun downloadAll(plugins: List<PluginSpec>): Map<String, Path> = plugins.associate { plugin ->
        plugin.id to download(plugin.id, plugin.version)
    }

    /**
     * Builds candidate URLs for a plugin. Some plugins (like workflow-*) have
     * non-standard Maven coordinates, so we try multiple patterns.
     */
    private fun buildUrls(pluginId: String, version: String): List<String> {
        val urls = mutableListOf<String>()

        // Standard pattern: org/jenkins-ci/plugins/{id}/{version}/{id}-{version}.hpi
        urls.add("$JENKINS_RELEASES_BASE/$pluginId/$version/$pluginId-$version.hpi")

        // Workflow plugins: org/jenkins-ci/plugins/workflow/{id}/{version}/{id}-{version}.hpi
        if (pluginId.startsWith("workflow-")) {
            urls.add("$JENKINS_RELEASES_BASE/workflow/$pluginId/$version/$pluginId-$version.hpi")
        }

        // Pipeline plugins: org/jenkins-ci/plugins/pipeline/{id}/{version}/{id}-{version}.hpi
        if (pluginId.startsWith("pipeline-")) {
            urls.add("$JENKINS_RELEASES_BASE/pipeline/$pluginId/$version/$pluginId-$version.hpi")
        }

        return urls
    }
}

/**
 * Exception thrown when plugin download fails.
 */
class PluginDownloadException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
