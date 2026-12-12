// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.groovyparser.TrustedGroovyCore
import com.github.albertocavalcante.gvy.concurrent.Counter
import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import groovy.lang.GroovyObject
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URL
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap

/** The class file whose presence means a classpath carries its own Groovy SDK, as the compiler decides (#2596). */
private const val GROOVY_SDK_MARKER = "groovy/lang/GroovyObject.class"

/** Packages that can hold Groovy core classes; other names never reach the trusted core lookup. */
private val GROOVY_CORE_PACKAGES = listOf("groovy.", "org.codehaus.groovy.", "org.apache.groovy.")

/**
 * The loader that reflection-based features (completion, hover, signature help, inlay hints, the GDK index) use for a
 * project's classpath [urls].
 *
 * It shares only the JDK with the server. Its parent is the platform loader, not the server's own classpath, so a
 * library that the server also bundles (Guava, Jackson, SLF4J, kotlin-stdlib, lsp4j) resolves to the project's copy,
 * and a library the project lacks does not resolve at all. JDK modules defined to the application loader
 * (`jdk.compiler`, `jdk.jshell`) do not resolve either, as in the compiler's loader.
 *
 * Groovy follows the compiler's SDK fallback (`SdkFallbackGroovyClassLoader`): the project's jars come first, and only
 * when they carry no Groovy SDK of their own does a class they lack come from the server's digest-indexed Groovy core
 * ([coreFallback], [serverGroovyCoreClass] in production). So a project with `groovy-json` but no core sees its own
 * `groovy-json`, the server's core underneath it, and none of the server's other Groovy modules. A classpath that
 * carries Groovy never gets a mix of its classes and the server's.
 *
 * Nothing here hands classes to the compiler, which builds its own loader; consumers compare these classes by name.
 */
internal class ProjectClassLoader(
    urls: Array<URL>,
    private val coreFallback: (String) -> Class<*>? = ::serverGroovyCoreClass,
) : URLClassLoader(urls, ClassLoader.getPlatformClassLoader()) {
    /** Checked on the first Groovy class the jars lack, not on the classpath update, so the jars are scanned once. */
    private val carriesGroovySdk by lazy(LazyThreadSafetyMode.PUBLICATION) { findResource(GROOVY_SDK_MARKER) != null }

    /** Core classes already taken from the server: [TrustedGroovyCore] verifies a digest on every lookup. */
    private val fromServerCore = ConcurrentHashMap<String, Class<*>>()

    /** Linkage failures that reflection met on this classpath, summarized once per classpath. */
    val linkageFailures = LinkageFailures()

    override fun findClass(name: String): Class<*> = try {
        super.findClass(name)
    } catch (missing: ClassNotFoundException) {
        serverCoreClass(name) ?: throw missing
    }

    private fun serverCoreClass(name: String): Class<*>? {
        val mayBeCore = GROOVY_CORE_PACKAGES.any { name.startsWith(it) }
        if (!mayBeCore || carriesGroovySdk) return null
        return fromServerCore[name] ?: coreFallback(name)?.let { loaded -> remember(name, loaded) }
    }

    /** Keeps the first class taken for [name], so every lookup on this classpath sees the same one. */
    private fun remember(name: String, loaded: Class<*>): Class<*> = fromServerCore.putIfAbsent(name, loaded) ?: loaded

    /** Closed when its classpath generation retires: report how many classes failed to link while it was current. */
    override fun close() {
        linkageFailures.summarizeOnRetire()
        super.close()
    }
}

/**
 * The server's Groovy core class named [name], for a project classpath without Groovy: from the trusted, digest-indexed
 * core set ([TrustedGroovyCore]) when the server packages that index. A build without the index (the Bazel deploy jar)
 * falls back to the server's own Groovy loader for the Groovy packages, so the GDK and `groovy.lang` stay available
 * there too; that wider set can include Groovy modules the server bundles beyond core.
 */
internal fun serverGroovyCoreClass(
    name: String,
    trustedCoreAvailable: Boolean = TrustedGroovyCore.isAvailable,
    serverGroovy: ClassLoader = GroovyObject::class.java.classLoader,
): Class<*>? {
    if (trustedCoreAvailable) return TrustedGroovyCore.loadClass(name)
    return try {
        serverGroovy.loadClass(name)
    } catch (_: ClassNotFoundException) {
        null
    }
}

/**
 * Linkage failures on one project classpath. The first one logs a warning that names it; each one logs at debug; and
 * when the classpath is replaced, a summary counts them. A classpath with missing dependencies fails the same way for
 * many classes, so one warning per classpath says what is wrong without flooding the log.
 */
internal class LinkageFailures {
    private val logger = KotlinLogging.logger {}
    private val count = Counter()
    private val first = SharedValue<String?>(null)
    private val summarized = OnceFlag()

    fun record(className: String, error: LinkageError) {
        val description = "$className: ${error.javaClass.simpleName}: ${error.message}"
        logger.debug(error) { "Classpath reflection failed to link $description" }
        if (count.increment() == 1L) {
            first.set(description)
            logger.warn {
                "A class on the project classpath failed to link ($description); completion and hover for it are " +
                    "empty. The classpath may be incomplete. Further failures are logged at debug and counted when " +
                    "the classpath is replaced."
            }
        }
    }

    fun summarizeOnRetire() {
        val failures = count.value
        if (failures == 0L || !summarized.trySet()) return
        logger.info {
            "$failures class lookups on the replaced project classpath failed to link (e.g. ${first.value}); " +
                "completion and hover for them were empty. The classpath may be incomplete."
        }
    }
}
