// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.probeInitializationAuthorityOptions
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Guards scenario settings (`initializationOptions` and `workspace/didChangeConfiguration`) against keys the
 * server never reads.
 *
 * The server silently ignores unknown options, so a typo such as `groovy.compilation.mod` (the real key is
 * `groovy.compilation.mode`) leaves a scenario running with defaults while claiming otherwise.
 *
 * Accepted keys come from the real configuration readers, including Jenkins and plugin options.
 * Their current flat option reads are unconditional on the default path. Conditional or iterative readers
 * must extend this probe explicitly; iterating over supplied keys does not establish support for them.
 */
class ScenarioInitializationOptionsTest {
    @Test
    fun `scenarios only use option keys the server reads`() {
        val knownInitKeys = readInitializationOptionKeys()
        val knownConfigKeys = readConfigurationKeys()
        val unknown = unknownSettingsKeys(settingsByScenario(), knownInitKeys, knownConfigKeys)

        val listing = unknown.joinToString("\n")
        assertTrue(
            unknown.isEmpty(),
            "Scenarios use initializationOptions/didChangeConfiguration keys the server never reads " +
                "(they are silently ignored):\n$listing\n" +
                "Known initialize keys: ${knownInitKeys.sorted()}\n" +
                "Known configuration keys: ${knownConfigKeys.sorted()}",
        )
    }

    @Test
    fun `every negative control still appears in a scenario`() {
        val stale = staleNegativeControls(settingsByScenario(), readInitializationOptionKeys(), readConfigurationKeys())

        assertTrue(
            stale.isEmpty(),
            "Negative controls no scenario uses any more (remove them from NEGATIVE_CONTROLS):\n" +
                stale.joinToString("\n") { "  ${it.scenario}: ${it.key} (${it.reason})" },
        )
    }

    @Test
    fun `unknown option names are rejected with their scenario`() {
        val settings = listOf(
            ScenarioSettings(
                "typo.yaml",
                JsonObject(mapOf("groovy.engine.type" to JsonPrimitive("native"))),
                SettingsSource.INITIALIZE,
            ),
        )

        assertEquals(listOf("  typo.yaml: groovy.engine.type"), unknownSettingsKeys(settings))
    }

    @Test
    fun `a listed negative control is exempt only for its own scenario and key`() {
        val control = NegativeControl("control.yaml", "groovy", "deliberate")
        val settings = listOf(
            ScenarioSettings(
                "control.yaml",
                JsonObject(mapOf("groovy" to JsonPrimitive(true), "other" to JsonPrimitive(true))),
                SettingsSource.INITIALIZE,
            ),
            ScenarioSettings(
                "elsewhere.yaml",
                JsonObject(mapOf("groovy" to JsonPrimitive(true))),
                SettingsSource.INITIALIZE,
            ),
        )

        assertEquals(
            listOf("  control.yaml: other", "  elsewhere.yaml: groovy"),
            unknownSettingsKeys(settings, exemptions = listOf(control)),
        )
    }

    @Test
    fun `a negative control that no scenario uses is reported as stale`() {
        val used = NegativeControl("control.yaml", "groovy", "deliberate")
        val renamedScenario = NegativeControl("gone.yaml", "groovy", "deliberate")
        val renamedKey = NegativeControl("control.yaml", "nested", "deliberate")
        val settings = listOf(
            ScenarioSettings(
                "control.yaml",
                JsonObject(mapOf("groovy" to JsonPrimitive(true))),
                SettingsSource.INITIALIZE,
            ),
        )

        assertEquals(
            listOf(renamedScenario, renamedKey),
            staleNegativeControls(
                settings,
                emptySet(),
                emptySet(),
                listOf(used, renamedScenario, renamedKey),
            ),
        )
    }

    @Test
    fun `a negative control for a key the server now reads is reported as stale`() {
        val control = NegativeControl("control.yaml", "groovy.java.home", "deliberate")
        val settings = listOf(
            ScenarioSettings(
                "control.yaml",
                JsonObject(mapOf("groovy.java.home" to JsonPrimitive("x"))),
                SettingsSource.INITIALIZE,
            ),
        )

        assertEquals(
            listOf(control),
            staleNegativeControls(
                settings,
                setOf("groovy.java.home"),
                setOf("groovy.java.home"),
                listOf(control),
            ),
        )
    }

