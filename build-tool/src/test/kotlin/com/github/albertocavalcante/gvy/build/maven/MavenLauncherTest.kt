// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MavenLauncherTest {

    @TempDir
    lateinit var tempDir: Path

    /** The workspace whose files must never count as an installed Maven; its `.mvn` makes it the base directory. */
    private lateinit var workspace: Path

    /** The `PATH` styles this system can express: a POSIX `:` cannot separate paths that carry a drive letter. */
    private val modes = if (BuildExecutableResolver.isWindows) listOf(true) else listOf(false, true)

    private val javaName = if (BuildExecutableResolver.isWindows) "java.exe" else "java"

    @BeforeEach
    fun createWorkspace() {
        workspace = Files.createDirectories(tempDir.resolve("workspace"))
        Files.createDirectories(workspace.resolve(".mvn"))
    }

    @Test
    fun `accepts a complete Maven 3 home`() {
        val home = fakeMavenHome(tempDir.resolve("maven"))
        val realHome = home.toRealPath()
        for (windows in modes) {
            val found = MavenLauncher.findMavenHome(pathValue(windows, home.resolve("bin")), workspace, windows)

            val classworldsJar = realHome.resolve("boot").resolve("plexus-classworlds-2.8.0.jar")
            assertEquals(MavenHome(realHome, classworldsJar, "3.9.9", maven3Profile("3.9.9")), found)
        }
    }

    @Test
    fun `m2 conf, not the jar name, decides Maven 4`() {
        val rc6 = fakeMavenHome(tempDir.resolve("maven-4-rc-6"), version = "4.0.0-rc-6", m2Conf = MAVEN_4_RC_6_M2_CONF)
        val rc7 = fakeMavenHome(tempDir.resolve("maven-4-rc-7"), version = "4.0.0-rc-7")
        val renamed = fakeMavenHome(tempDir.resolve("renamed"), version = "3.9.9", m2Conf = MAVEN_4_RC_7_M2_CONF)
        val unversioned = fakeMavenHome(tempDir.resolve("unversioned"), version = null, m2Conf = MAVEN_4_RC_7_M2_CONF)
        for (windows in modes) {
            for (home in listOf(rc6, rc7, renamed, unversioned)) {
                val found = MavenLauncher.findMavenHome(pathValue(windows, home.resolve("bin")), workspace, windows)

                assertEquals(MavenReleaseLine.MAVEN_4, found?.profile?.line, "$home")
            }
            val rc7Path = pathValue(windows, rc7.resolve("bin"))
            assertEquals("4.0.0-rc-7", MavenLauncher.findMavenHome(rc7Path, workspace, windows)?.version)
        }
    }

    @Test
    fun `a maven-core jar without a version leaves the version unknown`() {
        val unversioned = fakeMavenHome(tempDir.resolve("unversioned"), version = null)
        val unparsable = fakeMavenHome(tempDir.resolve("unparsable"), version = "latest")
        for (windows in modes) {
            for (home in listOf(unversioned, unparsable)) {
                val found = MavenLauncher.findMavenHome(pathValue(windows, home.resolve("bin")), workspace, windows)

                assertEquals(home.toRealPath(), found?.directory)
                assertNull(found?.version)
            }
        }
    }

    @Test
    fun `skips blank and relative entries and anything inside the workspace`() {
        // The workspace itself looks like a Maven home, and holds another one below it.
        fakeMavenHome(workspace, version = "3.1.0")
        val nested = fakeMavenHome(workspace.resolve("tools").resolve("maven"), version = "3.2.0")
        val relativeDecoy = fakeMavenHome(tempDir.resolve("relative-decoy"), version = "3.3.0")
        val wanted = fakeMavenHome(tempDir.resolve("wanted"), version = "3.9.9")
        val relative = relativeToCurrentDirectory(relativeDecoy.resolve("bin"))
        val insideEntries = listOf(workspace.resolve("bin"), nested.resolve("bin"))
        for (windows in modes) {
            for (entry in insideEntries) {
                assertNull(MavenLauncher.findMavenHome(pathValue(windows, entry), workspace, windows), "$entry")
            }
            val separator = if (windows) ";" else ":"
            // A Path is Iterable<Path>: `insideEntries + path` would add its name elements, not the path.
            val directories = insideEntries.plusElement(wanted.resolve("bin"))
            val entries = listOf("", "  ", relative) + directories.map { it.toString() }

            val found = MavenLauncher.findMavenHome(entries.joinToString(separator), workspace, windows)

            assertEquals("3.9.9", found?.version)
        }
    }

    @Test
    fun `nothing under the Maven base directory counts either`() {
        val project = Files.createDirectories(tempDir.resolve("project"))
        Files.createDirectories(project.resolve(".mvn"))
        val module = Files.createDirectories(project.resolve("module"))
        val besideModule = fakeMavenHome(project.resolve("tools").resolve("maven"))
        for (windows in modes) {
            assertNull(MavenLauncher.findMavenHome(pathValue(windows, besideModule.resolve("bin")), module, windows))
        }
    }

    @Test
    fun `rejects an incomplete home and keeps walking`() {
        val noJar = fakeMavenHome(tempDir.resolve("no-jar"), classworldsJars = emptyList())
        val twoJars = fakeMavenHome(
            tempDir.resolve("two-jars"),
            classworldsJars = listOf("plexus-classworlds-2.7.0.jar", "plexus-classworlds-2.8.0.jar"),
        )
        val noConf = fakeMavenHome(tempDir.resolve("no-conf"), m2Conf = null)
        val noCore = fakeMavenHome(tempDir.resolve("no-core"))
        Files.delete(noCore.resolve("lib").resolve("maven-core-3.9.9.jar"))
        val valid = fakeMavenHome(tempDir.resolve("valid"))
        val invalidBins = listOf(noJar, twoJars, noConf, noCore).map { it.resolve("bin") }
        for (windows in modes) {
            for (bin in invalidBins) {
                assertNull(MavenLauncher.findMavenHome(pathValue(windows, bin), workspace, windows), "$bin")
            }

            val path = pathValue(windows, *invalidBins.toTypedArray(), valid.resolve("bin"))

            assertEquals(valid.toRealPath(), MavenLauncher.findMavenHome(path, workspace, windows)?.directory)
        }
    }

    @Test
    fun `accepts jars and m2 conf linked from outside the home, as Debian installs them`() {
        val shared = Files.createDirectories(tempDir.resolve("usr-share-java"))
        shared.resolve("plexus-classworlds2.jar").writeText("not a jar")
        shared.resolve("maven-core.jar").writeText("not a jar")
        val etc = Files.createDirectories(tempDir.resolve("etc-maven"))
        etc.resolve("m2.conf").writeText("main is org.apache.maven.cli.MavenCli from plexus.core\n")
        val home = fakeMavenHome(tempDir.resolve("usr-share-maven"), classworldsJars = emptyList(), m2Conf = null)
        Files.delete(home.resolve("lib").resolve("maven-core-3.9.9.jar"))
        val links = mapOf(
            home.resolve("boot").resolve("plexus-classworlds-2.x.jar") to shared.resolve("plexus-classworlds2.jar"),
            home.resolve("lib").resolve("maven-core-3.8.7.jar") to shared.resolve("maven-core.jar"),
            home.resolve("bin").resolve("m2.conf") to etc.resolve("m2.conf"),
        )
        assumeTrue(links.all { (link, target) -> createSymbolicLink(link, target) }, "no symbolic links here")

        for (windows in modes) {
            val found = MavenLauncher.findMavenHome(pathValue(windows, home.resolve("bin")), workspace, windows)

            val classworldsJar = shared.resolve("plexus-classworlds2.jar").toRealPath()
            assertEquals(MavenHome(home.toRealPath(), classworldsJar, "3.8.7", maven3Profile("3.8.7")), found)
        }
    }

    @Test
    fun `rejects a home whose jar links into the workspace`() {
        val planted = workspace.resolve("plexus-classworlds-2.8.0.jar")
        planted.writeText("not a jar")
        val home = fakeMavenHome(tempDir.resolve("linked"), classworldsJars = emptyList())
        val link = home.resolve("boot").resolve("plexus-classworlds-2.8.0.jar")
        assumeTrue(createSymbolicLink(link, planted), "no symbolic links here")

        for (windows in modes) {
            assertNull(MavenLauncher.findMavenHome(pathValue(windows, home.resolve("bin")), workspace, windows))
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
            val found = MavenLauncher.findMavenHome(pathValue(windows, kegBin), workspace, windows)

            assertEquals(libexec.toRealPath(), found?.directory)
        }

        // Homebrew links bin/mvn from its prefix into the keg: the real path decides the home.
        val prefixBin = Files.createDirectories(tempDir.resolve("prefix").resolve("bin"))
        if (!BuildExecutableResolver.isWindows && createSymbolicLink(prefixBin.resolve("mvn"), kegBin.resolve("mvn"))) {
            val found = MavenLauncher.findMavenHome(pathValue(false, prefixBin), workspace, windows = false)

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
        val home = MavenHome(directory, jar, "3.9.9", maven3Profile("3.9.9"))

        val command = MavenLauncher.command(home, options, listOf("-B", "validate"))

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
    fun `builds the Maven 4 command with native access, its main class and JLine`() {
        val directory = tempDir.resolve("maven")
        val jar = directory.resolve("boot").resolve("plexus-classworlds-2.9.0.jar")
        val java = tempDir.resolve("jdk").resolve("bin").resolve("java")
        val base = tempDir.resolve("project")
        val options = MavenLaunchOptions(java, base, mavenOptsArguments = listOf("-Dopts=1"))
        val profile = MavenLaunchProfile.select("4.0.0-rc-7", MAVEN_4_RC_7_M2_CONF)
        val home = MavenHome(directory, jar, "4.0.0-rc-7", profile)

        val command = MavenLauncher.command(home, options, listOf("-B", "validate"))

        val expected = listOf(
            java.toString(),
            "-Dopts=1",
            "--enable-native-access=ALL-UNNAMED",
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
    }

    @Test
    fun `uses JAVA_HOME only when it is an absolute path to a Java installation`() {
        val jdk = tempDir.resolve("jdk")
        Files.createDirectories(jdk.resolve("bin")).resolve(javaName).writeText("not a JVM")
        val server = tempDir.resolve("server-jdk")
        val serverJava = server.resolve("bin").resolve(javaName)
        val jdkJava = jdk.resolve("bin").resolve(javaName)

        assertEquals(jdkJava, MavenLauncher.javaExecutable(jdk.toString(), server, workspace))
        assertEquals(jdkJava, MavenLauncher.javaExecutable(" \"$jdk\" ", server, workspace))
        assertEquals(serverJava, MavenLauncher.javaExecutable("relative/jdk", server, workspace))
        assertEquals(serverJava, MavenLauncher.javaExecutable(tempDir.resolve("missing").toString(), server, workspace))
        assertEquals(serverJava, MavenLauncher.javaExecutable("", server, workspace))
        assertEquals(serverJava, MavenLauncher.javaExecutable(null, server, workspace))
    }

    @Test
    fun `ignores a JAVA_HOME inside the workspace or its base directory`() {
        val server = tempDir.resolve("server-jdk")
        val serverJava = server.resolve("bin").resolve(javaName)
        val planted = workspace.resolve("jdk")
        Files.createDirectories(planted.resolve("bin")).resolve(javaName).writeText("not a JVM")
        val module = Files.createDirectories(workspace.resolve("module"))

        assertEquals(serverJava, MavenLauncher.javaExecutable(planted.toString(), server, workspace))
        // The module has no .mvn of its own, so the workspace is its Maven base directory.
        assertEquals(serverJava, MavenLauncher.javaExecutable(planted.toString(), server, module))

        val linked = tempDir.resolve("linked-jdk")
        if (createSymbolicLink(linked, planted)) {
            assertEquals(serverJava, MavenLauncher.javaExecutable(linked.toString(), server, workspace))
        }
    }

    @Test
    fun `reads the Java major version from the JAVA_VERSION of a release file`() {
        val cases = mapOf(
            "JAVA_VERSION=\"1.8.0_392\"\n" to 8,
            "JAVA_VERSION=\"17.0.9\"\n" to 17,
            "JAVA_VERSION=\"21\"\n" to 21,
            "JAVA_VERSION=\"22-ea\"\n" to 22,
            "JAVA_VERSION=\"1.7.0_80\"\r\n" to 7,
            "IMPLEMENTOR=\"x\"\nJAVA_VERSION_DATE=\"2024-01-16\"\n  JAVA_VERSION=\"17.0.9\"\nOS_NAME=\"Linux\"\n" to 17,
            "JAVA_VERSION=11.0.2\n" to 11,
            "JAVA_VERSION=\"\"\n" to null,
            "JAVA_VERSION=\"garbage\"\n" to null,
            "JAVA_VERSION=\"1.x\"\n" to null,
            "JAVA_VERSION=\"0\"\n" to null,
            "JAVA_VERSION_DATE=\"2024-01-16\"\n" to null,
            "" to null,
        )

        for ((content, expected) in cases) {
            assertEquals(expected, MavenLauncher.javaMajorVersionOf(content), content)
        }
    }

    @Test
    fun `reads the release file of a Java installation, and treats a missing or unreadable one as unknown`() {
        val jdk = Files.createDirectories(tempDir.resolve("jdk-release"))
        assertNull(MavenLauncher.javaMajorVersion(jdk))

        jdk.resolve("release").writeText("JAVA_VERSION=\"1.8.0_392\"\n")
        assertEquals(8, MavenLauncher.javaMajorVersion(jdk))

        jdk.resolve("release").writeText("JAVA_VERSION=\"21\"\n")
        assertEquals(21, MavenLauncher.javaMajorVersion(jdk))

        jdk.resolve("release").writeBytes(byteArrayOf(0x4A, 0xC3.toByte(), 0x28))
        assertNull(MavenLauncher.javaMajorVersion(jdk))

        jdk.resolve("release").writeText("JAVA_VERSION=\"17\"\n" + "# padding\n".repeat(10_000))
        assertNull(MavenLauncher.javaMajorVersion(jdk))
    }

    @Test
    fun `the Java version of the server's own Java is injected, and a JAVA_HOME one comes from its release file`() {
        val jdk = tempDir.resolve("jdk")
        Files.createDirectories(jdk.resolve("bin")).resolve(javaName).writeText("not a JVM")
        jdk.resolve("release").writeText("JAVA_VERSION=\"11.0.2\"\n")
        val serverHome = tempDir.resolve("server-jdk")
        val server = ServerJava(serverHome, majorVersion = 21)
        val fromJavaHome = MavenCliSystem(environment = mapOf("JAVA_HOME" to jdk.toString()), serverJava = server)
        val fromServer = MavenCliSystem(environment = emptyMap(), serverJava = server)

        assertEquals(11, fromJavaHome.javaMajorVersion(fromJavaHome.javaExecutable(workspace)))
        assertEquals(21, fromServer.javaMajorVersion(fromServer.javaExecutable(workspace)))
        assertEquals(Runtime.version().feature(), ServerJava().majorVersion)
    }

    @Test
    fun `ignores a jvm config that is not UTF-8 or is too large`() {
        val config = workspace.resolve(".mvn").resolve("jvm.config")

        config.writeBytes(byteArrayOf(0x2D, 0xC3.toByte(), 0x28))
        assertNull(MavenLauncher.readJvmConfig(workspace))

        config.writeText("-Xmx1g ".repeat(10_000))
        assertNull(MavenLauncher.readJvmConfig(workspace))

        config.writeText("-Xmx1g\n")
        assertEquals("-Xmx1g\n", MavenLauncher.readJvmConfig(workspace))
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
    fun `launch options combine JAVA_HOME, jvm config, MAVEN_OPTS and MAVEN_ARGS as the release reads them`() {
        workspace.resolve(".mvn").resolve("jvm.config").writeText("-Xmx1g\n")
        val jdk = tempDir.resolve("jdk")
        Files.createDirectories(jdk.resolve("bin")).resolve(javaName).writeText("not a JVM")
        jdk.resolve("release").writeText("JAVA_VERSION=\"11.0.2\"\n")
        val environment = mapOf("JAVA_HOME" to jdk.toString(), "MAVEN_OPTS" to "-Da=1 -Db=2", "MAVEN_ARGS" to "-q")
        val system = MavenCliSystem(windows = false, pathValue = null, environment = environment)
        val home = MavenHome(tempDir.resolve("maven"), tempDir.resolve("jar"), "3.9.9", maven3Profile("3.9.9"))

        val options = system.launchOptions(workspace, home)

        val base = workspace.toAbsolutePath().normalize()
        val java = jdk.resolve("bin").resolve(javaName)
        val expected = MavenLaunchOptions(
            java,
            base,
            listOf("-Xmx1g"),
            listOf("-Da=1", "-Db=2"),
            listOf("-q"),
            windows = false,
            javaMajorVersion = 11,
        )
        assertEquals(expected, options)
        val serverJava = MavenCliSystem(environment = emptyMap()).javaExecutable(workspace)
        assertEquals(Path.of(System.getProperty("java.home")).resolve("bin").resolve(javaName), serverJava)
    }

    @Test
    fun `launch options record the system whose script order applies`() {
        val home = MavenHome(tempDir.resolve("maven"), tempDir.resolve("jar"), "3.9.9", maven3Profile("3.9.9"))

        for (windows in listOf(false, true)) {
            val system = MavenCliSystem(windows = windows, pathValue = null, environment = emptyMap())

            assertEquals(windows, system.launchOptions(workspace, home).windows)
        }
    }

    @Test
    fun `a release that ignores MAVEN_ARGS gets none`() {
        val environment = mapOf("MAVEN_ARGS" to "-q")
        val system = MavenCliSystem(windows = false, pathValue = null, environment = environment)
        val home = MavenHome(tempDir.resolve("maven"), tempDir.resolve("jar"), "3.6.3", maven3Profile("3.6.3"))

        assertEquals(emptyList(), system.launchOptions(workspace, home).mavenArgsArguments)
    }

    /** [target] relative to the test's working directory, or a plain relative path when no such path exists. */
    private fun relativeToCurrentDirectory(target: Path): String {
        val currentDirectory = Path.of("").toAbsolutePath()
        return try {
            currentDirectory.relativize(target).toString()
        } catch (ignored: IllegalArgumentException) {
            "relative-decoy/bin"
        }
    }

    private fun createSymbolicLink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (ignored: IOException) {
        false
    } catch (ignored: UnsupportedOperationException) {
        false
    }

    private fun maven3Profile(version: String): MavenLaunchProfile = MavenLaunchProfile.select(version, MAVEN_3_M2_CONF)
}
