// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Creates a synthetic Maven module for Tooling API model queries, which don't compile fixture sources. */
internal fun writeMavenFixtureModule(repository: Path, group: String, artifact: String, version: String) {
    val directory = Files.createDirectories(
        repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version),
    )
    val jar = directory.resolve("$artifact-$version.jar")
    ZipOutputStream(Files.newOutputStream(jar)).use { output ->
        output.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
        output.write("Manifest-Version: 1.0\n".toByteArray())
        output.closeEntry()
    }
    Files.writeString(
        directory.resolve("$artifact-$version.pom"),
        """
        <project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId>
        <artifactId>$artifact</artifactId><version>$version</version></project>
        """.trimIndent(),
    )
}
