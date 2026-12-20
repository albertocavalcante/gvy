// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Jar
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// Keep dependency notices separate: Shadow otherwise drops repeated META-INF/LICENSE paths.
object DependencyNoticeStaging {
    fun stage(
        archives: Collection<File>,
        output: File,
    ) {
        check(!output.exists() || output.deleteRecursively()) { "Cannot clear notice directory: $output" }
        check(output.mkdirs() || output.isDirectory) { "Cannot create notice directory: $output" }
        val index = sortedSetOf<String>()
        for (archive in archives.sortedBy { it.name }) {
            require(archive.isFile && archive.name.endsWith(".jar", ignoreCase = true)) {
                "Unsupported runtime artifact for notice preservation: $archive"
            }
            val digest = MessageDigest.getInstance("SHA-256")
            archive.inputStream().buffered().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            // The content digest distinguishes different artifacts even when their filenames collide.
            val artifact = archive.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            index.add("$artifact/$hash\t${archive.name}\tSHA-256:$hash")
            val seen = mutableSetOf<String>()
            ZipFile(archive).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val parts = entry.name.split('/')
                    val base = parts.last().uppercase(Locale.ROOT)
                    val notice =
                        !base.endsWith(".CLASS") &&
                            (
                                listOf("LICENSE", "LICENCE", "NOTICE", "COPYING", "COPYRIGHT").any {
                                    base == it || base.startsWith("$it.") || base.startsWith("$it-")
                                } ||
                                    parts.dropLast(1).any {
                                        it.equals("licenses", ignoreCase = true) ||
                                            it.equals("license", ignoreCase = true)
                                    }
                            )
                    if (!notice) continue
                    val safePath =
                        parts.none {
                            val isTraversal = it == "." || it == ".."
                            it.isEmpty() || isTraversal || '\\' in it || ':' in it
                        }
                    require(safePath) { "Unsafe notice path in ${archive.name}: ${entry.name}" }
                    check(seen.add(entry.name.lowercase(Locale.ROOT))) {
                        "Duplicate notice path in ${archive.name}: ${entry.name}"
                    }
                    val destination = output.resolve("$artifact/$hash/${entry.name}")
                    check(destination.parentFile.mkdirs() || destination.parentFile.isDirectory)
                    zip.getInputStream(entry).use { input -> destination.outputStream().use { input.copyTo(it) } }
                }
            }
        }
        output.resolve("INDEX.txt").writeText(index.joinToString("\n", postfix = "\n"))
    }
}

abstract class StageDependencyNotices : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val archives: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        DependencyNoticeStaging.stage(archives.files, outputDirectory.get().asFile)
    }
}

