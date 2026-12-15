// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/** The `m2.conf` of Maven 3.3.9 to 3.10.3: the main class is named, and `maven.mainClass` never appears. */
internal const val MAVEN_3_M2_CONF = "main is org.apache.maven.cli.MavenCli from plexus.core\n\n" +
    "set maven.home default \${user.home}/m2\n\n[plexus.core]\noptionally \${maven.home}/lib/ext/*.jar\n" +
    "load       \${maven.home}/lib/*.jar\nload       \${maven.home}/conf/logging\n"

/** The `m2.conf` of Maven 4.0.0-rc-3 to rc-6: the main class comes from the `maven.mainClass` property. */
internal const val MAVEN_4_RC_6_M2_CONF = "main is \${maven.mainClass} from plexus.core\n" +
    "set maven.mainClass default org.apache.maven.cling.MavenCling\n\n" +
    "set maven.conf default \${maven.home}/conf\n\n[plexus.core]\nload       \${maven.conf}/logging\n" +
    "load       \${maven.home}/lib/maven-*.jar\nload       \${maven.home}/lib/*.jar\n"

/** The `m2.conf` of Maven 4.0.0-rc-7: the main class is named, and `maven.mainClass` does not appear. */
internal const val MAVEN_4_RC_7_M2_CONF = "main is org.apache.maven.cling.MavenCling from plexus.core\n\n" +
    "set maven.conf default \${maven.home}/conf\nset maven.installation.conf default \${maven.conf}\n\n" +
    "[plexus.core]\nload       \${maven.conf}/logging\nload       \${maven.home}/lib/maven-*.jar\n" +
    "load       \${maven.home}/lib/*.jar\n"

/**
 * Creates at [home] the files [MavenLauncher.findMavenHome] checks, plus `bin/mvn` and `bin/mvn.cmd`. A null [version]
 * writes an unversioned `lib/maven-core.jar`. The jars are not real, so nothing started from this home can run Maven.
 * `bin/m2.conf` is [m2Conf] when given, else the rc-7 form for a [maven4] home and the Maven 3 form otherwise.
 */
internal fun fakeMavenHome(
    home: Path,
    version: String? = "3.9.9",
    classworldsJars: List<String> = listOf("plexus-classworlds-2.8.0.jar"),
    withM2Conf: Boolean = true,
    maven4: Boolean = version?.startsWith("4") == true,
    m2Conf: String? = null,
): Path {
    val boot = Files.createDirectories(home.resolve("boot"))
    val bin = Files.createDirectories(home.resolve("bin"))
    val lib = Files.createDirectories(home.resolve("lib"))
    for (jar in classworldsJars) {
        boot.resolve(jar).writeText("not a jar")
    }
    if (withM2Conf) {
        bin.resolve("m2.conf").writeText(m2Conf ?: if (maven4) MAVEN_4_RC_7_M2_CONF else MAVEN_3_M2_CONF)
    }
    val mavenCore = if (version == null) "maven-core.jar" else "maven-core-$version.jar"
    lib.resolve(mavenCore).writeText("not a jar")
    bin.resolve("mvn").writeText("#!/bin/sh\nexit 99\n")
    bin.resolve("mvn.cmd").writeText("@echo off\r\nexit /b 99\r\n")
    return home
}

/** The `PATH` value for [directories] on the system [windows] describes. */
internal fun pathValue(windows: Boolean, vararg directories: Path): String =
    directories.joinToString(if (windows) ";" else ":") { it.toString() }

/** The `java` of the JVM running the tests, which the Maven CLI uses when `JAVA_HOME` is unset. */
internal fun testJavaExecutable(): Path {
    val name = if (BuildExecutableResolver.isWindows) "java.exe" else "java"
    return Path.of(System.getProperty("java.home")).resolve("bin").resolve(name)
}