    @Test
    fun `server Jenkins and plugin options are read through the real server reader`() {
        val settings = JsonObject(
            mapOf(
                "groovy.java.home" to JsonPrimitive("configured-java"),
                "jenkins.filePatterns" to JsonArray(listOf(JsonPrimitive("Pipeline.custom"))),
                "jenkins.plugins" to JsonArray(listOf(JsonPrimitive("sample-plugin"))),
            ),
        )

        assertTrue(
            unknownSettingsKeys(listOf(ScenarioSettings("valid.yaml", settings, SettingsSource.INITIALIZE))).isEmpty(),
        )
    }

    @Test
    fun `initialization and configuration notifications share option validation`() {
        val definition = ScenarioDefinition(
            scenario = Scenario(
                name = "configuration",
                steps = listOf(
                    ScenarioStep.Initialize(
                        initializationOptions = JsonObject(mapOf("unknown.init" to JsonPrimitive(true))),
                    ),
                    ScenarioStep.SendNotification(
                        method = "workspace/didChangeConfiguration",
                        params = JsonObject(
                            mapOf("settings" to JsonObject(mapOf("unknown.changed" to JsonPrimitive(true)))),
                        ),
                    ),
                    ScenarioStep.SendNotification(
                        method = "custom/notice",
                        params = JsonObject(
                            mapOf("settings" to JsonObject(mapOf("ignored" to JsonPrimitive(true)))),
                        ),
                    ),
                ),
            ),
            source = "nested/configuration.yaml",
        )

        assertEquals(
            listOf("  configuration.yaml: unknown.init", "  configuration.yaml: unknown.changed"),
            unknownSettingsKeys(settingsIn(listOf(definition))),
        )
    }

    @Test
    fun `authority option is accepted in initialize and rejected in didChangeConfiguration`() {
        val authority = JsonObject(mapOf("authority" to JsonObject(mapOf("execution" to JsonPrimitive("granted")))))
        val definition = ScenarioDefinition(
            scenario = Scenario(
                name = "authority-scope",
                steps = listOf(
                    ScenarioStep.Initialize(initializationOptions = authority),
                    ScenarioStep.SendNotification(
                        method = "workspace/didChangeConfiguration",
                        params = JsonObject(mapOf("settings" to authority)),
                    ),
                ),
            ),
            source = "nested/authority-scope.yaml",
        )

        assertEquals(listOf("  authority-scope.yaml: authority"), unknownSettingsKeys(settingsIn(listOf(definition))))
    }

    @Test
    fun `recording map preserves ordinary configuration lookup values`() {
        val values: Map<String, Any> = mapOf(
            "groovy.java.home" to "configured-java",
            "jenkins.filePatterns" to listOf("Pipeline.custom"),
            "jenkins.plugins" to listOf("sample-plugin"),
            "jenkins.includeDefaultPlugins" to false,
        )
        val recording = ReadRecordingMap(values)
        val actual = ServerConfiguration.fromMap(recording)

        assertEquals(ServerConfiguration.fromMap(values), actual)
        assertEquals("configured-java", actual.javaHome)
        assertEquals(listOf("Pipeline.custom"), actual.jenkinsConfig.filePatterns)
        assertEquals(listOf("sample-plugin"), actual.jenkinsConfig.pluginConfig.plugins)
        assertFalse(actual.jenkinsConfig.pluginConfig.includeDefaultPlugins)
        assertTrue(recording.readKeys.containsAll(values.keys))
    }

    @Test
    fun `recording map counts keyed reads without accepting input iteration as support`() {
        val values: Map<String, Any> = mapOf("present" to "value", "unread" to "other")
        val recording = ReadRecordingMap(values)

        assertEquals(values.entries, recording.entries)
        assertTrue(recording.readKeys.isEmpty())
        assertEquals("value", recording["present"])
        assertFalse(recording.containsKey("missing"))
        assertEquals(setOf("present", "missing"), recording.readKeys)
    }

    private fun readConfigurationKeys(): Set<String> {
        val recording = ReadRecordingMap()
        ServerConfiguration.fromMap(recording)
        return recording.readKeys
    }

    private fun readInitializationOptionKeys(): Set<String> {
        val recording = ReadRecordingMap()
        ServerConfiguration.fromMap(recording)
        probeInitializationAuthorityOptions(recording)
        return recording.readKeys
    }

