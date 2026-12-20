// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.Copy
import org.gradle.process.ExecOperations
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import javax.inject.Inject

// Build provenance: which commit (and working-tree state) produced this jar.
// Read through a ValueSource: Gradle evaluates it lazily when the task graph needs it (never at configuration
// time for tasks that don't), and the result is a task input, so the task re-runs only when HEAD or the dirty
// state changes. Same commit + same branch + clean tree gives a byte-identical version.properties; gitBranch is
// deliberately included for humans, so the same commit built on another branch or worktree differs.
abstract class GitProvenanceSource : ValueSource<Map<String, String>, GitProvenanceSource.Params> {
    interface Params : ValueSourceParameters {
        val rootDir: DirectoryProperty
        val baseVersion: Property<String>
        val release: Property<Boolean>
        val fallbackBranch: Property<String>
    }

    @get:Inject
    abstract val execOperations: ExecOperations

    override fun obtain(): Map<String, String> {
        val base = parameters.baseVersion.get()
        val release = parameters.release.get()
        // Kept in the legacy shape: jar file names and `Version.isSnapshot` consumers depend on it.
        val legacyVersion = if (release) base else "$base-SNAPSHOT"
        val sha = trustedHead()
        if (sha == null) {
            return linkedMapOf(
                "version" to legacyVersion,
                "baseVersion" to base,
                "displayVersion" to if (release) base else "$base-dev+unknown",
                "release" to release.toString(),
                "gitSha" to UNKNOWN,
                "gitShaShort" to UNKNOWN,
                "gitDirty" to UNKNOWN,
                "gitDirtyHash" to "",
                "gitBranch" to UNKNOWN,
                "commitTime" to UNKNOWN,
                "buildTime" to "",
            )
        }
        val short = git("rev-parse", "--short=7", "HEAD")?.trim().orEmpty().ifEmpty { sha.take(SHORT_SHA_LENGTH) }
        val untracked =
            git("ls-files", "--others", "--exclude-standard", "-z")
                ?.split('\u0000')
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        // Fixed options so user config (diff.noprefix, external diff, abbrev, renames) cannot change the digest.
        val diff =
            gitBytes(
                "-c",
                "core.abbrev=40",
                "-c",
                "diff.noprefix=false",
                "-c",
                "diff.mnemonicPrefix=false",
                "diff",
                "HEAD",
                "--full-index",
                "--binary",
                "--no-renames",
                "--no-ext-diff",
                "--no-textconv",
                "--no-color",
                "--src-prefix=a/",
                "--dst-prefix=b/",
            ) ?: ByteArray(0)
        val dirty = diff.isNotEmpty() || untracked.isNotEmpty() || !git("status", "--porcelain")?.trim().isNullOrEmpty()
        val commitTime = git("log", "-1", "--format=%cI", "HEAD")?.trim().orEmpty().ifEmpty { UNKNOWN }
        val branch =
            git("rev-parse", "--abbrev-ref", "HEAD")?.trim().orEmpty().let {
                if (it.isEmpty() || it == "HEAD") parameters.fallbackBranch.getOrElse("detached") else it
            }
        val display =
            when {
                release -> base
                dirty -> "$base-dev+g$short.dirty"
                else -> "$base-dev+g$short"
            }
        return linkedMapOf(
            "version" to legacyVersion,
            "baseVersion" to base,
            "displayVersion" to display,
            "release" to release.toString(),
            "gitSha" to sha,
            "gitShaShort" to short,
            "gitDirty" to dirty.toString(),
            "gitDirtyHash" to if (dirty) dirtyHash(diff, untracked) else "",
            "gitBranch" to branch,
            "commitTime" to commitTime,
            // Clean builds stay reproducible (buildTime == commitTime); the task stamps wall-clock when dirty.
            "buildTime" to if (dirty) "" else commitTime,
        )
    }

