// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import groovy.lang.GroovyObject
import java.net.URL
import java.net.URLClassLoader
import java.util.Enumeration

/** The class file whose presence means a classpath carries its own Groovy SDK, as the compiler decides (#2596). */
private const val GROOVY_SDK_MARKER = "groovy/lang/GroovyObject.class"

/** Packages of the Groovy runtime. Only these may resolve from the server, and only for a project without Groovy. */
private val GROOVY_RUNTIME_PACKAGES = listOf("groovy.", "org.codehaus.groovy.", "org.apache.groovy.")

/**
 * Creates the loader that reflection-based features (completion, hover, signature help, inlay hints, the GDK index)
 * use for a project's classpath [urls].
 *
 * It shares only the JDK with the server. Its parent is the platform loader, not the server's own classpath, so a
 * library that the server also bundles (Guava, Jackson, SLF4J, kotlin-stdlib, lsp4j) resolves to the project's copy,
 * and a library the project lacks does not resolve at all.
 *
 * The Groovy runtime is the one exception, and it follows the compiler's SDK fallback (`SdkFallbackGroovyClassLoader`):
 * a classpath without its own Groovy SDK resolves the Groovy runtime packages from [groovyRuntime], so the GDK and
 * `groovy.lang` types stay available with no project classpath. A classpath that carries Groovy sees only its own
 * Groovy, never a mix of its classes and the server's.
 *
 * Nothing here hands classes to the compiler, which builds its own loader; consumers compare these classes by name.
 */
internal fun projectClassLoader(
    urls: Array<URL>,
    groovyRuntime: ClassLoader = GroovyObject::class.java.classLoader,
): URLClassLoader {
    val platform = ClassLoader.getPlatformClassLoader()
    val parent = if (carriesGroovySdk(urls)) platform else GroovyRuntimeFallback(platform, groovyRuntime)
    return URLClassLoader(urls, parent)
}

/** Whether [urls] themselves (not a parent) contain the Groovy SDK. Runs on classpath updates, not on requests. */
private fun carriesGroovySdk(urls: Array<URL>): Boolean {
    if (urls.isEmpty()) return false
    return URLClassLoader(urls, null).use { probe -> probe.findResource(GROOVY_SDK_MARKER) != null }
}

/**
 * The parent of a project loader whose classpath has no Groovy SDK: JDK classes from [platform], Groovy runtime classes
 * from [groovyRuntime], and nothing else. It defines no classes, so it needs no class-loading lock.
 */
private class GroovyRuntimeFallback(
    private val platform: ClassLoader,
    private val groovyRuntime: ClassLoader,
) : ClassLoader("gvy-groovy-runtime-fallback", null) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        val isGroovyRuntime = GROOVY_RUNTIME_PACKAGES.any { name.startsWith(it) }
        return if (isGroovyRuntime) groovyRuntime.loadClass(name) else platform.loadClass(name)
    }

    override fun getResource(name: String): URL? = platform.getResource(name)

    override fun getResources(name: String): Enumeration<URL> = platform.getResources(name)
}
