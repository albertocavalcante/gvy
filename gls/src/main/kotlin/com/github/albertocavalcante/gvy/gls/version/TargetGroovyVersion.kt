// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.version

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * The Groovy version Jenkins pipelines and shared libraries run on: the `groovy-all` that Jenkins core bundles.
 * It is the version locked by the Jenkins profile of the Groovy oracle (`kb/JENKINS_ORACLE_TOOLING.md`, the locked
 * `org.codehaus.groovy:groovy-all` row); change both together.
 */
internal const val JENKINS_GROOVY_VERSION = "2.4.21"

/** Where a file's target Groovy version came from, in the order that decides it. */
enum class TargetOrigin(val label: String, val code: String) {
    /** The `groovy.language.version` setting. */
    OVERRIDE("the groovy.language.version setting", "override"),

    /** The file is a Jenkins pipeline or shared-library file, which Jenkins runs on [JENKINS_GROOVY_VERSION]. */
    JENKINS("Jenkins", "jenkins"),

    /** The Groovy jar on the workspace's classpath. */
    DEPENDENCY("the project's Groovy dependency", "dependency"),
}

/**
 * The Groovy version that a file is meant to run on, which is not necessarily the one that parsed it.
 * Only a known target exists: with nothing known there is no [TargetGroovyVersion].
 *
 * @property jenkinsFile Whether the file is a Jenkins pipeline or shared-library file, whatever decided its version:
 *   an override can retarget such a file, and it still belongs to the Jenkins context.
 */
data class TargetGroovyVersion(val version: GroovyVersion, val origin: TargetOrigin, val jenkinsFile: Boolean = false) {
    /** The `major.minor` language level, which is what decides syntax. */
    val level: GroovySyntaxVersion get() = GroovySyntaxVersion(version.major, version.minor)

    /** The version as the user wrote or built it, such as `2.4.21`. */
    val display: String get() = version.raw
}

/** What the resolver found for one file: its [target] (null when unknown or not applicable) and its context. */
data class FileTarget(val target: TargetGroovyVersion?, val jenkinsFile: Boolean, val excluded: Boolean)

/**
 * Picks a file's target: the override, else Jenkins for a pipeline or shared-library file, else the version of the
 * workspace's Groovy dependency. A workspace whose only known version is the runtime fallback has no target, so
 * no check is run and no notice is shown for it.
 *
 * Gradle scripts run on the Groovy that Gradle bundles, so they have no target at all, even with an override. A file
 * outside the workspace [inWorkspace] was not part of the dependency resolution, so only an override or Jenkins
 * applies to it.
 */
class TargetVersionResolver(
    private val selection: () -> GroovyVersionInfo?,
    private val isJenkinsFile: (URI) -> Boolean = { false },
    private val inWorkspace: (URI) -> Boolean = { true },
) {
    fun forFile(uri: URI): TargetGroovyVersion? = resolve(uri).target

    fun resolve(uri: URI): FileTarget {
        if (isGradleScript(uri)) return FileTarget(null, jenkinsFile = false, excluded = true)
        val info = selection()
        val jenkins = isJenkinsFile(uri)
        val target = when {
            info?.source == GroovyVersionSource.OVERRIDE ->
                TargetGroovyVersion(info.version, TargetOrigin.OVERRIDE, jenkins)
            jenkins -> GroovyVersion.parse(JENKINS_GROOVY_VERSION)
                ?.let { TargetGroovyVersion(it, TargetOrigin.JENKINS, jenkinsFile = true) }
            info?.source == GroovyVersionSource.DEPENDENCY && inWorkspace(uri) ->
                TargetGroovyVersion(info.version, TargetOrigin.DEPENDENCY)
            else -> null
        }
        return FileTarget(target, jenkins, excluded = false)
    }
}

/** Gradle build, settings and init scripts, which Gradle runs on its own bundled Groovy. */
internal fun isGradleScript(uri: URI): Boolean {
    val name = uri.path?.substringAfterLast('/') ?: return false
    return name.endsWith(".gradle") || name.endsWith(".gradle.kts")
}

private val BUILD_FILES =
    listOf("build.gradle", "build.gradle.kts", "pom.xml", "settings.gradle", "settings.gradle.kts")
private val BUILD_SOURCE_SETS = setOf("main", "test", "integrationTest", "functionalTest")

/**
 * Whether [uri] is a `.groovy` file under the `src/` of a Jenkins shared library: a `src/` directory, inside one of the
 * [workspaceRoots], whose parent also has a `vars/` directory holding at least one `.groovy` file. The files of
 * `vars/` themselves are matched by the Jenkins file patterns. The standard build source sets (`src/main`,
 * `src/test` ...) beside a build file are a Gradle or Maven project, not a library, even with such a `vars/`.
 */
internal fun isSharedLibrarySource(uri: URI, workspaceRoots: List<Path>): Boolean {
    val path = runCatching { Path.of(uri).toAbsolutePath().normalize() }.getOrNull() ?: return false
    if (path.fileName?.toString()?.endsWith(".groovy") != true) return false
    val roots = workspaceRoots.map { it.toAbsolutePath().normalize() }
    val root = roots.firstOrNull { path.startsWith(it) } ?: return false
    var directory = path.parent
    while (directory != null && directory.startsWith(root)) {
        val library = directory.parent
        if (library != null && isLibrarySrc(path, directory, library, root)) return true
        directory = library
    }
    return false
}

private fun isLibrarySrc(file: Path, src: Path, library: Path, root: Path): Boolean =
    src.fileName?.toString() == "src" && library.startsWith(root) && hasVarsGroovy(library) &&
        !isBuildSourceSet(file, src, library)

private fun hasVarsGroovy(library: Path): Boolean {
    val vars = library.resolve("vars")
    if (!Files.isDirectory(vars)) return false
    return runCatching {
        Files.newDirectoryStream(vars, "*.groovy").use { it.iterator().hasNext() }
    }.getOrDefault(false)
}

private fun isBuildSourceSet(file: Path, src: Path, library: Path): Boolean {
    val first = src.relativize(file).getName(0).toString()
    return first in BUILD_SOURCE_SETS && BUILD_FILES.any { Files.exists(library.resolve(it)) }
}
