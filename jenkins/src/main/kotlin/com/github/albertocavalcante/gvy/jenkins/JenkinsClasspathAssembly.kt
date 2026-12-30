// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.jenkins.metadata.BundledJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.SymbolKind
import com.github.albertocavalcante.gvy.jenkins.metadata.TypedCatalogue
import com.github.albertocavalcante.gvy.jenkins.metadata.TypedSymbol
import com.github.albertocavalcante.gvy.jenkins.metadata.projectGlobals
import com.github.albertocavalcante.gvy.jenkins.metadata.projectSteps
import com.github.albertocavalcante.gvy.jenkins.stubs.JenkinsStubGenerator
import io.github.oshai.kotlinlogging.KLogger
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

private val JENKINS_CORE_JAR_PATTERN = Regex("""^jenkins-core-\d+(\.\d+)*\.jar$""")

/** Subdirectory of the stubs directory holding stubs that are needed even with the real plugins. */
private const val IMPLICIT_STUBS_DIR = "implicit"

/** A Jenkinsfile's compile classpath ([entries]) and the key its scanned metadata is kept under. */
internal class ScopedClasspath(val entries: List<Path>, val scanKey: List<Path>)

/** Publishes a classpath's plugin stub set (returning its directory) and evicts unused sets under a stubs dir. */
internal class PluginStubs(val publish: (Path) -> Path?, val evict: (Path, Path?) -> Unit)

internal fun MutableList<Path>.addProjectDependencies(logger: KLogger, projectDependencies: List<Path>) {
    if (projectDependencies.isEmpty()) return

    addAll(projectDependencies)
    logger.debug { "Added ${projectDependencies.size} project dependencies to Jenkins classpath" }
}

/**
 * A lone ambient Jenkins core does not establish a compiler dependency closure. It can still contribute
 * bytecode metadata, after the explicitly supplied classpath, without entering the compiler's classpath.
 */
internal fun List<Path>.withMetadataCore(logger: KLogger, findLocalJenkinsCore: () -> Path?): List<Path> {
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

internal fun resolveLibrariesToInclude(
    configuration: JenkinsConfiguration,
    libraryResolver: SharedLibraryResolver,
    libraryReferences: List<LibraryReference>,
): List<SharedLibrary> = if (libraryReferences.isEmpty()) {
    configuration.sharedLibraries
} else {
    libraryResolver.resolveAllWithWarnings(libraryReferences).resolved
}

internal fun MutableList<Path>.addLibrariesToClasspath(logger: KLogger, librariesToInclude: List<SharedLibrary>) {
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

internal fun MutableList<Path>.addSharedLibrarySrcDir(logger: KLogger, workspaceRoot: Path) {
    val srcDir = workspaceRoot.resolve("src")
    if (Files.exists(srcDir) && Files.isDirectory(srcDir)) {
        add(srcDir)
        logger.debug { "Added Jenkins Shared Library 'src' directory to classpath: $srcDir" }
    }
}

internal fun MutableList<Path>.addRegisteredPluginJars(logger: KLogger, pluginManager: JenkinsPluginManager) {
    val pluginJars = pluginManager.getRegisteredPluginJars()
    pluginJars.forEach { jar ->
        if (Files.exists(jar) && !contains(jar)) {
            add(jar)
            logger.debug { "Added registered plugin JAR to classpath: $jar" }
        }
    }
}

internal fun MutableList<Path>.tryGenerateStubs(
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

internal fun TypedCatalogue?.orEmptySymbols(): List<TypedSymbol> = this?.symbols.orEmpty()

internal fun TypedCatalogue.symbolIds(): Set<String> = symbols.mapTo(HashSet(symbols.size)) { it.id }

/**
 * Keep every raw contribution. Singular projections retain descriptor precedence and defer scoped
 * or ambiguous GDSL names to contextual resolution.
 */
internal fun withGdsl(metadata: MergedJenkinsMetadata, gdsl: BundledJenkinsMetadata?): MergedJenkinsMetadata {
    if (gdsl == null) return metadata
    val candidates = gdsl.typedCatalogue.orEmptySymbols()
    if (candidates.isEmpty()) return metadata
    val catalogue = metadata.catalogue.withLegacyContributions(candidates)
    val previousIds = metadata.catalogue.symbolIds()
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
