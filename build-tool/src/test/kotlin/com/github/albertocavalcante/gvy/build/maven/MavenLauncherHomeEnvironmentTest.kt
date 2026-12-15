// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The environment fallback of the Maven CLI plan: when `PATH` holds no Maven, `MAVEN_HOME` and then `M2_HOME` name the
 * installed Maven, under the same validation as a `PATH` candidate.
 */
class MavenLauncherHomeEnvironmentTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var workspace: Path

    /** A `PATH` directory without any Maven. */
    private lateinit var emptyBin: Path

    private val modes = if (BuildExecutableResolver.isWindows) listOf(true) else listOf(false, true)

    private val cleanups = mutableListOf<Path>()

    @BeforeEach
    fun createWorkspace() {
        EnvironmentHomeWarnings.reset()
        workspace = Files.createDirectories(tempDir.resolve("workspace"))
        Files.createDirectories(workspace.resolve(".mvn"))
        emptyBin = Files.createDirectories(tempDir.resolve("empty-bin"))
    }

    @AfterEach
    fun removeWhatWasCreatedOutsideTheTempDirectory() {
        val failed = cleanups.filterNot { path -> path.toFile().deleteRecursively() }
        cleanups.clear()
        EnvironmentHomeWarnings.reset()
        assertTrue(failed.isEmpty(), "could not delete $failed")
    }

    private fun plan(
        windows: Boolean,
        environment: Map<String, String>,
        path: List<Path> = listOf(emptyBin),
        root: Path = workspace,
    ): MavenCliPlan {
        val system = MavenCliSystem(
            windows = windows,
            pathValue = pathValue(windows, *path.toTypedArray()),
            environment = environment,
        )
        return planMavenCli(root, system)
    }

    private fun installedHome(plan: MavenCliPlan): MavenHome = assertIs<MavenCliLaunch.Installed>(plan.launch).home

    private fun reason(value: Path): HomeRejection? =
        (MavenLauncher.checkEnvironmentHome(value.toString(), workspace) as? HomeCheck.Rejected)?.reason

    @Test
    fun `a valid MAVEN_HOME is used when PATH has no Maven, without a notice`() {
        val maven = fakeMavenHome(tempDir.resolve("maven"), version = "3.8.9")
        for (windows in modes) {
            val plan = plan(windows, mapOf("MAVEN_HOME" to maven.toString()))

            val home = installedHome(plan)
            assertEquals(maven.toRealPath(), home.directory)
            assertEquals("3.8.9", home.version)
            assertEquals(emptyList(), plan.notices)
        }
    }

    @Test
    fun `PATH wins over a valid MAVEN_HOME`() {
        val onPath = fakeMavenHome(tempDir.resolve("on-path"), version = "3.9.9")
        val fromEnvironment = fakeMavenHome(tempDir.resolve("from-environment"), version = "3.8.9")
        for (windows in modes) {
            val plan = plan(windows, mapOf("MAVEN_HOME" to fromEnvironment.toString()), listOf(onPath.resolve("bin")))

            assertEquals(onPath.toRealPath(), installedHome(plan).directory)
        }
    }

    @Test
    fun `PATH Maven means the environment is not consulted at all`() {
        val onPath = fakeMavenHome(tempDir.resolve("on-path"), version = "3.9.9")
        val invalid = Files.createDirectories(tempDir.resolve("not-maven")).toString()
        for (windows in modes) {
            val plan = plan(windows, mapOf("MAVEN_HOME" to invalid), listOf(onPath.resolve("bin")))

            assertEquals(onPath.toRealPath(), installedHome(plan).directory)
            // A consulted and rejected value would have been recorded as reported.
            assertTrue(EnvironmentHomeWarnings.isNew("MAVEN_HOME", invalid, HomeRejection.NOT_A_MAVEN_HOME))
            EnvironmentHomeWarnings.reset()
        }
    }

    @Test
    fun `MAVEN_HOME wins over M2_HOME, which is used when MAVEN_HOME is unset, blank or invalid`() {
        val first = fakeMavenHome(tempDir.resolve("first"), version = "3.9.9")
        val second = fakeMavenHome(tempDir.resolve("second"), version = "3.8.9")
        val invalid = Files.createDirectories(tempDir.resolve("not-maven"))
        val both = mapOf("MAVEN_HOME" to first.toString(), "M2_HOME" to second.toString())
        for (windows in modes) {
            assertEquals("3.9.9", installedHome(plan(windows, both)).version)
            assertEquals("3.8.9", installedHome(plan(windows, mapOf("M2_HOME" to second.toString()))).version)
            for (skipped in listOf("", "   ", invalid.toString(), tempDir.resolve("missing").toString())) {
                val environment = mapOf("MAVEN_HOME" to skipped, "M2_HOME" to second.toString())

                assertEquals("3.8.9", installedHome(plan(windows, environment)).version, "'$skipped'")
            }
        }
    }

    @Test
    fun `nothing is started without PATH Maven and without a usable environment value`() {
        for (windows in modes) {
            assertNull(plan(windows, emptyMap()).launch)
            assertNull(plan(windows, mapOf("MAVEN_HOME" to "  ", "M2_HOME" to "")).launch)
        }
    }

    @Test
    fun `a value inside the workspace is rejected, and so is one inside the Maven base directory above it`() {
        val inside = fakeMavenHome(workspace.resolve("tools").resolve("maven"))
        val project = Files.createDirectories(tempDir.resolve("project"))
        Files.createDirectories(project.resolve(".mvn"))
        val module = Files.createDirectories(project.resolve("module"))
        val besideModule = fakeMavenHome(project.resolve("tools").resolve("maven"))
        for (windows in modes) {
            assertNull(plan(windows, mapOf("MAVEN_HOME" to inside.toString())).launch)
            assertNull(plan(windows, mapOf("M2_HOME" to besideModule.toString()), root = module).launch)
        }
        assertEquals(HomeRejection.INSIDE_WORKSPACE, reason(inside))
        val check = MavenLauncher.checkEnvironmentHome(besideModule.toString(), module)
        assertEquals(HomeCheck.Rejected(HomeRejection.INSIDE_WORKSPACE), check)
    }

    @Test
    fun `a home outside whose jars link into the workspace is rejected`() {
        val planted = workspace.resolve("planted.jar").also { it.writeText("not a jar") }
        val coreLinked = fakeMavenHome(tempDir.resolve("core-linked"))
        Files.delete(coreLinked.resolve("lib").resolve("maven-core-3.9.9.jar"))
        val classworldsLinked = fakeMavenHome(tempDir.resolve("classworlds-linked"), classworldsJars = emptyList())
        val links = listOf(
            coreLinked.resolve("lib").resolve("maven-core-3.9.9.jar"),
            classworldsLinked.resolve("boot").resolve("plexus-classworlds-2.8.0.jar"),
        )
        assumeTrue(
            links.all { link -> createSymbolicLink(link, planted) },
            "no symbolic links here",
        )

        for (windows in modes) {
            for (home in listOf(coreLinked, classworldsLinked)) {
                assertNull(plan(windows, mapOf("MAVEN_HOME" to home.toString())).launch, "$home")
            }
        }
        assertEquals(HomeRejection.INSIDE_WORKSPACE, reason(coreLinked))
        assertEquals(HomeRejection.INSIDE_WORKSPACE, reason(classworldsLinked))
    }

    @Test
    fun `a relative value is rejected although it names a valid home from the current directory`() {
        // The home is created below `build` in the test JVM's current directory (git-ignored), so that a relative
        // path really resolves to it on every system, whatever drive the temporary directory is on. It is removed
        // afterwards.
        val current = Path.of("").toAbsolutePath()
        val directory = Files.createTempDirectory(Files.createDirectories(current.resolve("build")), "relative-home")
        cleanups.add(directory)
        fakeMavenHome(directory)
        val relative = current.relativize(directory).toString()
        assertFalse(Path.of(relative).isAbsolute)
        assertTrue(Files.isDirectory(Path.of(relative).resolve("boot")), "$relative does not resolve from $current")

        for (windows in modes) {
            assertNull(plan(windows, mapOf("MAVEN_HOME" to relative)).launch)
        }
        assertEquals(
            HomeCheck.Rejected(HomeRejection.NOT_ABSOLUTE),
            MavenLauncher.checkEnvironmentHome(relative, workspace),
        )
    }

    @Test
    fun `a directory that is not a Maven home is rejected`() {
        val noConf = fakeMavenHome(tempDir.resolve("no-conf"), m2Conf = null)
        val twoJars = fakeMavenHome(
            tempDir.resolve("two-jars"),
            classworldsJars = listOf("plexus-classworlds-2.7.0.jar", "plexus-classworlds-2.8.0.jar"),
        )
        val noJars = fakeMavenHome(tempDir.resolve("no-classworlds"), classworldsJars = emptyList())
        val noCore = fakeMavenHome(tempDir.resolve("no-core"))
        Files.delete(noCore.resolve("lib").resolve("maven-core-3.9.9.jar"))
        val confIsDirectory = fakeMavenHome(tempDir.resolve("conf-directory"), m2Conf = null)
        Files.createDirectories(confIsDirectory.resolve("bin").resolve("m2.conf"))
        val confTooLarge = fakeMavenHome(tempDir.resolve("conf-too-large"), m2Conf = "# ".repeat(100_000))
        val aFile = tempDir.resolve("a-file").also { it.writeText("not a directory") }
        val missing = tempDir.resolve("missing")
        val candidates = listOf(noConf, confIsDirectory, confTooLarge, twoJars, noJars, noCore, aFile, missing)

        for (windows in modes) {
            for (candidate in candidates) {
                val plan = plan(windows, mapOf("MAVEN_HOME" to candidate.toString()))

                assertNull(plan.launch, "$candidate")
                assertEquals(emptyList(), plan.notices)
            }
        }
        for (candidate in candidates) {
            assertEquals(HomeRejection.NOT_A_MAVEN_HOME, reason(candidate), "$candidate")
        }
    }

    @Test
    fun `a home directory inside the workspace is rejected on its own, even through a link from outside`() {
        // Only the home directory lies in the workspace: its jars and m2.conf are links to real files outside it, so
        // nothing but the check of the home's own real path can reject it.
        val shared = Files.createDirectories(tempDir.resolve("shared"))
        shared.resolve("plexus-classworlds.jar").writeText("not a jar")
        shared.resolve("maven-core.jar").writeText("not a jar")
        shared.resolve("m2.conf").writeText(MAVEN_3_M2_CONF)
        val insideDirectory = workspace.resolve("tools").resolve("maven")
        val inside = fakeMavenHome(insideDirectory, classworldsJars = emptyList(), m2Conf = null)
        Files.delete(inside.resolve("lib").resolve("maven-core-3.9.9.jar"))
        val links = mapOf(
            inside.resolve("boot").resolve("plexus-classworlds-2.8.0.jar") to shared.resolve("plexus-classworlds.jar"),
            inside.resolve("lib").resolve("maven-core-3.9.9.jar") to shared.resolve("maven-core.jar"),
            inside.resolve("bin").resolve("m2.conf") to shared.resolve("m2.conf"),
            tempDir.resolve("linked-home") to inside,
        )
        assumeTrue(links.all { (link, target) -> createSymbolicLink(link, target) }, "no symbolic links here")

        for (windows in modes) {
            for (value in listOf(inside, tempDir.resolve("linked-home"))) {
                assertNull(plan(windows, mapOf("MAVEN_HOME" to value.toString())).launch, "$value")
            }
        }
        assertEquals(HomeRejection.INSIDE_WORKSPACE, reason(inside))
        assertEquals(HomeRejection.INSIDE_WORKSPACE, reason(tempDir.resolve("linked-home")))
    }

    @Test
    fun `a home whose m2 conf links into the workspace is rejected`() {
        val planted = workspace.resolve("m2.conf").also { it.writeText(MAVEN_3_M2_CONF) }
        val home = fakeMavenHome(tempDir.resolve("conf-linked"), m2Conf = null)
        assumeTrue(createSymbolicLink(home.resolve("bin").resolve("m2.conf"), planted), "no symbolic links here")

        for (windows in modes) {
            assertNull(plan(windows, mapOf("MAVEN_HOME" to home.toString())).launch)
        }
        assertEquals(HomeRejection.INSIDE_WORKSPACE, reason(home))
    }

    @Test
    fun `the value is the home itself, with no libexec derivation, and no mvn script is needed`() {
        val prefix = tempDir.resolve("prefix")
        fakeMavenHome(prefix.resolve("libexec"))
        val withoutScripts = fakeMavenHome(tempDir.resolve("without-scripts"))
        Files.delete(withoutScripts.resolve("bin").resolve("mvn"))
        Files.delete(withoutScripts.resolve("bin").resolve("mvn.cmd"))
        for (windows in modes) {
            assertNull(plan(windows, mapOf("MAVEN_HOME" to prefix.toString())).launch)

            val home = installedHome(plan(windows, mapOf("MAVEN_HOME" to withoutScripts.toString())))

            assertEquals(withoutScripts.toRealPath(), home.directory)
        }
        assertEquals(HomeRejection.NOT_A_MAVEN_HOME, reason(prefix))
    }

    @Test
    fun `a rejection is reported once per variable, value and reason`() {
        val invalid = Files.createDirectories(tempDir.resolve("not-maven"))
        val environment = mapOf("MAVEN_HOME" to invalid.toString())

        plan(windows = false, environment = environment)
        plan(windows = false, environment = environment)

        val notMaven = HomeRejection.NOT_A_MAVEN_HOME
        assertFalse(EnvironmentHomeWarnings.isNew("MAVEN_HOME", invalid.toString(), notMaven))
        assertTrue(EnvironmentHomeWarnings.isNew("M2_HOME", invalid.toString(), notMaven))
        assertFalse(EnvironmentHomeWarnings.isNew("M2_HOME", invalid.toString(), notMaven))
        assertTrue(EnvironmentHomeWarnings.isNew("MAVEN_HOME", invalid.toString(), HomeRejection.NOT_ABSOLUTE))
        assertTrue(EnvironmentHomeWarnings.isNew("MAVEN_HOME", "${invalid}x", notMaven))
        EnvironmentHomeWarnings.reset()
        assertTrue(EnvironmentHomeWarnings.isNew("MAVEN_HOME", invalid.toString(), notMaven))
    }

    @Test
    fun `an unset or blank value is not reported, a rejected one is reported under its reason`() {
        val inside = fakeMavenHome(workspace.resolve("tools").resolve("maven"))
        plan(windows = false, environment = mapOf("MAVEN_HOME" to "  ", "M2_HOME" to inside.toString()))

        assertTrue(EnvironmentHomeWarnings.isNew("MAVEN_HOME", "  ", HomeRejection.NOT_ABSOLUTE))
        assertFalse(EnvironmentHomeWarnings.isNew("M2_HOME", inside.toString(), HomeRejection.INSIDE_WORKSPACE))
        assertTrue(EnvironmentHomeWarnings.isNew("M2_HOME", inside.toString(), HomeRejection.NOT_A_MAVEN_HOME))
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
