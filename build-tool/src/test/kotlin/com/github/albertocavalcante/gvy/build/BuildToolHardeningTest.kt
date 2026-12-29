// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import com.github.albertocavalcante.gvy.build.gradle.GradleClasspathEntryModel
import com.github.albertocavalcante.gvy.build.gradle.GradleExecutionModel
import com.github.albertocavalcante.gvy.build.gradle.GradleExecutionProjection
import com.github.albertocavalcante.gvy.build.gradle.GradleModuleCoordinatesModel
import com.github.albertocavalcante.gvy.build.gradle.GradleSourceSetModel
import com.github.albertocavalcante.gvy.build.maven.MavenBuildTool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class BuildToolHardeningTest {

    @Test
    fun `GradleExecutionProjection generation distinguishes entries moved between compile and runtimeClasspath`(
        @TempDir tempDir: Path,
    ) {
        val jarA = Files.write(tempDir.resolve("a.jar"), byteArrayOf())
        val jarB = Files.write(tempDir.resolve("b.jar"), byteArrayOf())
        val root = tempDir.toAbsolutePath().toString()

        val modelOne = fakeExecutionModel(
            buildDirectory = root,
            compile = listOf(jarA.toString(), jarB.toString()),
            runtime = emptyList(),
        )
        val modelTwo = fakeExecutionModel(
            buildDirectory = root,
            compile = listOf(jarA.toString()),
            runtime = listOf(jarB.toString()),
        )

        val genOne = GradleExecutionProjection.project(modelOne).single().generation
        val genTwo = GradleExecutionProjection.project(modelTwo).single().generation

        assertNotEquals(genOne, genTwo, "Moving a JAR between compile and runtimeClasspath must change generation hash")
    }

    @Test
    fun `MavenSourceArtifactResolver rejects path traversal coordinates`(@TempDir tempDir: Path) {
        val resolver = MavenSourceArtifactResolver(cacheDir = tempDir)

        assertThrows<IllegalArgumentException> {
            resolver.getCachePath("com.example", "../escape", "1.0")
        }
        assertThrows<IllegalArgumentException> {
            resolver.getCachePath("com..example", "lib", "1.0")
        }
        assertThrows<IllegalArgumentException> {
            resolver.getCachePath("com.example", "lib", "1.0/../../evil")
        }
    }

    @Test
    fun `MavenBuildTool parseClasspath handles multi-module appended output lines and deduplicates`(
        @TempDir tempDir: Path,
    ) {
        val jarA = Files.write(tempDir.resolve("a.jar"), byteArrayOf())
        val jarB = Files.write(tempDir.resolve("b.jar"), byteArrayOf())
        val content = "$jarA${File.pathSeparator}$jarB\n$jarB${File.pathSeparator}$jarA\n"

        val parsed = MavenBuildTool().parseClasspath(content)

        assertEquals(listOf(jarA, jarB), parsed)
    }

    private fun fakeExecutionModel(
        buildDirectory: String,
        compile: List<String>,
        runtime: List<String>,
    ): GradleExecutionModel = object : GradleExecutionModel {
        override val buildDirectory: String = buildDirectory
        override val enumerationComplete: Boolean = true
        override val targets: List<GradleSourceSetModel> = listOf(
            object : GradleSourceSetModel {
                override val projectDirectory: String = buildDirectory
                override val projectPath: String = ":"
                override val sourceSet: String = "main"
                override val configuration: String = "compileClasspath"
                override val enrichmentConfiguration: String = "compileClasspath"
                override val state: String = "COMPLETE"
                override val executionState: String = "COMPLETE"
                override val sourceRoots: List<String> = emptyList()
                override val sourceFiles: List<String> = emptyList()
                override val inputFiles: List<String> = emptyList()
                override val artifacts: List<GradleClasspathEntryModel> =
                    compile.map { path ->
                        object : GradleClasspathEntryModel {
                            override val path: String = path
                            override val coordinateCandidates: List<GradleModuleCoordinatesModel> = emptyList()
                        }
                    }
                override val runtimeClasspath: List<String> = runtime
                override val runtimeArtifacts: List<GradleClasspathEntryModel> = emptyList()
                override val outputDirectories: List<String> = emptyList()
                override val preparationTask: String = ":classes"
                override val compilerTaskState: String = "NOT_APPLICABLE"
                override val compilerClasspath: List<String> = emptyList()
            },
        )
    }
}
