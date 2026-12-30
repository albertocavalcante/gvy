// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BoundedProcessRunner
import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import com.github.albertocavalcante.gvy.build.BuildTool
import com.github.albertocavalcante.gvy.build.DependencyMetadata
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ExecutionDeniedException
import com.github.albertocavalcante.gvy.build.ExecutionGate
import com.github.albertocavalcante.gvy.build.ResolutionCodes
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.build.TestCommand
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import io.github.oshai.kotlinlogging.KotlinLogging
import org.apache.maven.model.Model
import org.apache.maven.model.building.DefaultModelBuilderFactory
import org.apache.maven.model.building.DefaultModelBuildingRequest
import org.apache.maven.model.building.ModelBuildingException
import org.apache.maven.model.building.ModelBuildingRequest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists

class MavenBuildTool(
    /** Whether this session may execute anything; read again at every resolution and command. */
    private val authority: ExecutionAuthoritySource = ExecutionAuthoritySource.UNCONFIGURED,
) : BuildTool {
    private val logger = KotlinLogging.logger {}

    private companion object {
        private const val MAX_REPORTED_UNRESOLVED = 5
    }

    override val name: String = "Maven"

    override fun canHandle(workspaceRoot: Path): Boolean =
        MavenBuildFiles.fileNames.any { fileName -> workspaceRoot.resolve(fileName).exists() }

    override fun createWatcher(
        coroutineScope: kotlinx.coroutines.CoroutineScope,
        onChange: (Path) -> Unit,
    ): com.github.albertocavalcante.gvy.build.BuildToolFileWatcher = MavenBuildFileWatcher(coroutineScope, onChange)

    private val dependencyResolver = MavenDependencyResolver()

    override fun resolve(workspaceRoot: Path, onProgress: ((String) -> Unit)?): WorkspaceResolution {
        ExecutionGate.require(authority.current())
        if (!canHandle(workspaceRoot)) {
            return WorkspaceResolution(emptyList(), emptyList())
        }

        onProgress?.invoke("Resolving Maven dependencies...")
        logger.info { "Resolving Maven dependencies for: $workspaceRoot" }

        val pomPath = workspaceRoot.resolve("pom.xml")

        // Try embedded resolver first (faster, no subprocess)
        val classpath = chooseClasspath(workspaceRoot, tryEmbeddedResolution(pomPath))
        val dependencies = classpath.dependencies

        // Standard Maven layout assumption for now
        val sourceDirs = listOf(
            workspaceRoot.resolve("src/main/java"),
            workspaceRoot.resolve("src/main/groovy"),
            workspaceRoot.resolve("src/test/java"),
            workspaceRoot.resolve("src/test/groovy"),
        ).filter { it.exists() }

        // SPECIAL HANDLING: Jenkins Core Injection
        // If this is a Jenkins project (has Jenkinsfile) and jenkins-core is missing
        // (due to 'provided' scope), explicitly resolve and inject it.
        val finalDependencies = if (workspaceRoot.resolve("Jenkinsfile").exists()) {
            ensureJenkinsCore(dependencies, pomPath)
        } else {
            dependencies
        }

        logger.info { "Resolved ${finalDependencies.size} Maven dependencies" }
        val status = classpath.partialWarning ?: ResolutionStatus.Success
        return WorkspaceResolution(finalDependencies, sourceDirs, status, notices = classpath.notices)
    }

    /** The classpath to use, the warning when it is partial, and the notices of the CLI fallback when it ran. */
    private class MavenClasspath(
        val dependencies: List<Path>,
        val partialWarning: ResolutionStatus? = null,
        val notices: List<String> = emptyList(),
    )

    private fun chooseClasspath(workspaceRoot: Path, embedded: MavenResolutionResult): MavenClasspath {
        val embeddedDeps = embedded.dependencies
        return when {
            embeddedDeps.isEmpty() -> {
                // Fallback to CLI-based resolution
                logger.info { "Embedded resolution returned no results, falling back to CLI" }
                val cli = resolveViaCliWithNotices(workspaceRoot)
                MavenClasspath(cli.classpath, notices = cli.notices)
            }
            embedded.isPartial -> {
                // The embedded session ignores settings.xml mirrors/credentials/proxies; real Maven may resolve
                // what it could not. A non-empty CLI result means mvn exited 0, i.e. the classpath is complete.
                logger.info { "Embedded resolution was partial, trying CLI for a complete classpath" }
                val cli = resolveViaCliWithNotices(workspaceRoot)
                if (cli.classpath.isNotEmpty()) {
                    MavenClasspath(cli.classpath, notices = cli.notices)
                } else {
                    MavenClasspath(embeddedDeps, partialStatus(embedded), cli.notices)
                }
            }
            else -> MavenClasspath(embeddedDeps)
        }
    }

    private fun partialStatus(embedded: MavenResolutionResult): ResolutionStatus {
        val shown = embedded.unresolved.take(MAX_REPORTED_UNRESOLVED).joinToString()
        val more = embedded.unresolved.size - MAX_REPORTED_UNRESOLVED
        return ResolutionStatus.Warning(
            ResolutionCodes.DEPENDENCY_RESOLUTION_FAILED,
            "Partial Maven classpath; unresolved: $shown" + if (more > 0) " (and $more more)" else "",
        )
    }

    private fun ensureJenkinsCore(dependencies: List<Path>, pomPath: Path): List<Path> {
        val hasJenkinsCore = dependencies.any {
            val name = it.fileName.toString()
            name.startsWith("jenkins-core-") && name.endsWith(".jar")
        }

        if (hasJenkinsCore) {
            logger.debug { "jenkins-core already present in dependencies" }
            return dependencies
        }

        logger.info { "Jenkinsfile detected but jenkins-core missing (likely 'provided' scope). Attempting injection." }

        // Use repos from POM for resolution
        val model = runCatching {
            val factory = org.apache.maven.model.building.DefaultModelBuilderFactory()
            val request = org.apache.maven.model.building.DefaultModelBuildingRequest().apply {
                pomFile = pomPath.toFile()
                validationLevel = org.apache.maven.model.building.ModelBuildingRequest.VALIDATION_LEVEL_MINIMAL
            }
            factory.newInstance().build(request).effectiveModel
        }.onFailure { throwable ->
            if (throwable is Error) throw throwable
            logger.debug(throwable) { "Failed to build Maven model for Jenkins core injection; skipping injection" }
        }.getOrNull()

        val repositories = if (model != null) dependencyResolver.getRemoteRepositories(model) else emptyList()

        // Try to determine jenkins-core version from POM
        val jenkinsVersionFromPom = model?.let { m ->
            // Check dependencyManagement section first
            val fromDepMgmt = m.dependencyManagement?.dependencies?.find {
                it.groupId == "org.jenkins-ci.main" && it.artifactId == "jenkins-core"
            }?.version
            // Fall back to jenkins.version property
            fromDepMgmt ?: m.properties?.getProperty("jenkins.version")
        }

        val jenkinsVersion = jenkinsVersionFromPom ?: "2.440.1" // Fallback to LTS baseline
        logger.info { "Attempting to inject jenkins-core version: $jenkinsVersion" }

        // Resolve the artifact using the determined version
        val jenkinsCore = dependencyResolver.resolveArtifact(
            groupId = "org.jenkins-ci.main",
            artifactId = "jenkins-core",
            version = jenkinsVersion,
            repositories = repositories,
        )

        return if (jenkinsCore != null) {
            logger.info { "Injected jenkins-core support: $jenkinsCore" }
            dependencies + jenkinsCore
        } else {
            logger.warn { "Failed to inject jenkins-core; some Jenkins symbols may be unresolved" }
            dependencies
        }
    }

    private fun tryEmbeddedResolution(pomPath: Path): MavenResolutionResult =
        runCatching { dependencyResolver.resolveDetailed(pomPath) }
            .onFailure { throwable ->
                if (throwable is Error) throw throwable
                logger.warn(throwable) { "Embedded Maven resolution failed, will try CLI fallback" }
            }
            .getOrDefault(MavenResolutionResult.EMPTY)

    internal fun resolveViaCli(
        workspaceRoot: Path,
        createTempFile: () -> Path = { Files.createTempFile("mvn-classpath", ".txt") },
        deleteFile: (Path) -> Unit = { Files.deleteIfExists(it) },
    ): List<Path> = resolveViaCliWithNotices(workspaceRoot, MavenCliSystem(), createTempFile, deleteFile).classpath

    /**
     * Runs `dependency:build-classpath` with the Maven that [planMavenCli] chooses for [system], and returns the
     * classpath with the plan's notices. When no Maven may be started, nothing runs and the classpath is empty.
     */
    internal fun resolveViaCliWithNotices(
        workspaceRoot: Path,
        system: MavenCliSystem = MavenCliSystem(),
        createTempFile: () -> Path = { Files.createTempFile("mvn-classpath", ".txt") },
        deleteFile: (Path) -> Unit = { Files.deleteIfExists(it) },
    ): MavenCliResult {
        val plan = planSafely(workspaceRoot, system) ?: return MavenCliResult(emptyList(), emptyList())
        val launch = plan.launch
        val classpath = if (launch == null) {
            logger.error { "Failed to resolve Maven dependencies via CLI: no Maven could be started" }
            emptyList<Path>()
        } else {
            runMavenCli(workspaceRoot, launch, system, createTempFile, deleteFile)
        }
        return MavenCliResult(classpath, plan.notices)
    }

    /** The CLI plan, or null after logging when planning fails: a planning failure must not fail the resolution. */
    private fun planSafely(workspaceRoot: Path, system: MavenCliSystem): MavenCliPlan? =
        runCatching { planMavenCli(workspaceRoot, system) }
            .onFailure { throwable ->
                if (throwable is Error) throw throwable
                logger.error(throwable) { "Failed to plan Maven dependency resolution via CLI" }
            }
            .getOrNull()

    private fun runMavenCli(
        workspaceRoot: Path,
        launch: MavenCliLaunch,
        system: MavenCliSystem,
        createTempFile: () -> Path,
        deleteFile: (Path) -> Unit,
    ): List<Path> {
        var cpFile: Path? = null
        var result: List<Path> = emptyList()
        try {
            cpFile = createTempFile()
            val arguments = listOf(
                "-B",
                "dependency:build-classpath",
                "-DincludeScope=test",
                "-Dmdep.outputFile=${cpFile.toAbsolutePath()}",
                "-Dmdep.appendOutput=true",
            )
            val command = when (launch) {
                is MavenCliLaunch.Wrapper -> listOf(launch.script.toString()) + arguments
                is MavenCliLaunch.Installed -> {
                    val options = system.launchOptions(workspaceRoot, launch.home, launch.jvmConfig)
                    MavenLauncher.command(launch.home, options, arguments)
                }
            }

            logger.debug { "Running Maven command: $command" }
            val permit = ExecutionGate.require(authority.current())
            val outcome = system.runCommand?.invoke(command, workspaceRoot)
                ?: BoundedProcessRunner.run(permit, command, workspaceRoot, system.timeout)

            if (outcome.timedOut) {
                logger.error { "Maven CLI timed out after ${system.timeout}. Output:\n${outcome.output}" }
            } else if (outcome.exitCode != 0) {
                logger.error { "Maven CLI dependency resolution failed. Output:\n${outcome.output}" }
            } else {
                result = parseClasspath(Files.readString(cpFile))
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.error(e) { "Maven CLI dependency resolution interrupted" }
        } catch (e: IOException) {
            logger.error(e) { "Failed to resolve Maven dependencies via CLI" }
        } catch (e: SecurityException) {
            logger.error(e) { "Failed to resolve Maven dependencies via CLI" }
        } finally {
            cpFile?.let { file ->
                // Cleanup must never discard the result (or the caller's embedded partial classpath).
                try {
                    deleteFile(file)
                } catch (e: IOException) {
                    logger.debug(e) { "Could not delete temporary classpath file $file" }
                } catch (e: SecurityException) {
                    logger.debug(e) { "Could not delete temporary classpath file $file" }
                }
            }
        }

        return result
    }

    /** Parses `mdep.outputFile` content; blank entries (e.g. an empty file) must not become the working directory. */
    internal fun parseClasspath(content: String): List<Path> = content
        .lineSequence()
        .flatMap { it.split(File.pathSeparator) }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { entry -> runCatching { Paths.get(entry) }.getOrNull()?.takeIf { it.exists() } }
        .distinct()
        .toList()

    override fun getTestCommand(workspaceRoot: Path, suite: String, test: String?, debug: Boolean): TestCommand {
        val testArg = if (test != null) "$suite#$test" else suite
        val args = mutableListOf("test", "-Dtest=$testArg")

        if (debug) {
            args.add("-Dmaven.surefire.debug")
        }

        return TestCommand(
            executable = BuildExecutableResolver.resolveMaven(workspaceRoot),
            args = args,
            cwd = workspaceRoot.toString(),
        )
    }

    override fun getCoverageCommand(workspaceRoot: Path, suite: String, test: String?): TestCommand {
        val testArg = if (test != null) "$suite#$test" else suite

        // Verify JaCoCo configuration to provide helpful feedback
        val pomPath = workspaceRoot.resolve("pom.xml")
        if (Files.exists(pomPath)) {
            runCatching { Files.readString(pomPath) }
                .onSuccess { pomContents ->
                    if (!pomContents.contains("jacoco-maven-plugin")) {
                        logger.warn {
                            "JaCoCo Maven plugin not detected in pom.xml at ${pomPath.toAbsolutePath()}. " +
                                "Coverage command may not generate coverage data. " +
                                "Ensure the jacoco-maven-plugin is configured with the prepare-agent goal."
                        }
                    }
                }
                .onFailure { throwable ->
                    logger.warn(throwable) { "Failed to read pom.xml at $pomPath to verify JaCoCo configuration" }
                }
        } else {
            logger.warn {
                "No pom.xml found at ${pomPath.toAbsolutePath()}. JaCoCo configuration cannot be verified; " +
                    "coverage command may not generate coverage data."
            }
        }

        val args = listOf("test", "-Dtest=$testArg", "jacoco:report")

        return TestCommand(
            executable = BuildExecutableResolver.resolveMaven(workspaceRoot),
            args = args,
            cwd = workspaceRoot.toString(),
        )
    }

    override fun getDependencyMetadata(workspaceRoot: Path): List<DependencyMetadata>? {
        ExecutionGate.require(authority.current())
        val pomPath = workspaceRoot.resolve("pom.xml")
        if (!pomPath.exists()) return null

        return try {
            val model = parsePomForMetadata(pomPath) ?: return null
            val resolvedJars = dependencyResolver.resolveDependencies(pomPath)
            collectDependencyMetadata(model, resolvedJars)
        } catch (e: ExecutionDeniedException) {
            throw e
        } catch (e: IOException) {
            logger.error(e) { "Failed to extract Maven dependency metadata: ${e.message}" }
            null
        } catch (e: SecurityException) {
            logger.error(e) { "Failed to extract Maven dependency metadata: ${e.message}" }
            null
        } catch (e: IllegalArgumentException) {
            logger.error(e) { "Failed to extract Maven dependency metadata: ${e.message}" }
            null
        } catch (e: IllegalStateException) {
            logger.error(e) { "Failed to extract Maven dependency metadata: ${e.message}" }
            null
        }
    }

    private fun collectDependencyMetadata(model: Model, resolvedJars: List<Path>): List<DependencyMetadata> {
        // Index JAR filenames once so direct dependency lookup is O(1) in the common unclassified case.
        val jarsWithNames = resolvedJars.mapNotNull { jar ->
            val name = jar.fileName.toString()
            if (name.endsWith(".jar")) jar to name else null
        }
        val jarByExactName = HashMap<String, Path>(jarsWithNames.size)
        jarsWithNames.forEach { (jar, name) -> jarByExactName.putIfAbsent(name, jar) }

        val metadataList = mutableListOf<DependencyMetadata>()

        // Add direct dependencies from POM (we have full metadata)
        model.dependencies.forEach { dep ->
            if (dep.version.isNullOrBlank()) return@forEach

            val coord = "${dep.groupId}:${dep.artifactId}"
            // Match JARs more precisely using artifactId-version prefix to avoid false matches
            // (e.g., prevents "commons-lang" from matching "commons-lang3-3.12.0.jar")
            val expectedPrefix = "${dep.artifactId}-${dep.version}"
            val jarPath = jarByExactName["$expectedPrefix.jar"]
                ?: jarsWithNames.firstOrNull { (_, fileName) -> fileName.startsWith(expectedPrefix) }?.first

            if (jarPath != null) {
                metadataList.add(
                    DependencyMetadata(
                        name = coord,
                        version = dep.version,
                        scope = DependencyMetadata.normalizeScope(dep.scope),
                        path = jarPath.toUri().toString(),
                        isTransitive = false,
                    ),
                )
            }
        }

        // Add transitive dependencies (JARs not matching direct deps)
        val addedPaths = metadataList.map { it.path }.toSet()
        resolvedJars.forEach { jarPath ->
            val pathUri = jarPath.toUri().toString()
            if (pathUri !in addedPaths) {
                val (name, version) = DependencyMetadata.parseJarFileName(jarPath.fileName.toString())
                metadataList.add(
                    DependencyMetadata(
                        name = name,
                        version = version,
                        scope = DependencyMetadata.SCOPE_RUNTIME, // Transitives are typically runtime
                        path = pathUri,
                        isTransitive = true,
                    ),
                )
            }
        }

        // Deduplicate by path
        return metadataList.distinctBy { it.path }
    }

    private fun parsePomForMetadata(pomPath: Path): Model? = try {
        val factory = DefaultModelBuilderFactory()
        val builder = factory.newInstance()
        val request = DefaultModelBuildingRequest().apply {
            pomFile = pomPath.toFile()
            validationLevel = ModelBuildingRequest.VALIDATION_LEVEL_MINIMAL
            isProcessPlugins = false
            isTwoPhaseBuilding = false
            systemProperties = System.getProperties()
        }
        builder.build(request).effectiveModel
    } catch (e: ModelBuildingException) {
        logger.error(e) { "Failed to parse POM for metadata: ${e.message}" }
        null
    } catch (e: IOException) {
        logger.error(e) { "Failed to parse POM for metadata: ${e.message}" }
        null
    } catch (e: SecurityException) {
        logger.error(e) { "Failed to parse POM for metadata: ${e.message}" }
        null
    } catch (e: IllegalArgumentException) {
        logger.error(e) { "Failed to parse POM for metadata: ${e.message}" }
        null
    } catch (e: IllegalStateException) {
        logger.error(e) { "Failed to parse POM for metadata: ${e.message}" }
        null
    }
}
