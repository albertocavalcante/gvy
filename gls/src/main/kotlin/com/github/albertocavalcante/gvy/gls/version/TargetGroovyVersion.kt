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
enum class TargetOrigin(val label: String) {
    /** The `groovy.language.version` setting. */
    OVERRIDE("the groovy.language.version setting"),

    /** The file is a Jenkins pipeline or shared-library file, which Jenkins runs on [JENKINS_GROOVY_VERSION]. */
    JENKINS("Jenkins"),

    /** The Groovy jar on the workspace's classpath. */
    DEPENDENCY("the project's Groovy dependency"),
}

/**
 * The Groovy version that a file is meant to run on, which is not necessarily the one that parsed it.
 * Only a known target exists: with nothing known there is no [TargetGroovyVersion].
 */
data class TargetGroovyVersion(val version: GroovyVersion, val origin: TargetOrigin) {
    /** The `major.minor` language level, which is what decides syntax. */
    val level: GroovySyntaxVersion get() = GroovySyntaxVersion(version.major, version.minor)

    /** The version as the user wrote or built it, such as `2.4.21`. */
    val display: String get() = version.raw
}

/**
 * Picks a file's target: the override, else Jenkins for a pipeline or shared-library file, else the version of the
 * workspace's Groovy dependency. A workspace whose only known version is the runtime fallback has no target, so
 * no check is run and no notice is shown for it.
 */
class TargetVersionResolver(
    private val selection: () -> GroovyVersionInfo?,
    private val isJenkinsFile: (URI) -> Boolean = { false },
) {
    fun forFile(uri: URI): TargetGroovyVersion? {
        val info = selection()
        if (info?.source ==
            GroovyVersionSource.OVERRIDE
        ) {
            return TargetGroovyVersion(info.version, TargetOrigin.OVERRIDE)
        }
        if (isJenkinsFile(uri)) {
            return GroovyVersion.parse(JENKINS_GROOVY_VERSION)?.let { TargetGroovyVersion(it, TargetOrigin.JENKINS) }
        }
        return info?.takeIf { it.source == GroovyVersionSource.DEPENDENCY }
            ?.let { TargetGroovyVersion(it.version, TargetOrigin.DEPENDENCY) }
    }
}

/**
 * Whether [uri] is a `.groovy` file under the `src/` of a Jenkins shared library: a `src/` directory whose parent
 * also has a `vars/` directory, the library layout (`src/org/acme/Util.groovy` beside `vars/build.groovy`). The
 * files of `vars/` themselves are matched by the Jenkins file patterns. A Gradle or Maven `src/main/groovy` has no
 * `vars/` beside `src/`, so it is never taken for a library.
 */
internal fun isSharedLibrarySource(uri: URI): Boolean {
    val path = runCatching { Path.of(uri) }.getOrNull() ?: return false
    if (path.fileName?.toString()?.endsWith(".groovy") != true) return false
    var directory = path.parent
    while (directory != null) {
        val root = directory.parent
        if (directory.fileName?.toString() == "src" && root != null && Files.isDirectory(root.resolve("vars"))) {
            return true
        }
        directory = root
    }
    return false
}