    /** HEAD of the repository rooted exactly at rootDir, or null (with a warning) when git can't vouch for it. */
    private fun trustedHead(): String? {
        val root =
            parameters.rootDir
                .get()
                .asFile.canonicalFile
        val top =
            git(
                "rev-parse",
                "--show-toplevel",
            )?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it).canonicalFile }
        val sha = git("rev-parse", "HEAD")?.trim().orEmpty()
        val reason =
            when {
                top == null || sha.isEmpty() ->
                    "git is unavailable, this is not a git checkout, or git refused the repository (e.g. dubious ownership)"
                top != root -> "the sources are inside another repository ($top), not their own"
                else -> return sha
            }
        Logging
            .getLogger(
                GitProvenanceSource::class.java,
            ).warn("Git provenance unavailable: $reason; stamping 'unknown'.")
        return null
    }

    private fun dirtyHash(
        diff: ByteArray,
        untracked: List<String>,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(diff)
        val root = parameters.rootDir.get().asFile
        // Hash untracked files by content through git (streamed, any size). The batch form is all-or-nothing and
        // cannot carry names with newlines or a leading quote (git unquotes them), so those names are excluded
        // from it; if the batch call still fails (e.g. an unreadable file), fall back to one call per file.
        val sorted = untracked.sorted()
        val hashable = sorted.filter { '\n' !in it && !it.startsWith("\"") && File(root, it).isFile }
        val batch =
            if (hashable.isEmpty()) {
                emptyList()
            } else {
                gitBytes(
                    "hash-object",
                    "--no-filters",
                    "--stdin-paths",
                    stdin = hashable.joinToString("\n", postfix = "\n").toByteArray(),
                )?.toString(Charsets.UTF_8)
                    ?.lines()
                    ?.filter { it.isNotEmpty() }
            }
        val ids =
            if (batch != null && batch.size == hashable.size && hashable.size == sorted.size) {
                hashable.zip(batch).toMap()
            } else {
                // Includes names the batch form can't carry; unreadable files simply contribute their name.
                sorted
                    .filter { File(root, it).isFile }
                    .mapNotNull { name ->
                        git(
                            "hash-object",
                            "--no-filters",
                            "--",
                            name,
                        )?.trim()?.takeIf { it.isNotEmpty() }?.let { name to it }
                    }.toMap()
            }
        untracked.sorted().forEach { name ->
            digest.update(name.toByteArray())
            digest.update(0)
            digest.update((ids[name] ?: "-").toByteArray())
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(DIRTY_HASH_LENGTH)
    }

    private fun git(vararg args: String): String? = gitBytes(*args)?.toString(Charsets.UTF_8)

    private fun gitBytes(
        vararg args: String,
        stdin: ByteArray? = null,
    ): ByteArray? =
        try {
            val out = ByteArrayOutputStream()
            val result =
                execOperations.exec {
                    commandLine("git", *args)
                    workingDir = parameters.rootDir.get().asFile
                    standardOutput = out
                    errorOutput = ByteArrayOutputStream()
                    if (stdin != null) standardInput = ByteArrayInputStream(stdin)
                    isIgnoreExitValue = true
                }
            if (result.exitValue == 0) out.toByteArray() else null
        } catch (_: Exception) {
            null // git missing (source tarball, minimal container): degrade to "unknown"
        }

    private companion object {
        const val UNKNOWN = "unknown"
        const val SHORT_SHA_LENGTH = 7
        const val DIRTY_HASH_LENGTH = 12
    }
}

val provenanceBaseVersion = rootProject.extensions.extraProperties["baseVersion"] as String

// Generate version properties file for runtime access
val generateVersionProperties =
    tasks.register("generateVersionProperties") {
        description = "Generate version.properties (version + git provenance) for runtime access"
        group = "build"

        val outputDir = layout.buildDirectory.dir("generated/resources")
        val propertiesFile = outputDir.map { it.file("version.properties") }

        val isRelease =
            providers
                .environmentVariable("GITHUB_REF_TYPE")
                .map { it == "tag" }
                .orElse(false)
                .zip(
                    providers.environmentVariable("GITHUB_HEAD_REF").map { it.contains("release-please") }.orElse(false),
                ) { a, b ->
                    a ||
                        b
                }
        val provenance =
            providers.of(GitProvenanceSource::class) {
                parameters.rootDir.set(rootProject.layout.projectDirectory)
                parameters.baseVersion.set(provenanceBaseVersion)
                parameters.release.set(isRelease)
                parameters.fallbackBranch.set(
                    providers
                        .environmentVariable("GITHUB_HEAD_REF")
                        .orElse(providers.environmentVariable("GITHUB_REF_NAME"))
                        .orElse("detached"),
                )
            }
        val ciRunUrl =
            providers
                .environmentVariable("GITHUB_SERVER_URL")
                .zip(
                    providers.environmentVariable("GITHUB_REPOSITORY"),
                ) { server, repo -> "$server/$repo" }
                .zip(providers.environmentVariable("GITHUB_RUN_ID")) { repo, run ->
                    "$repo/actions/runs/$run"
                }

        inputs.property("provenance", provenance)
        inputs.property("ciRunUrl", ciRunUrl.orElse(""))
        outputs.file(propertiesFile)
        // Dirty builds embed wall-clock time, so only clean (reproducible) results may be cached.
        outputs.cacheIf { provenance.get()["gitDirty"] != "true" }

        doLast {
            val props = LinkedHashMap(provenance.get())
            if (props["buildTime"].isNullOrEmpty()) props["buildTime"] = Instant.now().toString()
            ciRunUrl.orNull?.let { props["ciRunUrl"] = it }

            fun escape(value: String) = value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")
            val outFile = propertiesFile.get().asFile
            outFile.parentFile.mkdirs()
            outFile.writeText(props.entries.joinToString("\n", postfix = "\n") { (k, v) -> "$k=${escape(v)}" })
            logger.lifecycle("Generated version.properties: {}", props.entries.joinToString(", ") { (k, v) -> "$k=$v" })
        }
    }

// version.properties changes on every commit and edit, but tests assert against the file they load (and its
// `release` flag), so a cached result can't be wrong; ignoring it keeps unrelated edits from rerunning all tests.
normalization {
    runtimeClasspath {
        ignore("version.properties")
    }
}

// Make processResources depend on version properties generation
plugins.withId("java") {
    tasks.named<Copy>("processResources") {
        dependsOn(generateVersionProperties)
        from(layout.buildDirectory.dir("generated/resources"))
    }
}