abstract class VerifyDependencyNotices : DefaultTask() {
    @TaskAction
    fun verify() {
        val root = temporaryDir.resolve("fixtures")
        check(!root.exists() || root.deleteRecursively())
        check(root.mkdirs())

        fun jar(
            directory: String,
            entries: List<Pair<String, String>>,
        ): File {
            val file = root.resolve("$directory/dependency.jar")
            check(file.parentFile.mkdirs() || file.parentFile.isDirectory)
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((name, contents) in entries) {
                    zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                    zip.write(contents.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            return file
        }

        fun files(directory: File): Map<String, List<Byte>> =
            directory
                .walkTopDown()
                .filter { it.isFile }
                .associate {
                    it.relativeTo(directory).invariantSeparatorsPath to it.readBytes().toList()
                }.toSortedMap()

        fun expectFailure(
            archive: File,
            message: String,
        ) {
            val failure =
                runCatching {
                    DependencyNoticeStaging.stage(listOf(archive), root.resolve("rejected"))
                }.exceptionOrNull()
            check(failure != null && failure.message.orEmpty().contains(message, ignoreCase = true)) {
                "Expected $message failure for ${archive.name}, got $failure"
            }
        }

        val first =
            jar(
                "first",
                listOf("META-INF/LICENSE" to "first", "org/example/NOTICE" to "nested", "LICENSE.class" to "bytecode"),
            )
        val second = jar("second", listOf("META-INF/LICENSE" to "second", "about_files/LICENSE-2.0.txt" to "about"))
        val output = root.resolve("output")
        DependencyNoticeStaging.stage(listOf(first, second), output)
        val snapshot = files(output)
        val licenses =
            snapshot
                .filterKeys { it.endsWith("/META-INF/LICENSE") }
                .values
                .map { it.toByteArray().toString(Charsets.UTF_8) }
                .toSet()
        check(licenses == setOf("first", "second")) { "Matching names must preserve both archives" }
        check(snapshot.keys.any { it.endsWith("/org/example/NOTICE") })
        check(snapshot.keys.any { it.endsWith("/about_files/LICENSE-2.0.txt") })
        check(snapshot.keys.none { it.endsWith("LICENSE.class") })
        val index = output.resolve("INDEX.txt").readLines()
        check(index.size == 2 && index.toSet().size == 2)
        check(
            index.all { line ->
                val fields = line.split('\t')
                fields.size == 3 && fields[1] == "dependency.jar" &&
                    fields[2].startsWith("SHA-256:") && output.resolve(fields[0]).isDirectory
            },
        ) { "The index must identify both namespaced archives" }
        output.resolve("stale").writeText("stale")
        DependencyNoticeStaging.stage(listOf(second, first), output)
        check(snapshot == files(output)) { "Staging must be deterministic and remove stale files" }

        expectFailure(jar("traversal", listOf("../LICENSE" to "unsafe")), "unsafe notice path")
        expectFailure(
            jar("duplicate", listOf("META-INF/LICENSE" to "one", "META-INF/license" to "two")),
            "duplicate notice path",
        )
        val corrupt = root.resolve("corrupt.jar").apply { writeText("not a zip") }
        val failure =
            runCatching { DependencyNoticeStaging.stage(listOf(corrupt), root.resolve("rejected")) }.exceptionOrNull()
        check(failure is java.util.zip.ZipException) { "Corrupt archives must fail: $failure" }
    }
}

abstract class VerifyShadowDependencyNotices : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val archives: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val shadowJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val projectLicense: RegularFileProperty

    @TaskAction
    fun verify() {
        val expected = temporaryDir.resolve("expected-notices")
        DependencyNoticeStaging.stage(archives.files, expected)
        val expectedFiles =
            expected.walkTopDown().filter { it.isFile }.associate {
                "META-INF/third-party/" + it.relativeTo(expected).invariantSeparatorsPath to it
            }
        ZipFile(shadowJar.get().asFile).use { zip ->
            val entries = zip.entries().toList().filterNot { it.isDirectory }
            val notices = entries.filter { it.name.startsWith("META-INF/third-party/") }
            check(notices.map { it.name }.toSet().size == notices.size) { "Duplicate shaded notice entries" }
            val actualPaths = notices.map { it.name }.toSet()
            check(actualPaths == expectedFiles.keys) { "Shaded notice paths differ from runtime inputs" }
            for (entry in notices) {
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                check(bytes.contentEquals(expectedFiles.getValue(entry.name).readBytes())) {
                    "Shaded notice differs: ${entry.name}"
                }
            }
            val projectEntry = zip.getEntry("META-INF/gvy/LICENSE") ?: error("Project license missing from shaded JAR")
            val actualLicense = zip.getInputStream(projectEntry).use { it.readBytes() }
            check(actualLicense.contentEquals(projectLicense.get().asFile.readBytes()))
        }
    }
}

val stageDependencyNotices =
    tasks.register<StageDependencyNotices>("stageDependencyNotices") {
        archives.from(configurations.named("runtimeClasspath"))
        outputDirectory.set(layout.buildDirectory.dir("generated/dependency-notices"))
    }

val verifyDependencyNotices = tasks.register<VerifyDependencyNotices>("verifyDependencyNotices")

plugins.withId("base") {
    tasks.named("check") {
        dependsOn(verifyDependencyNotices)
    }
}

plugins.withId("com.gradleup.shadow") {
    val shadowJarTask = tasks.named<Jar>("shadowJar")
    val projectLicenseFile = rootProject.layout.projectDirectory.file("LICENSE")

    shadowJarTask.configure {
        from(projectLicenseFile) { into("META-INF/gvy") }
        from(stageDependencyNotices) { into("META-INF/third-party") }
    }

    val verifyShadowDependencyNotices =
        tasks.register<VerifyShadowDependencyNotices>("verifyShadowDependencyNotices") {
            archives.from(configurations.named("runtimeClasspath"))
            shadowJar.set(shadowJarTask.flatMap { it.archiveFile })
            projectLicense.set(projectLicenseFile)
        }

    plugins.withId("base") {
        tasks.named("check") {
            dependsOn(verifyShadowDependencyNotices)
        }
    }
}
