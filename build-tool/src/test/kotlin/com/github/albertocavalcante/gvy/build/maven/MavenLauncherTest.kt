// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MavenLauncherTest {

    @TempDir
    lateinit var tempDir: Path

    /** The `PATH` styles this system can express: a POSIX `:` cannot separate paths that carry a drive letter. */
    private val modes = if (BuildExecutableResolver.isWindows) listOf(true) else listOf(false, true)

    @Test
    fun `accepts a complete Maven home`() {
        val home = fakeMavenHome(tempDir.resolve("maven"))
        val realHome = home.toRealPath()
        for (windows in modes) {
            val found = MavenLauncher.findMavenHome(pathValue(windows, home.resolve("bin")), tempDir, windows)

            val classworldsJar = realHome.resolve("boot").resolve("plexus-classworlds-2.8.0.jar")
            assertEquals(MavenHome(realHome, classworldsJar, "3.9.9"), found)
            assertEquals(3, found?.majorVersion)
        }
    }

    @Test
    fun `skips blank and relative entries and the working directory`() {
        val relativeDecoy = fakeMavenHome(tempDir.resolve("relative-decoy"), version = "3.1.0")
        val workingDecoy = fakeMavenHome(tempDir.resolve("working-decoy"), version = "3.2.0")
        val wanted = fakeMavenHome(tempDir.resolve("wanted"), version = "3.9.9")
        val workingDirectory = workingDecoy.resolve("bin")
        val relative = relativeToCurrentDirectory(relativeDecoy.resolve("bin"))
        for (windows in modes) {
            val separator = if (windows) ";" else ":"
            val entries = listOf("", "  ", relative, workingDirectory.toString(), wanted.resolve("bin").toString())

            val found = MavenLauncher.findMavenHome(entries.joinToString(separator), workingDirectory, windows)

            assertEquals("3.9.9", found?.version)
        }
    }

    @Test
    fun `rejects an incomplete home and keeps walking`() {
        val noJar = fakeMavenHome(tempDir.resolve("no-jar"), classworldsJars = emptyList())
        val twoJars = fakeMavenHome(
            tempDir.resolve("two-jars"),
            classworldsJars = listOf("plexus-classworlds-2.7.0.jar", "plexus-classworlds-2.8.0.jar"),
        )
        val noConf = fakeMavenHome(tempDir.resolve("no-conf"), withM2Conf = false)
        val valid = fakeMavenHome(tempDir.resolve("valid"))
        val invalidBins = listOf(noJar, twoJars, noConf).map { it.resolve("bin") }
        for (windows in modes) {
            for (bin in invalidBins) {
                assertNull(MavenLauncher.findMavenHome(pathValue(windows, bin), tempDir, windows), "$bin")
            }

            val path = pathValue(windows, *invalidBins.toTypedArray(), valid.resolve("bin"))

            assertEquals(valid.toRealPath(), MavenLauncher.findMavenHome(path, tempDir, windows)?.directory)
        }
    }

    @Test
    fun `rejects a jar that a symbolic link places outside the home`() {
        val outside = Files.createDirectories(tempDir.resolve("outside")).resolve("plexus-classworlds-2.8.0.jar")
        outside.writeText("not a jar")
        val home = fakeMavenHome(tempDir.resolve("linked"), classworldsJars = emptyList())
        val link = home.resolve("boot").resolve("plexus-classworlds-2.8.0.jar")
        assumeTrue(createSymbolicLink(link, outside), "this system cannot create symbolic links")

        for (windows in modes) {
            assertNull(MavenLauncher.findMavenHome(pathValue(windows, home.resolve("bin")), tempDir, windows))
        }
    }

    @Test
    fun `finds the Homebrew libexec layout`() {
        val keg = tempDir.resolve("Cellar").resolve("maven").resolve("3.9.9")
        val libexec = fakeMavenHome(keg.resolve("libexec"))
        val kegBin = Files.createDirectories(keg.resolve("bin"))
        kegBin.resolve("mvn").writeText("#!/bin/sh\nexit 0\n")
        kegBin.resolve("mvn.cmd").writeText("@echo off\r\n")
        for (windows in modes) {
            val found = MavenLauncher.findMavenHome(pathValue(windows, kegBin), tempDir, windows)

            assertEquals(libexec.toRealPath(), found?.directory)
        }

        // Homebrew links bin/mvn from its prefix into the keg: the real path decides the home.
        val prefixBin = Files.createDirectories(tempDir.resolve("prefix").resolve("bin"))
        if (!BuildExecutableResolver.isWindows && createSymbolicLink(prefixBin.resolve("mvn"), kegBin.resolve("mvn"))) {
            val found = MavenLauncher.findMavenHome(pathValue(false, prefixBin), tempDir, windows = false)

            assertEquals(libexec.toRealPath(), found?.directory)
        }
    }

    @Test
    fun `builds the Maven 3 command in the order of its script`() {
        val directory = tempDir.resolve("maven")
        val jar = directory.resolve("boot").resolve("plexus-classworlds-2.8.0.jar")
        val java = tempDir.resolve("jdk").resolve("bin").resolve("java")
        val base = tempDir.resolve("project")
        val options = MavenLaunchOptions(java, base, listOf("-Xmx1g"), listOf("-Dopts=1"), listOf("-Dargs=1"))

        val command = MavenLauncher.command(MavenHome(directory, jar, "3.9.9"), options, listOf("-B", "validate"))

        val expected = listOf(
            java.toString(),
            "-Xmx1g",
            "-Dopts=1",
            "-classpath",
            jar.toString(),
            "-Dclassworlds.conf=" + directory.resolve("bin").resolve("m2.conf"),
            "-Dmaven.home=$directory",
            "-Dlibrary.jansi.path=" + directory.resolve("lib").resolve("jansi-native"),
            "-Dmaven.multiModuleProjectDirectory=$base",
            "org.codehaus.plexus.classworlds.launcher.Launcher",
            "-Dargs=1",
            "-B",
            "validate",
        )
        assertEquals(expected, command)
    }

    @Test
    fun `builds the Maven 4 command with its main class and JLine`() {
        val directory = tempDir.resolve("maven")
        val jar = directory.resolve("boot").resolve("plexus-classworlds-2.9.0.jar")
        val java = tempDir.resolve("jdk").resolve("bin").resolve("java")
        val base = tempDir.resolve("project")
        val home = MavenHome(directory, jar, "4.0.0-rc-4")

        val command = MavenLauncher.command(home, MavenLaunchOptions(java, base), listOf("-B", "validate"))

        val expected = listOf(
            java.toString(),
            "-classpath",
            jar.toString(),
            "-Dclassworlds.conf=" + directory.resolve("bin").resolve("m2.conf"),
            "-Dmaven.home=$directory",
            "-Dmaven.mainClass=org.apache.maven.cling.MavenCling",
            "-Dlibrary.jline.path=" + directory.resolve("lib").resolve("jline-native"),
            "-Dmaven.multiModuleProjectDirectory=$base",
            "org.codehaus.plexus.classworlds.launcher.Launcher",
            "-B",
            "validate",
        )
        assertEquals(expected, command)
        assertEquals(4, home.majorVersion)
    }

    @Test
    fun `reads jvm config as the script does`() {
        val base = tempDir.resolve("my project")
        val content = "# heap\r\n-Xmx2g   -Xss4m\r\n  # indented comment\r\n" +
            "-Dquoted=\"a b\" '-Dsingle=c d'\r\n" +
            "-Dlog=\${MAVEN_PROJECTBASEDIR}/log.txt\r\n"

        val arguments = MavenLauncher.jvmConfigArguments(content, base, windows = false)

        assertEquals(listOf("-Xmx2g", "-Xss4m", "-Dquoted=a b", "-Dsingle=c d", "-Dlog=$base/log.txt"), arguments)
    }

    @Test
    fun `splits MAVEN_OPTS like a shell word list`() {
        val value = "  -Da=1 -Db=two\\ words \"-Dc=\\\"q\\\"\" '' -Dd='it'\\''s'  "

        val arguments = MavenLauncher.tokenize(value, windows = false)

        assertEquals(listOf("-Da=1", "-Db=two words", "-Dc=\"q\"", "", "-Dd=it's"), arguments)
    }

    @Test
    fun `on Windows a backslash and a single quote are ordinary characters`() {
        val value = "-Dstore=C:\\certs\\cacerts \"-Dname=a b\" -Dq='x'"

        val arguments = MavenLauncher.tokenize(value, windows = true)

        assertEquals(listOf("-Dstore=C:\\certs\\cacerts", "-Dname=a b", "-Dq='x'"), arguments)
    }

    @Test
    fun `the base directory is the nearest ancestor with a mvn directory`() {
        val project = Files.createDirectories(tempDir.resolve("project"))
        val module = Files.createDirectories(project.resolve("module"))
        val ancestorHasMvn = generateSequence(tempDir.toAbsolutePath()) { it.parent }
            .any { Files.isDirectory(it.resolve(".mvn")) }
        if (!ancestorHasMvn) {
            assertEquals(module.toAbsolutePath().normalize(), MavenLauncher.baseDirectory(module))
        }

        Files.createDirectories(project.resolve(".mvn"))

        assertEquals(project.toAbsolutePath().normalize(), MavenLauncher.baseDirectory(module))
        assertNull(MavenLauncher.readJvmConfig(project))
    }

    @Test
    fun `launch options combine jvm config, MAVEN_OPTS and MAVEN_ARGS`() {
        val project = Files.createDirectories(tempDir.resolve("project"))
        Files.createDirectories(project.resolve(".mvn")).resolve("jvm.config").writeText("-Xmx1g\n")
        val java = tempDir.resolve("java")
        val system = MavenCliSystem(
            windows = false,
            pathValue = null,
            environment = mapOf("MAVEN_OPTS" to "-Da=1 -Db=2", "MAVEN_ARGS" to "-q"),
            javaExecutable = java,
        )

        val options = system.launchOptions(project)

        val base = project.toAbsolutePath().normalize()
        assertEquals(MavenLaunchOptions(java, base, listOf("-Xmx1g"), listOf("-Da=1", "-Db=2"), listOf("-q")), options)
        assertEquals("-Xmx1g\n", MavenLauncher.readJvmConfig(project))
    }

    /** [target] relative to the test's working directory, or a plain relative path when no such path exists. */
    private fun relativeToCurrentDirectory(target: Path): String = try {
        Path.of("").toAbsolutePath().relativize(target).toString()
    } catch (ignored: IllegalArgumentException) {
        "relative-decoy/bin"
    }

    private fun createSymbolicLink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (ignored: IOException) {
        false
    } catch (ignored: UnsupportedOperationException) {
        false
    }
}
