// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.project

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider
import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsPluginManager
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JenkinsPluginReloadTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `plugin settings replace the registered steps and unrelated settings keep the job`(): Unit = runBlocking {
        val first = pluginJar("FirstReloadStep")
        val second = pluginJar("SecondReloadStep")
        val calls = mutableListOf<String>()
        withStrategy({ manager, config, _ ->
            val key = requireNotNull(config.pluginsFile)
            synchronized(calls) { calls.add(key) }
            manager.registerPluginJar(key, if (key == "first") first else second)
        }) { strategy ->
            val service = GroovyCompilationService()
            val registry = ProjectStrategyRegistry()
            try {
                service.workspaceManager.initializeWorkspace(root)
                registry.register(strategy)
                registry.selectStrategies(root, config("first"))
                service.workspaceManager.setStrategyRegistry(registry)
                strategy.initialize(root, config("first"))
                strategy.awaitInitialization()
                assertTrue("firstReload" in completeLabels(service))

                strategy.updateConfiguration(config("second"))
                withTimeout(TEST_TIMEOUT_MS) { strategy.awaitInitialization() }
                val labels = completeLabels(service)
                assertTrue("secondReload" in labels)
                assertFalse("firstReload" in labels)

                strategy.updateConfiguration(config("second", patterns = listOf("Jenkinsfile", "*.pipeline")))
                strategy.awaitInitialization()
                assertEquals(listOf("first", "second"), synchronized(calls) { calls.toList() })
                assertTrue("secondReload" in completeLabels(service))
            } finally {
                registry.shutdown()
                service.shutdown()
            }
        }
    }

    @Test
    fun `late old metadata cannot win and an existing waiter follows the new generation`(): Unit = runBlocking {
        val first = pluginJar("FirstReloadStep")
        val second = pluginJar("SecondReloadStep")
        val firstStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val finishSecond = CompletableDeferred<Unit>()
        withStrategy({ manager, config, _ ->
            if (config.pluginsFile == "first") {
                withContext(NonCancellable) {
                    firstStarted.complete(Unit)
                    finishFirst.await()
                    manager.registerPluginJar("first", first)
                }
            } else {
                secondStarted.complete(Unit)
                finishSecond.await()
                manager.registerPluginJar("second", second)
            }
        }) { strategy ->
            val firstJob = assertNotNull(strategy.initialize(root, config("first")))
            try {
                withTimeout(TEST_TIMEOUT_MS) { firstStarted.await() }
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { strategy.awaitInitialization() }
                strategy.updateConfiguration(config("second"))
                withTimeout(TEST_TIMEOUT_MS) { secondStarted.await() }
                assertFalse(waiter.isCompleted)
                finishSecond.complete(Unit)
                withTimeout(TEST_TIMEOUT_MS) { waiter.await() }
                assertTrue("secondReload" in steps(strategy))
                assertFalse("firstReload" in steps(strategy))
                finishFirst.complete(Unit)
                withTimeout(TEST_TIMEOUT_MS) { firstJob.join() }
                assertFalse("firstReload" in steps(strategy))
                assertTrue("secondReload" in steps(strategy))
            } finally {
                finishFirst.complete(Unit)
                finishSecond.complete(Unit)
            }
        }
    }

    @Test
    fun `shutdown retires an in-flight metadata job`(): Unit = runBlocking {
        val first = pluginJar("FirstReloadStep")
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        withStrategy({ manager, _, _ ->
            withContext(NonCancellable) {
                started.complete(Unit)
                finish.await()
                manager.registerPluginJar("first", first)
            }
        }) { strategy ->
            val job = assertNotNull(strategy.initialize(root, config("first")))
            try {
                withTimeout(TEST_TIMEOUT_MS) { started.await() }
                strategy.shutdown()
                withTimeout(TEST_TIMEOUT_MS) { strategy.awaitInitialization() }
                assertNull(strategy.getAllMetadata(root.resolve("Jenkinsfile").toUri()))
                finish.complete(Unit)
                withTimeout(TEST_TIMEOUT_MS) { job.join() }
                assertNull(strategy.getAllMetadata(root.resolve("Jenkinsfile").toUri()))
            } finally {
                finish.complete(Unit)
            }
        }
    }

    private suspend fun withStrategy(
        initialize: suspend (JenkinsPluginManager, JenkinsConfiguration, Path) -> Unit,
        test: suspend (JenkinsProjectStrategy) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val strategy = JenkinsProjectStrategy(scope, { emptyList() }, initialize)
        try {
            test(strategy)
        } finally {
            strategy.shutdown()
            scope.cancel()
        }
    }

    private fun config(key: String, patterns: List<String> = listOf("Jenkinsfile")) = ServerConfiguration(
        jenkinsConfig = JenkinsConfiguration(filePatterns = patterns, pluginsFile = key),
    )

    private suspend fun completeLabels(service: GroovyCompilationService): Set<String> {
        val file = root.resolve("Jenkinsfile")
        val code = "node {\n    \n}"
        Files.writeString(file, code)
        return CompletionProvider.getContextualCompletions(
            uri = file.toUri().toString(),
            line = 1,
            character = 4,
            compilationService = service,
            semanticResolver = mockk(relaxed = true),
            content = code,
        ).map { it.label }.toSet()
    }

    private fun steps(strategy: JenkinsProjectStrategy): Set<String> {
        val uri = root.resolve("Jenkinsfile").toUri()
        assertNotNull(strategy.getClasspathForFile(uri, "node {}", emptyList()))
        return assertNotNull(strategy.getAllMetadata(uri)).steps.keys
    }

    private fun pluginJar(stepName: String): Path {
        val sourceDir = Files.createDirectories(root.resolve(stepName))
        val classes = Files.createDirectories(sourceDir.resolve("classes"))
        val descriptor = sourceDir.resolve("StepDescriptor.java")
        Files.writeString(
            descriptor,
            "package org.jenkinsci.plugins.workflow.steps; public class StepDescriptor {}",
        )
        val step = sourceDir.resolve("$stepName.java")
        Files.writeString(
            step,
            """
            package reloadfixture;
            public class $stepName {
                public static class DescriptorImpl extends org.jenkinsci.plugins.workflow.steps.StepDescriptor {}
            }
            """.trimIndent(),
        )
        val compiler = assertNotNull(ToolProvider.getSystemJavaCompiler())
        assertEquals(
            0,
            compiler.run(null, null, null, "-d", classes.toString(), descriptor.toString(), step.toString()),
        )
        val jar = root.resolve("$stepName.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            Files.walk(classes).use { paths ->
                paths.filter(Files::isRegularFile).forEach { file ->
                    out.putNextEntry(JarEntry(classes.relativize(file).toString().replace('\\', '/')))
                    Files.copy(file, out)
                    out.closeEntry()
                }
            }
        }
        return jar
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 10_000L
    }
}
