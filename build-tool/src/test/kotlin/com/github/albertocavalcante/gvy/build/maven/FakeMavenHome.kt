// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

private const val MAVEN_3_M2_CONF = "main is org.apache.maven.cli.MavenCli from plexus.core\n"
private const val MAVEN_4_M2_CONF = "main is \${maven.mainClass} from plexus.core\n" +
    "set maven.mainClass default org.apache.maven.cling.MavenCling\n"

/**
 * Creates at [home] the files [MavenLauncher.findMavenHome] checks, plus `bin/mvn` and `bin/mvn.cmd`. A null [version]
 * writes an unversioned `lib/maven-core.jar`. The jars are not real, so nothing started from this home can run Maven.
 */
internal fun fakeMavenHome(
    home: Path,
    version: String? = "3.9.9",
    classworldsJars: List<String> = listOf("plexus-classworlds-2.8.0.jar"),
    withM2Conf: Boolean = true,
    maven4: Boolean = version?.startsWith("4") == true,
): Path {
    val boot = Files.createDirectories(home.resolve("boot"))
    val bin = Files.createDirectories(home.resolve("bin"))
    val lib = Files.createDirectories(home.resolve("lib"))
    for (jar in classworldsJars) {
        boot.resolve(jar).writeText("not a jar")
    }
    if (withM2Conf) {
        bin.resolve("m2.conf").writeText(if (maven4) MAVEN_4_M2_CONF else MAVEN_3_M2_CONF)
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
