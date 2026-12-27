// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.build.ArtifactStamp
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Tests for ConfigurationFingerprint - ensures cache coherency through
 * configuration-aware fingerprinting (Issue #743).
 */
class ConfigurationFingerprintTest {

    @Test
    fun `file identity follows key equality even when the provider prints identical keys`() {
        data class Key(val id: Int) {
            override fun toString() = "opaque"
            override fun hashCode() = 1
        }

        val time = FileTime.fromMillis(1_000)
        fun stamp(key: Key) = ArtifactStamp(3, 1_000, generation = ArtifactStamp.FileGeneration(key, time, time))
        fun fingerprint(stamp: ArtifactStamp) = ConfigurationFingerprint.withStamps("base", listOf(stamp))

        val original = stamp(Key(1))
        assertEquals(fingerprint(original), fingerprint(stamp(Key(1))))
        assertNotEquals(fingerprint(original), fingerprint(stamp(Key(2))))
    }

    @Test
    fun `same configuration produces same fingerprint`() {
        val deps = listOf(Path.of("/lib/a.jar"), Path.of("/lib/b.jar"))
        val sourceRoots = listOf(Path.of("/src/main/groovy"))

        val fp1 = ConfigurationFingerprint.compute(deps, sourceRoots)
        val fp2 = ConfigurationFingerprint.compute(deps, sourceRoots)

        assertEquals(fp1, fp2)
    }

    @Test
    fun `different dependencies produce different fingerprint`() {
        val sourceRoots = listOf(Path.of("/src/main/groovy"))

        val fp1 = ConfigurationFingerprint.compute(
            listOf(Path.of("/lib/a.jar")),
            sourceRoots,
        )
        val fp2 = ConfigurationFingerprint.compute(
            listOf(Path.of("/lib/b.jar")),
            sourceRoots,
        )

        assertNotEquals(fp1, fp2)
    }

    @Test
    fun `different source roots produce different fingerprint`() {
        val deps = listOf(Path.of("/lib/a.jar"))

        val fp1 = ConfigurationFingerprint.compute(
            deps,
            listOf(Path.of("/src/main/groovy")),
        )
        val fp2 = ConfigurationFingerprint.compute(
            deps,
            listOf(Path.of("/src/test/groovy")),
        )

        assertNotEquals(fp1, fp2)
    }

    @Test
    fun `dependency order affects fingerprint`() {
        val sourceRoots = listOf(Path.of("/src/main/groovy"))

        val fp1 = ConfigurationFingerprint.compute(
            listOf(Path.of("/lib/a.jar"), Path.of("/lib/b.jar")),
            sourceRoots,
        )
        val fp2 = ConfigurationFingerprint.compute(
            listOf(Path.of("/lib/b.jar"), Path.of("/lib/a.jar")),
            sourceRoots,
        )

        // Order matters for classpath - different order = different fingerprint
        assertNotEquals(fp1, fp2)
    }

    @Test
    fun `empty configuration produces valid fingerprint`() {
        val fp = ConfigurationFingerprint.compute(emptyList(), emptyList())

        // Should produce a valid SHA-256 hash (64 hex chars)
        assertEquals(64, fp.length)
        assert(fp.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `fingerprint is deterministic across calls`() {
        val deps = listOf(
            Path.of("/home/user/.gradle/caches/modules-2/files-2.1/org.codehaus.groovy/groovy/4.0.0/groovy-4.0.0.jar"),
            Path.of(
                "/home/user/.gradle/caches/modules-2/files-2.1/org.spockframework/spock-core/2.3/spock-core-2.3.jar",
            ),
        )
        val sourceRoots = listOf(
            Path.of("/project/src/main/groovy"),
            Path.of("/project/src/test/groovy"),
        )

        val fingerprints = (1..10).map {
            ConfigurationFingerprint.compute(deps, sourceRoots)
        }

        // All should be identical
        assert(fingerprints.distinct().size == 1)
    }

    @Test
    fun `default imports extend the fingerprint and no imports leave it unchanged`() {
        val base = ConfigurationFingerprint.compute(listOf(Path.of("/lib/a.jar")), emptyList())
        val jenkins = listOf("com.cloudbees.groovy.cps", "hudson.model", "jenkins.model")

        assertEquals(base, ConfigurationFingerprint.withDefaultImports(base, emptyList()))
        assertNotEquals(base, ConfigurationFingerprint.withDefaultImports(base, jenkins))
        assertEquals(
            ConfigurationFingerprint.withDefaultImports(base, jenkins),
            ConfigurationFingerprint.withDefaultImports(base, jenkins.toList()),
        )
        assertNotEquals(
            ConfigurationFingerprint.withDefaultImports(base, jenkins),
            ConfigurationFingerprint.withDefaultImports(base, jenkins.dropLast(1)),
        )
    }
}
