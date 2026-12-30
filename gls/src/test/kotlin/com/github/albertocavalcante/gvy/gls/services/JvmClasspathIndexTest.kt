// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.common.cache.ThreadSafeLRUCache
import com.github.albertocavalcante.gvy.gls.services.ClassFileFixtures.ACC_MODULE
import com.github.albertocavalcante.gvy.gls.services.ClassFileFixtures.ACC_PUBLIC_SUPER
import com.github.albertocavalcante.gvy.gls.services.ClassFileFixtures.ACC_SYNTHETIC
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class JvmClasspathIndexTest {

    @TempDir
    lateinit var tempDir: Path

    private fun jarOf(vararg entries: Pair<String, ByteArray>): Path {
        val jar = Files.createTempFile(tempDir, "lib", ".jar")
        ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return jar
    }

    private fun classOf(name: String, flags: Int = ACC_PUBLIC_SUPER) = ClassFileFixtures.minimal(name, flags)

    private fun index(vararg entries: Path): List<IndexedClass> = JvmClasspathIndex().index(
        entries.map {
            it.toString()
        },
    )

    private fun List<IndexedClass>.names() = map { it.fullName }

    @Test
    fun `indexes JDK classes when classpath entries are provided`() {
        val results = JvmClasspathIndex().index(listOf(tempDir.toString()))

        assertThat(results).anyMatch { it.fullName == "java.lang.String" }
    }

    @Test
    fun `lists JDK nested classes by their own name and includes Object`() {
        val results = JvmClasspathIndex().index(emptyList())

        assertThat(results).contains(
            IndexedClass("Entry", "java.util.Map\$Entry"),
            IndexedClass("Object", "java.lang.Object"),
        )
        assertThat(results.names()).doesNotContain("java.util.ArrayList\$Itr")
    }

    @Test
    fun `indexes the public classes of a jar by simple and qualified name`() {
        val jar = jarOf(
            "demo/Shown.class" to classOf("demo/Shown"),
            "demo/Outer\$Inner.class" to classOf("demo/Outer\$Inner"),
            "demo/Hidden.class" to classOf("demo/Hidden", flags = 0),
            "demo/Generated.class" to classOf("demo/Generated", ACC_PUBLIC_SUPER or ACC_SYNTHETIC),
            "demo/Descriptor.class" to classOf("demo/Descriptor", ACC_PUBLIC_SUPER or ACC_MODULE),
            "demo/Broken.class" to "not a class".toByteArray(),
            "demo/readme.txt" to "text".toByteArray(),
        )

        val results = index(jar)

        assertThat(results).contains(IndexedClass("Shown", "demo.Shown"), IndexedClass("Inner", "demo.Outer\$Inner"))
        assertThat(results.names()).doesNotContain("demo.Hidden", "demo.Generated", "demo.Descriptor", "demo.Broken")
    }

    @Test
    fun `skips entries whose path is not the class's own name`() {
        val jar = jarOf(
            "BOOT-INF/classes/com/acme/Foo.class" to classOf("com/acme/Foo"),
            "classes/x/Bar.class" to classOf("x/Bar"),
            "/x/Baz.class" to classOf("x/Baz"),
            "demo/Liar.class" to classOf("demo/Other"),
            "demo/Honest.class" to classOf("demo/Honest"),
        )

        val names = index(jar).names()

        assertThat(names).contains("demo.Honest")
        assertThat(names).noneMatch { it.startsWith("BOOT-INF") || it.startsWith("classes.") || it.startsWith(".") }
        assertThat(names).doesNotContain("com.acme.Foo", "x.Bar", "x.Baz")
        assertThat(names).doesNotContain("demo.Liar", "demo.Other")
    }

    @Test
    fun `lists classes that only exist under a supported multi-release directory`() {
        val jar = jarOf(
            "META-INF/versions/9/demo/Only9.class" to classOf("demo/Only9"),
            "META-INF/versions/9/module-info.class" to classOf("module-info"),
            "META-INF/versions/99/demo/Future.class" to classOf("demo/Future"),
            "META-INF/versions/9/demo/Liar.class" to classOf("demo/Other"),
            "META-INF/services/demo.Service" to "demo.Impl".toByteArray(),
        )

        val names = index(jar).names()

        assertThat(names).contains("demo.Only9")
        assertThat(names).doesNotContain("demo.Future", "demo.Liar", "module-info")
    }

    @Test
    fun `indexes a class directory by relative path`() {
        val directory = Files.createDirectories(tempDir.resolve("classes/demo"))
        Files.write(directory.resolve("FromDirectory.class"), classOf("demo/FromDirectory"))

        val results = index(tempDir.resolve("classes"))

        assertThat(results).contains(IndexedClass("FromDirectory", "demo.FromDirectory"))
    }

    @Test
    fun `skips an oversized class file without reading it`() {
        val size = (JvmClasspathIndex.MAX_CLASS_FILE_BYTES + 1).toInt()
        val jar = jarOf("demo/Big.class" to ByteArray(size), "demo/Small.class" to classOf("demo/Small"))

        val names = index(jar).names()

        assertThat(names).contains("demo.Small")
        assertThat(names).doesNotContain("demo.Big")
    }

    @Test
    fun `a corrupt archive and a missing entry do not stop the index`() {
        val good = jarOf("demo/Good.class" to classOf("demo/Good"))
        val garbage = Files.write(tempDir.resolve("garbage.jar"), "this is not a zip".toByteArray())
        val truncated = tempDir.resolve("truncated.jar").also {
            Files.write(it, Files.readAllBytes(good).copyOf(Files.size(good).toInt() / 2))
        }
        val missing = tempDir.resolve("missing.jar")

        val results = index(garbage, truncated, missing, good)

        assertThat(results.names()).contains("demo.Good", "java.lang.String")
    }

    @Test
    fun `a corrupt entry inside an archive does not hide its good entries`() {
        val payload = ByteArray(4096) { (it * 31).toByte() } // incompressible enough to be stored deflated
        val jar = jarOf("demo/Rotten.class" to payload, "demo/Good.class" to classOf("demo/Good"))
        val bytes = Files.readAllBytes(jar)
        val start = String(bytes, Charsets.ISO_8859_1).indexOf("demo/Rotten.class") + "demo/Rotten.class".length
        for (i in start until start + 64) bytes[i] = (bytes[i].toInt() xor 0x5A).toByte()
        Files.write(jar, bytes)

        assertThat(index(jar).names()).contains("demo.Good")
    }

    @Test
    fun `a later copy is used when the first copy of a name is unreadable or not public`() {
        val first = jarOf("demo/Dup.class" to "garbage".toByteArray())
        val second = jarOf("demo/Dup.class" to classOf("demo/Dup"))

        assertThat(index(first, second).names()).contains("demo.Dup")
    }

    @Test
    fun `lists each qualified name once with the first usable entry winning`() {
        val first = jarOf("demo/Same.class" to classOf("demo/Same"))
        val second = jarOf("demo/Same.class" to classOf("demo/Same"))

        assertThat(index(first, second).filter { it.fullName == "demo.Same" }).hasSize(1)
    }

    @Test
    fun `skips an entry that does not exist`() {
        assertThat(index(tempDir.resolve("missing.jar")).names()).contains("java.lang.String")
    }

    @Test
    fun `matches class names that are not plain ASCII`() {
        val supplementary = "demo/\uD835\uDD38" // U+1D538, two surrogates in modified UTF-8
        val jar = jarOf(
            "$supplementary.class" to classOf(supplementary),
            "demo/Caf\u00E9.class" to classOf("demo/Caf\u00E9"),
        )

        val names = index(jar).names()

        assertThat(names).contains("demo.\uD835\uDD38", "demo.Caf\u00E9")
    }

    private fun symlinkOrSkip(link: Path, target: Path) {
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "symbolic links are not supported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "symbolic links are not permitted: $e")
        }
    }

    @Test
    fun `indexes a class directory reached through a symbolic link`() {
        val real = Files.createDirectories(tempDir.resolve("real/demo"))
        Files.write(real.resolve("Linked.class"), classOf("demo/Linked"))
        val link = tempDir.resolve("link")
        symlinkOrSkip(link, tempDir.resolve("real"))

        assertThat(index(tempDir.resolve("real")).names()).contains("demo.Linked")
        assertThat(index(link).names()).contains("demo.Linked")
    }

    @Test
    fun `indexes a jar reached through a symbolic link`() {
        val jar = jarOf("demo/Linked.class" to classOf("demo/Linked"))
        val link = tempDir.resolve("linked.jar")
        symlinkOrSkip(link, jar)

        assertThat(index(link).names()).contains("demo.Linked")
    }

    @Test
    fun `a broken symbolic link entry does not stop the index`() {
        val broken = tempDir.resolve("broken")
        symlinkOrSkip(broken, tempDir.resolve("nowhere"))
        val good = jarOf("demo/Good.class" to classOf("demo/Good"))

        assertThat(index(broken, good).names()).contains("demo.Good")
    }

    @Test
    fun `rejects an entry whose path spells the package with dots`() {
        val jar = jarOf(
            "demo.Dotted.class" to classOf("demo/Dotted"),
            "demo/Plain.class" to classOf("demo/Plain"),
            "META-INF/versions/9/demo.Versioned.class" to classOf("demo/Versioned"),
            "demo/Outer\$Nested.class" to classOf("demo/Outer\$Nested"),
        )

        val names = index(jar).names()

        assertThat(names).contains("demo.Plain", "demo.Outer\$Nested")
        assertThat(names).doesNotContain("demo.Dotted", "demo.Versioned")
    }

    @Test
    fun `reuses cached archive scan for unchanged jar and invalidates when jar changes`() {
        val jar = jarOf("demo/First.class" to classOf("demo/First"))
        val misses = mutableListOf<Path>()
        val indexer = JvmClasspathIndex(ThreadSafeLRUCache(JvmClasspathIndex.MAX_CACHED_ARCHIVES)) { misses.add(it) }

        val first = indexer.index(listOf(jar.toString())).names()
        val second = indexer.index(listOf(jar.toString())).names()

        assertThat(first).contains("demo.First")
        assertThat(second).contains("demo.First")
        assertThat(misses).hasSize(1)

        // Rewrite the JAR with a different class and advance its modification time.
        ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
            zip.putNextEntry(ZipEntry("demo/Second.class"))
            zip.write(classOf("demo/Second"))
            zip.closeEntry()
        }
        Files.setLastModifiedTime(jar, FileTime.from(Instant.now().plusSeconds(5)))

        val third = indexer.index(listOf(jar.toString())).names()

        assertThat(third).contains("demo.Second").doesNotContain("demo.First")
        assertThat(misses).hasSize(2)
    }

    @Test
    fun `modifiedUtf8 ASCII fast path matches DataOutputStream writeUTF across ASCII and non-ASCII inputs`() {
        val samples = listOf(
            "",
            "java/lang/String",
            "demo/Outer\$Inner",
            "demo/with\u0000nul",
            "demo/Caf\u00E9",
            "demo/\uD835\uDD38",
            "a".repeat(65_535),
        )
        for (sample in samples) {
            val expected = ByteArrayOutputStream().also { DataOutputStream(it).writeUTF(sample) }.toByteArray()
            val expectedPayload = expected.copyOfRange(2, expected.size)
            assertThat(JvmClasspathIndex.modifiedUtf8(sample)).isEqualTo(expectedPayload)
        }
        assertThat(JvmClasspathIndex.modifiedUtf8("a".repeat(65_536))).isNull()
    }
}