    private fun unknownSettingsKeys(
        settings: List<ScenarioSettings>,
        knownInitKeys: Set<String> = readInitializationOptionKeys(),
        knownConfigKeys: Set<String> = readConfigurationKeys(),
        exemptions: List<NegativeControl> = NEGATIVE_CONTROLS,
    ): List<String> = settings.flatMap { entry ->
        val knownKeys = when (entry.source) {
            SettingsSource.INITIALIZE -> knownInitKeys
            SettingsSource.CONFIGURATION -> knownConfigKeys
        }
        entry.options.keys
            .filterNot { it in knownKeys }
            .filterNot { key -> exemptions.any { it.scenario == entry.scenario && it.key == key } }
            .map { "  ${entry.scenario}: $it" }
    }

    /** Exemptions that no longer match an unknown key in a scenario; they would otherwise rot silently. */
    private fun staleNegativeControls(
        settings: List<ScenarioSettings>,
        knownInitKeys: Set<String>,
        knownConfigKeys: Set<String>,
        exemptions: List<NegativeControl> = NEGATIVE_CONTROLS,
    ): List<NegativeControl> = exemptions.filterNot { control ->
        settings.any { entry ->
            val knownKeys = when (entry.source) {
                SettingsSource.INITIALIZE -> knownInitKeys
                SettingsSource.CONFIGURATION -> knownConfigKeys
            }
            entry.scenario == control.scenario && control.key in entry.options.keys && control.key !in knownKeys
        }
    }

    /** Every settings object a scenario sends: `initialize` options and `workspace/didChangeConfiguration` settings. */
    private fun settingsByScenario(): List<ScenarioSettings> =
        settingsIn(ScenarioLoader().loadAll(Path.of(resolveScenarioDir())))

    private fun settingsIn(definitions: List<ScenarioDefinition>): List<ScenarioSettings> =
        definitions.flatMap { definition ->
            val name = definition.source.substringAfterLast('/')
            definition.scenario.steps.mapNotNull { step ->
                when (step) {
                    is ScenarioStep.Initialize ->
                        (step.initializationOptions as? JsonObject)?.let {
                            ScenarioSettings(name, it, SettingsSource.INITIALIZE)
                        }
                    is ScenarioStep.SendNotification ->
                        if (step.method == "workspace/didChangeConfiguration") {
                            ((step.params as? JsonObject)?.get("settings") as? JsonObject)?.let {
                                ScenarioSettings(name, it, SettingsSource.CONFIGURATION)
                            }
                        } else {
                            null
                        }
                    else -> null
                }
            }
        }

    private companion object {
        /**
         * Deliberate negative controls: scenario settings keys the server does not read on purpose, because the
         * scenario records that ignoring them is a bug. Each entry exempts exactly one key in exactly one scenario
         * file and must be reviewed; an entry that no scenario uses any more fails the guard.
         */
        val NEGATIVE_CONTROLS = listOf(
            NegativeControl(
                scenario = "repro-config-nested-settings-ignored.yaml",
                key = "groovy",
                reason = "gvy#2698: the nested form is ignored without a warning; the scenario records that bug",
            ),
            NegativeControl(
                scenario = "repro-textsync-unmodified-open-file-changed-on-disk.yaml",
                key = "groovy.textSync.reloadUnmodifiedFromDisk",
                reason = "gvy#2697: provisional name for the proposed opt-in reload; the server does not read it yet",
            ),
        )
    }
}

/** Where a scenario sends its option object. */
private enum class SettingsSource {
    INITIALIZE,
    CONFIGURATION,
}

private data class ScenarioSettings(val scenario: String, val options: JsonObject, val source: SettingsSource)

/** A reviewed exemption from the unknown-key guard: [key] in the scenario file named [scenario]. */
private data class NegativeControl(val scenario: String, val key: String, val reason: String)

private class ReadRecordingMap(private val delegate: Map<String, Any> = emptyMap()) : Map<String, Any> by delegate {
    private val reads = linkedSetOf<String>()

    val readKeys: Set<String>
        get() = reads.toSet()

    override fun get(key: String): Any? {
        reads += key
        return delegate[key]
    }

    override fun containsKey(key: String): Boolean {
        reads += key
        return delegate.containsKey(key)
    }
}
