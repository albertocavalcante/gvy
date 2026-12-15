// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Creates at [home] the files [MavenLauncher.findMavenHome] checks, plus `bin/mvn` and `bin/mvn.cmd`. The jars are
 * not real, so nothing started from this home can run Maven.
 */
internal fun fakeMavenHome(
    home: Path,
    version: String = "3.9.9",
    classworldsJars: List<String> = listOf("plexus-classworlds-2.8.0.jar"),
    withM2Conf: Boolean = true,
): Path {
    val boot = Files.createDirectories(home.resolve("boot"))
    val bin = Files.createDirectories(home.resolve("bin"))
    val lib = Files.createDirectories(home.resolve("lib"))
    for (jar in classworldsJars) {
        boot.resolve(jar).writeText("not a jar")
    }
    if (withM2Conf) {
        bin.resolve("m2.conf").writeText("main is org.apache.maven.cli.MavenCli from plexus.core\n")
    }
    lib.resolve("maven-core-$version.jar").writeText("not a jar")
    bin.resolve("mvn").writeText("#!/bin/sh\nexit 99\n")
    bin.resolve("mvn.cmd").writeText("@echo off\r\nexit /b 99\r\n")
    return home
}

/** The `PATH` value for [directories] on the system [windows] describes. */
internal fun pathValue(windows: Boolean, vararg directories: Path): String =
    directories.joinToString(if (windows) ";" else ":") { it.toString() }

/** The `java` of the JVM running the tests. */
internal fun testJavaExecutable(): Path =
    MavenLauncher.javaExecutable(Path.of(System.getProperty("java.home")), BuildExecutableResolver.isWindows)
