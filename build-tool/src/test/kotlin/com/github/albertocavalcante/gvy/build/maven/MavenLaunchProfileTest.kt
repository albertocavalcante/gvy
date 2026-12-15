// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

private const val BRACED = "\${MAVEN_PROJECTBASEDIR}"
private const val PLAIN = "\$MAVEN_PROJECTBASEDIR"
private const val LAUNCHER = "org.codehaus.plexus.classworlds.launcher.Launcher"
private const val NATIVE_ACCESS = "--enable-native-access=ALL-UNNAMED"
private const val PIPE_MODE = "-Dorg.jline.terminal.exec.redirectPipeCreationMode=native,reflection"

/**
 * The Maven release lines, read from the `mvn`, `mvn.cmd` and `m2.conf` files of the releases named in each test
 * (tags `maven-3.3.9` ... `maven-4.0.0-rc-7`): which line a Maven belongs to, how each line splits `.mvn/jvm.config`,
 * `MAVEN_OPTS` and `MAVEN_ARGS`, the exact command each line gets and the Java it needs.
 */
class MavenLaunchProfileTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var workspace: Path

    /** A base directory with a space: split at it, [baseHead] and [baseTail] are the two halves. */
    private val base = Path.of("work", "my project")
    private val baseHead = base.toString().substringBefore(' ')
    private val baseTail = base.toString().substringAfter(' ')
    private val plainBase = Path.of("work", "project")

    @BeforeEach
    fun createWorkspace() {
        workspace = Files.createDirectories(tempDir.resolve("workspace"))
        Files.createDirectories(workspace.resolve(".mvn"))
    }

    // region profile selection

    private data class Expected(
        val line: MavenReleaseLine,
        val library: NativeLibrary,
        val access: NativeAccess,
        val args: MavenArgsSyntax,
    )

    private fun profileOf(version: String?, conf: String): Expected {
        val profile = MavenLaunchProfile.select(version, conf)
        return Expected(profile.line, profile.nativeLibrary, profile.nativeAccess, profile.mavenArgs)
    }

    @Test
    fun `selects the release line, native library, native access and MAVEN_ARGS syntax per real version`() {
        val maven33 = Expected(
            MavenReleaseLine.MAVEN_3_3,
            NativeLibrary.NONE,
            NativeAccess.NEVER,
            MavenArgsSyntax.IGNORED,
        )
        val maven350 = maven33.copy(line = MavenReleaseLine.MAVEN_3_5)
        val maven35to38 = maven350.copy(library = NativeLibrary.JANSI)
        val maven39 = Expected(
            MavenReleaseLine.MAVEN_3_9,
            NativeLibrary.JANSI,
            NativeAccess.NEVER,
            MavenArgsSyntax.WHITESPACE,
        )
        val maven39Native = maven39.copy(access = NativeAccess.WHEN_SUPPORTED)
        val maven3100 = Expected(
            MavenReleaseLine.MAVEN_3_10,
            NativeLibrary.JLINE_WITH_PIPE_MODE,
            NativeAccess.WHEN_SUPPORTED,
            MavenArgsSyntax.WHITESPACE,
        )
        val maven3101 = Expected(
            MavenReleaseLine.MAVEN_3_10,
            NativeLibrary.NONE,
            NativeAccess.NEVER,
            MavenArgsSyntax.SCRIPT_QUOTES,
        )
        val maven4 = Expected(
            MavenReleaseLine.MAVEN_4,
            NativeLibrary.JLINE,
            NativeAccess.ALWAYS,
            MavenArgsSyntax.WHITESPACE,
        )
        val cases = listOf(
            Triple("3.3.9", MAVEN_3_M2_CONF, maven33),
            Triple("3.5.0", MAVEN_3_M2_CONF, maven350),
            Triple("3.5.1", MAVEN_3_M2_CONF, maven35to38),
            Triple("3.5.4", MAVEN_3_M2_CONF, maven35to38),
            Triple("3.6.3", MAVEN_3_M2_CONF, maven35to38),
            Triple("3.8.9", MAVEN_3_M2_CONF, maven35to38),
            Triple("3.9.0", MAVEN_3_M2_CONF, maven39),
            Triple("3.9.9", MAVEN_3_M2_CONF, maven39),
            Triple("3.9.10", MAVEN_3_M2_CONF, maven39Native),
            Triple("3.9.16", MAVEN_3_M2_CONF, maven39Native),
            Triple("3.10.0", MAVEN_3_M2_CONF, maven3100),
            Triple("3.10.1", MAVEN_3_M2_CONF, maven3101),
            Triple("3.10.3", MAVEN_3_M2_CONF, maven3101),
            Triple("4.0.0-rc-6", MAVEN_4_RC_6_M2_CONF, maven4),
            Triple("4.0.0-rc-7", MAVEN_4_RC_7_M2_CONF, maven4),
        )

        for ((version, conf, expected) in cases) {
            assertEquals(expected, profileOf(version, conf), version)
        }
    }

    @Test
    fun `the m2 conf decides Maven 4 for rc-6 and for rc-7, and a Maven 3 m2 conf does not stop a version 4`() {
        val maven4 = profileOf("4.0.0-rc-7", MAVEN_4_RC_7_M2_CONF)

        // rc-6 names the property; rc-7 names the class and no longer mentions maven.mainClass.
        assertEquals(maven4, profileOf("4.0.0-rc-6", MAVEN_4_RC_6_M2_CONF))
        assertEquals(maven4, profileOf("3.9.9", MAVEN_4_RC_6_M2_CONF))
        assertEquals(maven4, profileOf("3.9.9", MAVEN_4_RC_7_M2_CONF))
        assertEquals(maven4, profileOf(null, MAVEN_4_RC_7_M2_CONF))
        assertEquals(maven4, profileOf("4.0.0-rc-7", MAVEN_3_M2_CONF))
        assertEquals(maven4, profileOf("4.1.0", MAVEN_3_M2_CONF))
    }

    @Test
    fun `either launcher mention in the m2 conf is enough for Maven 4`() {
        val maven4 = profileOf("4.0.0-rc-7", MAVEN_4_RC_7_M2_CONF)

        assertEquals(maven4, profileOf("3.9.9", "main is \${maven.mainClass} from plexus.core\n"))
        assertEquals(maven4, profileOf("3.9.9", "main is org.apache.maven.cling.MavenCling from plexus.core\n"))
    }

    @Test
    fun `an unknown or unparsable version of a Maven 3 is treated as 3_9_0`() {
        val unknown = profileOf("3.9.0", MAVEN_3_M2_CONF)

        assertEquals(MavenReleaseLine.MAVEN_3_9, unknown.line)
        for (version in listOf(null, "", "latest", "snapshot-3.9.9", "3", "x.y.z")) {
            assertEquals(unknown, profileOf(version, MAVEN_3_M2_CONF), "$version")
        }
    }

    @Test
    fun `reads only the leading numbers of a version, and a two-number version has patch 0`() {
        assertEquals(MavenReleaseLine.MAVEN_3_9, profileOf("3.9.9-SNAPSHOT", MAVEN_3_M2_CONF).line)
        assertEquals(NativeAccess.WHEN_SUPPORTED, profileOf("3.9.10-SNAPSHOT", MAVEN_3_M2_CONF).access)
        assertEquals(MavenReleaseLine.MAVEN_3_10, profileOf("3.10", MAVEN_3_M2_CONF).line)
        assertEquals(MavenReleaseLine.MAVEN_3_5, profileOf("3.5", MAVEN_3_M2_CONF).line)
        assertEquals(NativeLibrary.NONE, profileOf("3.5", MAVEN_3_M2_CONF).library)
        assertEquals(MavenReleaseLine.MAVEN_3_3, profileOf("3.4.0", MAVEN_3_M2_CONF).line)
        assertEquals(MavenReleaseLine.MAVEN_3_3, profileOf("2.2.1", MAVEN_3_M2_CONF).line)
    }

    @Test
    fun `each release line names the lowest Java it runs on`() {
        val minimums = MavenReleaseLine.entries.associate { line -> line.displayName to line.minimumJava }

        assertEquals(mapOf("3.3" to 7, "3.5-3.8" to 7, "3.9" to 8, "3.10" to 8, "4.0" to 17), minimums)
    }

    // endregion

    // region .mvn/jvm.config

    private fun profile(version: String): MavenLaunchProfile {
        val conf = if (version.startsWith("4")) MAVEN_4_RC_7_M2_CONF else MAVEN_3_M2_CONF
        return MavenLaunchProfile.select(version, conf)
    }

    private fun jvmConfig(version: String, content: String, windows: Boolean, baseDirectory: Path = base) =
        profile(version).jvmConfigArguments(content, baseDirectory, windows)

    private val ruleAContent =
        "-Da=\"x y\" -Xmx1g\r\n# comment\n\t-Dtab=1\r\n\r\n-Dp=$BRACED/x $PLAIN\n; not a comment\n"

    @Test
    fun `rule A, Maven 3_5_3 to 3_9 on POSIX, splits on white space and nothing else`() {
        val content = ruleAContent
        val expected = ruleAExpected()

        for (version in listOf("3.6.3", "3.9.9", "3.9.16")) {
            assertEquals(expected, jvmConfig(version, content, windows = false), version)
        }
    }

    @Test
    fun `rule A, deliberate deviation, 3_3 and 3_5_0 also separate arguments at a carriage return`() {
        // The scripts before 3.5.3 keep the CR of a CRLF line inside the last argument of the line. We split at it
        // on every release, so a CRLF jvm.config does not put a stray control character into a JVM option.
        for (version in listOf("3.3.9", "3.5.0")) {
            assertEquals(ruleAExpected(), jvmConfig(version, ruleAContent, windows = false), version)
        }
    }

    private fun ruleAExpected(): List<String> {
        return listOf(
            "-Da=\"x",
            "y\"",
            "-Xmx1g",
            "#",
            "comment",
            "-Dtab=1",
            "-Dp=$BRACED/x",
            PLAIN,
            ";",
            "not",
            "a",
            "comment",
        )
    }

    @Test
    fun `rule B, Maven 3_10 on POSIX, replaces the base directory first and then splits, even inside a space`() {
        val content = "-Dlog=$BRACED/log.txt\r\n$PLAIN/x -Da=\"q r\"\n# c\n"

        for (version in listOf("3.10.0", "3.10.3")) {
            val arguments = jvmConfig(version, content, windows = false)

            val expected = listOf(
                "-Dlog=$baseHead",
                "$baseTail/log.txt",
                baseHead,
                "$baseTail/x",
                "-Da=\"q",
                "r\"",
                "#",
                "c",
            )
            assertEquals(expected, arguments, version)
        }
        assertEquals(
            listOf("-Dlog=$plainBase/log.txt"),
            jvmConfig("3.10.3", "-Dlog=$BRACED/log.txt", windows = false, baseDirectory = plainBase),
        )
    }

    @Test
    fun `rule C, Maven 3_3 to 3_9 on Windows, drops empty and semicolon lines and splits like a command line`() {
        val content = "; a comment\r\n-Xmx1g \"-Da=x y\"\r\n\r\n  ;not first\r\n# hash\r\n" +
            "-Dp=C:\\dir\\file -Dq='z w' -Dv=$BRACED -Dw=$PLAIN\r\n"
        val expected = listOf(
            "-Xmx1g",
            "-Da=x y",
            ";not",
            "first",
            "#",
            "hash",
            "-Dp=C:\\dir\\file",
            "-Dq='z",
            "w'",
            "-Dv=$BRACED",
            "-Dw=$PLAIN",
        )

        for (version in listOf("3.3.9", "3.5.0", "3.6.3", "3.9.9", "3.9.16")) {
            assertEquals(expected, jvmConfig(version, content, windows = true), version)
        }
    }

    @Test
    fun `rule D, Maven 3_10 on Windows, is rule C with the base directory replaced in each line`() {
        val content = ";$BRACED is dropped\r\n\"-Dlog=$BRACED\\log\" -Dp=$PLAIN\r\n\r\n-Xmx1g 'x y'\n"

        for (version in listOf("3.10.0", "3.10.3")) {
            val expected = listOf("-Dlog=$base\\log", "-Dp=$baseHead", baseTail, "-Xmx1g", "'x", "y'")

            assertEquals(expected, jvmConfig(version, content, windows = true), version)
        }
    }

    @Test
    fun `rule E, Maven 4 on both systems, gives the parser's result as is, quotes inside it included on purpose`() {
        // The script evaluates the parser's output once more; we use the parser's arguments and expand nothing, so
        // the `say "hi"` below is what Java gets, not what an eval would make of it.
        val content = "# whole line comment\r\n-Xmx1g # trailing\n   -Da=\"x # y\"\n-Db=\"a b\" '-Dc=d e'\n" +
            "-Dtab=a\tb\n-Dq=\"it's\" 'say \"hi\"'\n\n   \n"
        val expected = listOf("-Xmx1g", "-Da=x", "-Db=a b", "-Dc=d e", "-Dtab=a\tb", "-Dq=it's", "say \"hi\"")

        for (windows in listOf(false, true)) {
            assertEquals(expected, jvmConfig("4.0.0-rc-7", content, windows), "windows=$windows")
        }
    }

    @Test
    fun `rule E, Maven 4, drops empty arguments but keeps an empty value`() {
        for (windows in listOf(false, true)) {
            val arguments = jvmConfig("4.0.0-rc-7", "-Dempty=\"\" \"\" ''\n\"\"\n-Dlast\n", windows)

            assertEquals(listOf("-Dempty=", "-Dlast"), arguments, "windows=$windows")
        }
    }

    @Test
    fun `rule E, Maven 4, replaces the base directory before splitting, so a space splits it`() {
        val content = "-Dp=$PLAIN/x $BRACED/y \"-Dq=$BRACED/z\"\n"

        val arguments = jvmConfig("4.0.0-rc-7", content, windows = false)

        val expected = listOf("-Dp=$baseHead", "$baseTail/x", baseHead, "$baseTail/y", "-Dq=$base/z")
        assertEquals(expected, arguments)
    }

    // endregion

    // region MAVEN_OPTS and MAVEN_ARGS

    @Test
    fun `MAVEN_OPTS of Maven 3 on POSIX is split on white space with quotes kept`() {
        val value = "-Da=\"x y\"\t'-Db=1'\n-Dc=a\\ b  "

        for (version in listOf("3.3.9", "3.6.3", "3.9.9", "3.10.3")) {
            val arguments = profile(version).mavenOptsArguments(value, windows = false)

            assertEquals(listOf("-Da=\"x", "y\"", "'-Db=1'", "-Dc=a\\", "b"), arguments, version)
        }
    }

    @Test
    fun `MAVEN_OPTS of Maven 4 on POSIX is split like a shell word list`() {
        val arguments = profile("4.0.0-rc-7").mavenOptsArguments("-Da=\"x y\" '-Db=1 2' -Dc=a\\ b", windows = false)

        assertEquals(listOf("-Da=x y", "-Db=1 2", "-Dc=a b"), arguments)
    }

    @Test
    fun `MAVEN_OPTS on Windows is split like a Windows command line in every line`() {
        val value = "-Da=\"x y\" -Dstore=C:\\certs\\cacerts '-Db=1'"

        for (version in listOf("3.3.9", "3.9.9", "3.10.0", "4.0.0-rc-7")) {
            val arguments = profile(version).mavenOptsArguments(value, windows = true)

            assertEquals(listOf("-Da=x y", "-Dstore=C:\\certs\\cacerts", "'-Db=1'"), arguments, version)
        }
    }

    @Test
    fun `MAVEN_ARGS is not read by Maven 3_3 and 3_5 to 3_8`() {
        for (version in listOf("3.3.9", "3.5.0", "3.5.4", "3.6.3", "3.8.9")) {
            for (windows in listOf(false, true)) {
                assertEquals(emptyList(), profile(version).mavenArgsArguments("-q -B", windows), version)
            }
        }
    }

    @Test
    fun `MAVEN_ARGS of Maven 3_9, 3_10_0 and 4 on POSIX is split on white space with quotes kept`() {
        val value = "-q \"-Da=x y\"\t'-Db=1'\n-Dc=a\\b"

        for (version in listOf("3.9.0", "3.9.16", "3.10.0", "4.0.0-rc-7")) {
            val arguments = profile(version).mavenArgsArguments(value, windows = false)

            assertEquals(listOf("-q", "\"-Da=x", "y\"", "'-Db=1'", "-Dc=a\\b"), arguments, version)
        }
    }

    @Test
    fun `MAVEN_ARGS of Maven 3_10_1 and later on POSIX uses the script's own quote parser`() {
        for (version in listOf("3.10.1", "3.10.3")) {
            val profile = profile(version)
            fun split(value: String) = profile.mavenArgsArguments(value, windows = false)

            val mixed = "-q \"-Da=x y\"\t'-Db=1'\n-Dc=a\\b"
            assertEquals(listOf("-q", "-Da=x y", "-Db=1", "-Dc=a\\b"), split(mixed), version)
            assertEquals(listOf("-q", "", "-Dx"), split("-q \"\" -Dx"), version)
            assertEquals(listOf("-q", "-Da=x y"), split("-q \"-Da=x y"), version)
            assertEquals(listOf("-Dx="), split("-Dx=\""), version)
            assertEquals(listOf("ab cd"), split("a\"b c\"d"), version)
            assertEquals(listOf("it's", "say \"hi\""), split("\"it's\" 'say \"hi\"'"), version)
            assertEquals(listOf("a\r", "b"), split("a\r b"), version)
            assertEquals(emptyList(), split("  \t\n"), version)
        }
    }

    @Test
    fun `MAVEN_ARGS on Windows is split like a Windows command line in every line that reads it`() {
        val value = "-q \"-Da=x y\" -Dp=C:\\dir '-Db=1'"

        for (version in listOf("3.9.9", "3.10.0", "3.10.3", "4.0.0-rc-7")) {
            val arguments = profile(version).mavenArgsArguments(value, windows = true)

            assertEquals(listOf("-q", "-Da=x y", "-Dp=C:\\dir", "'-Db=1'"), arguments, version)
        }
    }

    // endregion

    // region exact commands

    private val directory = Path.of("opt", "maven")
    private val jar = directory.resolve("boot").resolve("plexus-classworlds-2.8.0.jar")
    private val java = Path.of("jdk", "bin", "java")
    private val lib = directory.resolve("lib")

    private fun command(version: String, windows: Boolean, javaMajor: Int?): List<String> {
        val profile = profile(version)
        val options = MavenLaunchOptions(
            javaExecutable = java,
            baseDirectory = plainBase,
            jvmConfigArguments = profile.jvmConfigArguments("-Xmx1g\n-Dj=1\n", plainBase, windows),
            mavenOptsArguments = profile.mavenOptsArguments("-Dopts=1", windows),
            mavenArgsArguments = profile.mavenArgsArguments("-Dargs=1", windows),
            windows = windows,
            javaMajorVersion = javaMajor,
        )
        return MavenLauncher.command(MavenHome(directory, jar, version, profile), options, listOf("-B", "validate"))
    }

    private fun expected(
        jvmOptions: List<String>,
        mainClass: List<String> = emptyList(),
        library: List<String> = emptyList(),
        mavenArgs: List<String> = emptyList(),
    ): List<String> = listOf(java.toString()) + jvmOptions +
        listOf(
            "-classpath",
            jar.toString(),
            "-Dclassworlds.conf=" + directory.resolve("bin").resolve("m2.conf"),
            "-Dmaven.home=$directory",
        ) + mainClass + library +
        listOf("-Dmaven.multiModuleProjectDirectory=$plainBase", LAUNCHER) + mavenArgs + listOf("-B", "validate")

    private val jansi = listOf("-Dlibrary.jansi.path=" + lib.resolve("jansi-native"))
    private val jline = "-Dlibrary.jline.path=" + lib.resolve("jline-native")
    private val plainOptions = listOf("-Xmx1g", "-Dj=1", "-Dopts=1")

    @Test
    fun `command for 3_3_9, which has no native library, native access or MAVEN_ARGS`() {
        for (windows in listOf(false, true)) {
            for (javaMajor in listOf(7, 17, null)) {
                assertEquals(expected(plainOptions), command("3.3.9", windows, javaMajor), "$windows $javaMajor")
            }
        }
    }

    @Test
    fun `command for 3_5_0 has no native library, and 3_6_3 has Jansi`() {
        for (windows in listOf(false, true)) {
            assertEquals(expected(plainOptions), command("3.5.0", windows, 17), "3.5.0 windows=$windows")
            assertEquals(expected(plainOptions, library = jansi), command("3.6.3", windows, 17), "3.6.3 $windows")
        }
    }

    @Test
    fun `command for 3_9_9 has Jansi and MAVEN_ARGS but never native access`() {
        for (windows in listOf(false, true)) {
            val command = command("3.9.9", windows, 17)

            assertEquals(expected(plainOptions, library = jansi, mavenArgs = listOf("-Dargs=1")), command)
        }
    }

    @Test
    fun `command for 3_9_16 puts native access first on POSIX and after jvm config on Windows, for Java 17 only`() {
        val tail = { options: List<String> ->
            expected(options, library = jansi, mavenArgs = listOf("-Dargs=1"))
        }

        assertEquals(tail(listOf(NATIVE_ACCESS) + plainOptions), command("3.9.16", false, 17))
        assertEquals(tail(listOf("-Xmx1g", "-Dj=1", NATIVE_ACCESS, "-Dopts=1")), command("3.9.16", true, 17))
        for (windows in listOf(false, true)) {
            assertEquals(tail(plainOptions), command("3.9.16", windows, 11), "java 11 windows=$windows")
            assertEquals(tail(plainOptions), command("3.9.16", windows, null), "unknown java windows=$windows")
        }
    }

    @Test
    fun `command for 3_10_0 has JLine with the pipe mode and native access for Java 17`() {
        val library = listOf(jline, PIPE_MODE)
        val mavenArgs = listOf("-Dargs=1")

        val posix = expected(listOf(NATIVE_ACCESS) + plainOptions, library = library, mavenArgs = mavenArgs)
        val windowsOptions = listOf("-Xmx1g", "-Dj=1", NATIVE_ACCESS, "-Dopts=1")
        val windows = expected(windowsOptions, library = library, mavenArgs = mavenArgs)
        assertEquals(posix, command("3.10.0", false, 17))
        assertEquals(windows, command("3.10.0", true, 17))
        assertEquals(expected(plainOptions, library = library, mavenArgs = mavenArgs), command("3.10.0", false, 11))
        assertEquals(expected(plainOptions, library = library, mavenArgs = mavenArgs), command("3.10.0", true, null))
    }

    @Test
    fun `command for 3_10_3 has no native library and no native access`() {
        for (windows in listOf(false, true)) {
            for (javaMajor in listOf(11, 17, null)) {
                val expected = expected(plainOptions, mavenArgs = listOf("-Dargs=1"))

                assertEquals(expected, command("3.10.3", windows, javaMajor), "$windows $javaMajor")
            }
        }
    }

    @Test
    fun `command for 4_0_0-rc-7 puts MAVEN_OPTS first and always enables native access on both systems`() {
        for (windows in listOf(false, true)) {
            for (javaMajor in listOf(17, null)) {
                val expected = expected(
                    jvmOptions = listOf("-Dopts=1", "-Xmx1g", "-Dj=1", NATIVE_ACCESS),
                    mainClass = listOf("-Dmaven.mainClass=org.apache.maven.cling.MavenCling"),
                    library = listOf(jline),
                    mavenArgs = listOf("-Dargs=1"),
                )

                assertEquals(expected, command("4.0.0-rc-7", windows, javaMajor), "$windows $javaMajor")
            }
        }
    }

    // endregion

    // region the minimum Java

    private val javaName = if (BuildExecutableResolver.isWindows) "java.exe" else "java"
    private val modes = if (BuildExecutableResolver.isWindows) listOf(true) else listOf(false, true)

    /** A JDK directory whose `release` file says `JAVA_VERSION="<javaVersion>"`, or has none when it is null. */
    private fun jdk(name: String, javaVersion: String?): Path {
        val jdk = Files.createDirectories(tempDir.resolve(name))
        Files.createDirectories(jdk.resolve("bin")).resolve(javaName).writeText("not a JVM")
        if (javaVersion != null) jdk.resolve("release").writeText("IMPLEMENTOR=\"x\"\nJAVA_VERSION=\"$javaVersion\"\n")
        return jdk
    }

    private fun plan(maven: Path, jdk: Path, windows: Boolean): MavenCliPlan {
        val system = MavenCliSystem(
            windows = windows,
            pathValue = pathValue(windows, maven.resolve("bin")),
            environment = mapOf("JAVA_HOME" to jdk.toString()),
        )
        return planMavenCli(workspace, system)
    }

    private fun notice(maven: String, minimum: Int, jdk: Path, found: Int) =
        "Maven $maven needs Java $minimum or later, but ${jdk.resolve("bin").resolve(javaName)} is Java $found: " +
            "Maven was not started. Point JAVA_HOME at Java $minimum or later."

    @Test
    fun `Maven 3_9 is not started on Java 7, and says so`() {
        val maven = fakeMavenHome(tempDir.resolve("maven-3-9"), version = "3.9.9")
        val jdk = jdk("jdk7", "1.7.0_80")
        for (windows in modes) {
            val plan = plan(maven, jdk, windows)

            assertNull(plan.launch)
            assertEquals(listOf(notice("3.9.9", 8, jdk, 7)), plan.notices)
        }
    }

    @Test
    fun `Maven 4 is not started on Java 11, and starts on Java 17`() {
        val maven = fakeMavenHome(tempDir.resolve("maven-4"), version = "4.0.0-rc-7")
        val jdk11 = jdk("jdk11", "11.0.22")
        val jdk17 = jdk("jdk17", "17.0.9")
        for (windows in modes) {
            val tooOld = plan(maven, jdk11, windows)

            assertNull(tooOld.launch)
            assertEquals(listOf(notice("4.0.0-rc-7", 17, jdk11, 11)), tooOld.notices)
            val fine = plan(maven, jdk17, windows)
            assertIs<MavenCliLaunch.Installed>(fine.launch)
            assertEquals(emptyList(), fine.notices)
        }
    }

    @Test
    fun `on Windows the too-old Java notice follows the wrapper notice`() {
        val maven = fakeMavenHome(tempDir.resolve("maven-3-9"), version = "3.9.9")
        workspace.resolve("mvnw.cmd").writeText("@echo off\r\n")
        val jdk = jdk("jdk7", "1.7.0_80")

        val plan = plan(maven, jdk, windows = true)

        assertNull(plan.launch)
        val wrapper = "Maven wrapper is not run on Windows yet: using installed Maven 3.9.9 " +
            "(the wrapper requests an unknown version)."
        assertEquals(listOf(wrapper, notice("3.9.9", 8, jdk, 7)), plan.notices)
    }

    @Test
    fun `an unknown Java version does not stop Maven`() {
        val maven4 = fakeMavenHome(tempDir.resolve("maven-4"), version = "4.0.0-rc-7")
        val withoutRelease = jdk("jdk-no-release", null)
        val garbage = jdk("jdk-garbage", "not a version")
        for (windows in modes) {
            for (jdk in listOf(withoutRelease, garbage)) {
                val plan = plan(maven4, jdk, windows)

                assertIs<MavenCliLaunch.Installed>(plan.launch, "$jdk")
                assertEquals(emptyList(), plan.notices)
            }
        }
    }

    @Test
    fun `each line starts on exactly its minimum Java`() {
        val cases = listOf(
            Triple("3.3.9", 7, "1.7.0_80"),
            Triple("3.6.3", 7, "1.7.0_80"),
            Triple("3.9.9", 8, "1.8.0_392"),
            Triple("3.10.3", 8, "1.8.0_392"),
            Triple("4.0.0-rc-7", 17, "17"),
        )
        for ((version, minimum, javaVersion) in cases) {
            val maven = fakeMavenHome(tempDir.resolve("maven-$version"), version = version)
            val atMinimum = plan(maven, jdk("jdk-at-$version", javaVersion), windows = false)
            val below = jdk("jdk-below-$version", if (minimum == 7) "1.6.0_45" else "${minimum - 1}.0.1")

            assertIs<MavenCliLaunch.Installed>(atMinimum.launch, version)
            assertNull(plan(maven, below, windows = false).launch, version)
        }
    }

    @Test
    fun `the notice names a Maven of unknown version, and the server's own Java when JAVA_HOME is unset`() {
        val unversioned = fakeMavenHome(tempDir.resolve("unversioned"), version = null)
        val serverHome = tempDir.resolve("server-jdk")
        val system = MavenCliSystem(
            windows = false,
            pathValue = pathValue(false, unversioned.resolve("bin")),
            environment = emptyMap(),
            serverJava = ServerJava(serverHome, majorVersion = 7),
        )

        val plan = planMavenCli(workspace, system)

        assertNull(plan.launch)
        val java = serverHome.resolve("bin").resolve(javaName)
        val expected = "Maven of unknown version needs Java 8 or later, but $java is Java 7: Maven was not started. " +
            "Point JAVA_HOME at Java 8 or later."
        assertEquals(listOf(expected), plan.notices)
    }

    // endregion

    // region literal jvm.config notice

    @Test
    fun `decides which literal jvm config kind a content holds, per line`() {
        val comment = "-Xmx1g\n   # comment\n"
        val variable = "-Dp=$BRACED/x\n"
        val plainVariable = "-Dp=$PLAIN\n"
        val both = LiteralJvmConfig.COMMENTS_AND_VARIABLE

        for (version in listOf("3.3.9", "3.6.3", "3.9.9", "3.9.16")) {
            assertEquals(both, profile(version).literalJvmConfig(comment), version)
            assertEquals(both, profile(version).literalJvmConfig(variable), version)
            assertEquals(both, profile(version).literalJvmConfig(plainVariable), version)
            assertNull(profile(version).literalJvmConfig("-Xmx1g\n-Da=#x\n"), version)
        }
        for (version in listOf("3.10.0", "3.10.3")) {
            assertEquals(LiteralJvmConfig.COMMENTS, profile(version).literalJvmConfig(comment), version)
            assertNull(profile(version).literalJvmConfig(variable), version)
            assertNull(profile(version).literalJvmConfig(plainVariable), version)
        }
        for (content in listOf(comment, variable, plainVariable, "")) {
            assertNull(profile("4.0.0-rc-7").literalJvmConfig(content), content)
        }
    }

    private fun jvmConfigFile(): Path = MavenLauncher.baseDirectory(workspace).resolve(".mvn").resolve("jvm.config")

    private fun planWithJvmConfig(version: String?, content: String?, windows: Boolean): MavenCliPlan {
        val maven = fakeMavenHome(tempDir.resolve("maven-${version ?: "unknown"}-${windows}"), version = version)
        if (content != null) jvmConfigFile().writeText(content)
        return plan(maven, jdk("jdk-${windows}", "17.0.9"), windows)
    }

    @Test
    fun `adds one notice, and still launches, for comments or the base directory variable on Maven 3_3 to 3_9`() {
        for (windows in modes) {
            for (content in listOf("# c\n-Xmx1g\n", "-Dp=$BRACED/x\n", "-Dp=$PLAIN\n")) {
                val plan = planWithJvmConfig("3.9.9", content, windows)

                val installed = assertIs<MavenCliLaunch.Installed>(plan.launch)
                assertEquals(content, installed.jvmConfig)
                val expected = "${jvmConfigFile()} has comments or $BRACED, which Maven 3.9.9 passes to Java as " +
                    "arguments; only Maven 4 supports both."
                assertEquals(listOf(expected), plan.notices, content)
            }
        }
    }

    @Test
    fun `Maven 3_10 only gets the notice for comment lines, and names an unknown version`() {
        for (windows in modes) {
            val plan = planWithJvmConfig("3.10.3", "-Xmx1g\n  # note\n", windows)

            assertIs<MavenCliLaunch.Installed>(plan.launch)
            val expected = "${jvmConfigFile()} has comment lines, which Maven 3.10.3 passes to Java as arguments; " +
                "only Maven 4 supports them."
            assertEquals(listOf(expected), plan.notices)
            assertEquals(emptyList(), planWithJvmConfig("3.10.3", "-Dp=$BRACED\n", windows).notices)
        }
        val unknown = planWithJvmConfig(null, "# c\n", windows = false)
        val unknownNotice = "${jvmConfigFile()} has comments or $BRACED, which Maven of unknown version passes to " +
            "Java as arguments; only Maven 4 supports both."
        assertEquals(listOf(unknownNotice), unknown.notices)
    }

    @Test
    fun `no jvm config notice for Maven 4, a clean file or no file`() {
        for (windows in modes) {
            val maven4 = planWithJvmConfig("4.0.0-rc-7", "# c\n-Dp=$BRACED\n", windows)
            assertIs<MavenCliLaunch.Installed>(maven4.launch)
            assertEquals(emptyList(), maven4.notices)
            assertEquals(emptyList(), planWithJvmConfig("3.9.9", "-Xmx1g\n-Da=#x\n", windows).notices)
        }
        Files.deleteIfExists(jvmConfigFile())
        val noFile = planWithJvmConfig("3.9.9", null, windows = false)
        assertEquals(emptyList(), noFile.notices)
        assertNull(assertIs<MavenCliLaunch.Installed>(noFile.launch).jvmConfig)
    }

    // endregion
}
