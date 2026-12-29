// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/** Qualifies the exact runtime files observed on Gradle classpaths. */
internal object GradleExecutionRuntimeInspector {
    private data class RuntimeScan(
        val identified: MutableList<Pair<Path, String>> = mutableListOf(),
        val cores: MutableList<Path> = mutableListOf(),
    )

    fun inspect(
        classpath: List<Path>,
        artifacts: List<GradleClasspathEntryModel?>?,
        compileClasspath: List<Path>,
    ): GradleExecutionRuntime {
        val scan = RuntimeScan()
        val jarCoreProbeCache = HashMap<Path, Boolean?>()
        val metadata = requireNotNull(artifacts).associateBy { path(requireNotNull(it).path) }
        val failure = classpath.firstNotNullOfOrNull { entry ->
            inspectRuntimeEntry(entry, metadata[entry], scan, jarCoreProbeCache)
        }
        if (failure != null) return failure
        return completeRuntime(scan, compileClasspath, jarCoreProbeCache)
    }

    private fun completeRuntime(
        scan: RuntimeScan,
        compileClasspath: List<Path>,
        jarCoreProbeCache: MutableMap<Path, Boolean?>,
    ): GradleExecutionRuntime {
        val conflicting = scan.cores.size > 1 || scan.identified.map { it.second }.distinct().size > 1
        val core = scan.cores.singleOrNull()
        val version = scan.identified.firstOrNull { it.first == core }?.second
        return when {
            conflicting -> GradleExecutionRuntime.Conflict
            core == null || version == null -> GradleExecutionRuntime.Unknown
            else -> inspectCompileClasspath(compileClasspath, core, jarCoreProbeCache)
                ?: GradleExecutionRuntime.Established(version, scan.identified.map { it.first })
        }
    }

    private fun inspectRuntimeEntry(
        entry: Path,
        metadata: GradleClasspathEntryModel?,
        scan: RuntimeScan,
        jarCoreProbeCache: MutableMap<Path, Boolean?>,
    ): GradleExecutionRuntime? = when {
        containsDirectoryCore(entry) -> GradleExecutionRuntime.Unknown
        !isJar(entry) -> null
        else -> inspectRuntimeJar(entry, metadata, scan, jarCoreProbeCache)
    }

    private fun inspectRuntimeJar(
        entry: Path,
        metadata: GradleClasspathEntryModel?,
        scan: RuntimeScan,
        jarCoreProbeCache: MutableMap<Path, Boolean?>,
    ): GradleExecutionRuntime? {
        val core = probeJarForCore(entry, jarCoreProbeCache) ?: return GradleExecutionRuntime.Unknown
        if (core) scan.cores.add(entry)
        val candidates = metadata?.coordinateCandidates.orEmpty().filterNotNull().filter(::isGroovyModule)
        val candidate = candidates.singleOrNull()
        return when {
            candidates.size > 1 -> GradleExecutionRuntime.Conflict
            core && candidate == null -> GradleExecutionRuntime.Unknown
            else -> recordCandidate(entry, candidate, scan)
        }
    }

    private fun recordCandidate(
        entry: Path,
        candidate: GradleModuleCoordinatesModel?,
        scan: RuntimeScan,
    ): GradleExecutionRuntime? {
        if (candidate != null) scan.identified += entry to requireNotNull(candidate.version)
        return null
    }

    private fun isGroovyModule(coordinates: GradleModuleCoordinatesModel): Boolean =
        coordinates.group in GROOVY_GROUPS &&
            (
                coordinates.module == "groovy" || coordinates.module == "groovy-all" ||
                    coordinates.module?.startsWith("groovy-") == true
                )

    private fun inspectCompileClasspath(
        classpath: List<Path>,
        runtimeCore: Path,
        jarCoreProbeCache: MutableMap<Path, Boolean?>,
    ): GradleExecutionRuntime? = classpath.firstNotNullOfOrNull { entry ->
        inspectCompileEntry(entry, runtimeCore, jarCoreProbeCache)
    }

    private fun inspectCompileEntry(
        entry: Path,
        runtimeCore: Path,
        jarCoreProbeCache: MutableMap<Path, Boolean?>,
    ): GradleExecutionRuntime? = when {
        entry == runtimeCore -> null
        containsDirectoryCore(entry) -> GradleExecutionRuntime.Unknown
        !isJar(entry) -> null
        else -> inspectCompileJar(entry, jarCoreProbeCache)
    }

    private fun inspectCompileJar(
        entry: Path,
        jarCoreProbeCache: MutableMap<Path, Boolean?>,
    ): GradleExecutionRuntime? = when (probeJarForCore(entry, jarCoreProbeCache)) {
        null -> GradleExecutionRuntime.Unknown
        true -> GradleExecutionRuntime.Conflict
        false -> null
    }

    private fun path(value: String?): Path = Path.of(requireNotNull(value)).also { require(it.isAbsolute) }

    private fun containsDirectoryCore(path: Path): Boolean =
        Files.isDirectory(path) && Files.exists(path.resolve(CORE_CLASS))

    private fun isJar(path: Path): Boolean =
        Files.isRegularFile(path) && path.toString().endsWith(".jar", ignoreCase = true)

    private val GROOVY_GROUPS = setOf("org.codehaus.groovy", "org.apache.groovy")
}

private const val CORE_CLASS = "groovy/lang/GroovySystem.class"

private fun probeJarForCore(entry: Path, cache: MutableMap<Path, Boolean?>): Boolean? {
    if (entry in cache) return cache[entry]
    val hasCore = try {
        JarFile(entry.toFile()).use { jar -> jar.getJarEntry(CORE_CLASS) != null }
    } catch (_: java.io.IOException) {
        null
    }
    cache[entry] = hasCore
    return hasCore
}
