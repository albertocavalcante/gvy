// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.engine.config.EngineType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Guards scenario settings (`initializationOptions` and `workspace/didChangeConfiguration`) against keys the
 * server never reads.
 *
 * The server silently ignores unknown options, so a typo such as `groovy.engine.type` (the real key is
 * `groovy.languageServer.engine`) leaves a scenario running on the default engine while claiming otherwise.
 *
 * Accepted keys come from the real configuration readers, including Jenkins and plugin options.
 * Their current flat option reads are unconditional on the default path. Conditional or iterative readers
 * must extend this probe explicitly; iterating over supplied keys does not establish support for them.
 */
class ScenarioInitializationOptionsTest {
    @Test
    fun `scenarios only use option keys the server reads`() {
        val knownKeys = readConfigurationKeys()
        val unknown = unknownSettingsKeys(settingsByScenario(), knownKeys)

        val listing = unknown.joinToString("\n")
        assertTrue(
            unknown.isEmpty(),
            "Scenarios use initializationOptions/didChangeConfiguration keys the server never reads " +
                "(they are silently ignored):\n$listing\nKnown keys: ${knownKeys.sorted()}",
        )
    }

    @Test
    fun `every negative control still appears in a scenario`() {
        val stale = staleNegativeControls(settingsByScenario(), readConfigurationKeys())

        assertTrue(
            stale.isEmpty(),
            "Negative controls no scenario uses any more (remove them from NEGATIVE_CONTROLS):\n" +
                stale.joinToString("\n") { "  ${it.scenario}: ${it.key} (${it.reason})" },
        )
    }

    @Test
    fun `scenarios only select engines the server knows`() {
        // Parsing silently falls back to Native; validation must still reject typos such as "nativ".
        val bad = settingsByScenario().mapNotNull { (scenario, settings) ->
            engineProblem(scenario, settings)
        }

        assertTrue(
            bad.isEmpty(),
            "Unknown engine values (accepted: $acceptedEngineSettings):\n${bad.joinToString("\n")}",
        )
    }

    @Test
    fun `unknown option names are rejected with their scenario`() {
        val settings = listOf("typo.yaml" to JsonObject(mapOf("groovy.engine.type" to JsonPrimitive("native"))))

        assertEquals(listOf("  typo.yaml: groovy.engine.type"), unknownSettingsKeys(settings))
    }

    @Test
    fun `a listed negative control is exempt only for its own scenario and key`() {
        val control = NegativeControl("control.yaml", "groovy", "deliberate")
        val settings = listOf(
            "control.yaml" to JsonObject(mapOf("groovy" to JsonPrimitive(true), "other" to JsonPrimitive(true))),
            "elsewhere.yaml" to JsonObject(mapOf("groovy" to JsonPrimitive(true))),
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
        val settings = listOf("control.yaml" to JsonObject(mapOf("groovy" to JsonPrimitive(true))))

        assertEquals(
            listOf(renamedScenario, renamedKey),
            staleNegativeControls(settings, emptySet(), listOf(used, renamedScenario, renamedKey)),
        )
    }

    @Test
    fun `a negative control for a key the server now reads is reported as stale`() {
        val control = NegativeControl("control.yaml", "groovy.java.home", "deliberate")
        val settings = listOf("control.yaml" to JsonObject(mapOf("groovy.java.home" to JsonPrimitive("x"))))

        assertEquals(listOf(control), staleNegativeControls(settings, setOf("groovy.java.home"), listOf(control)))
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

        assertTrue(unknownSettingsKeys(listOf("valid.yaml" to settings)).isEmpty())
    }

    @Test
    fun `omitted engine is accepted`() {
        assertNull(engineProblem("default.yaml", JsonObject(emptyMap())))
    }

    @Test
    fun `recognized engine strings are accepted case insensitively`() {
        EngineType.entries.flatMap { listOf(it.id, it.id.uppercase()) }.forEach { engine ->
            assertNull(engineProblem("valid.yaml", JsonObject(mapOf(ENGINE_KEY to JsonPrimitive(engine)))))
        }
    }

    @Test
    fun `legacy Core settings are accepted and select the Native server engine`() {
        for (engine in listOf("core", "CORE", "CoRe")) {
            val settings = JsonObject(mapOf(ENGINE_KEY to JsonPrimitive(engine)))

            assertNull(engineProblem("legacy.yaml", settings))
            assertEquals(EngineType.Native, ServerConfiguration.fromMap(mapOf(ENGINE_KEY to engine)).parserEngine)
        }
    }

    @Test
    fun `unknown and non-string engine values are rejected with context`() {
        val invalid = listOf<JsonElement>(
            JsonPrimitive("nativ"),
            JsonPrimitive("core-typo"),
            JsonPrimitive("core "),
            JsonPrimitive(1),
            JsonPrimitive(true),
            JsonObject(emptyMap()),
            JsonArray(emptyList()),
            JsonNull,
        )
        invalid.forEach { value ->
            assertEquals(
                "  invalid.yaml: $ENGINE_KEY=$value",
                engineProblem("invalid.yaml", JsonObject(mapOf(ENGINE_KEY to value))),
            )
        }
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

    private fun unknownSettingsKeys(
        settings: List<Pair<String, JsonObject>>,
        knownKeys: Set<String> = readConfigurationKeys(),
        exemptions: List<NegativeControl> = NEGATIVE_CONTROLS,
    ): List<String> = settings.flatMap { (scenario, options) ->
        options.keys
            .filterNot { it in knownKeys }
            .filterNot { key -> exemptions.any { it.scenario == scenario && it.key == key } }
            .map { "  $scenario: $it" }
    }

    /** Exemptions that no longer match an unknown key in a scenario; they would otherwise rot silently. */
    private fun staleNegativeControls(
        settings: List<Pair<String, JsonObject>>,
        knownKeys: Set<String>,
        exemptions: List<NegativeControl> = NEGATIVE_CONTROLS,
    ): List<NegativeControl> = exemptions.filterNot { control ->
        settings.any { (scenario, options) ->
            scenario == control.scenario && control.key in options.keys && control.key !in knownKeys
        }
    }

    private fun engineProblem(scenario: String, settings: JsonObject): String? {
        val value = settings[ENGINE_KEY]
        return when {
            value == null -> null
            value is JsonPrimitive &&
                value.isString &&
                acceptedEngineSettings.any { it.equals(value.content, ignoreCase = true) } -> null
            else -> "  $scenario: $ENGINE_KEY=$value"
        }
    }

    /** Every settings object a scenario sends: `initialize` options and `workspace/didChangeConfiguration` settings. */
    private fun settingsByScenario(): List<Pair<String, JsonObject>> =
        settingsIn(ScenarioLoader().loadAll(Path.of(resolveScenarioDir())))

    private fun settingsIn(definitions: List<ScenarioDefinition>): List<Pair<String, JsonObject>> =
        definitions.flatMap { definition ->
            val name = definition.source.substringAfterLast('/')
            definition.scenario.steps.mapNotNull { step ->
                when (step) {
                    is ScenarioStep.Initialize -> step.initializationOptions as? JsonObject
                    is ScenarioStep.SendNotification ->
                        if (step.method == "workspace/didChangeConfiguration") {
                            (step.params as? JsonObject)?.get("settings") as? JsonObject
                        } else {
                            null
                        }
                    else -> null
                }?.let { name to it }
            }
        }

    private companion object {
        const val ENGINE_KEY = "groovy.languageServer.engine"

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

        // Accepted settings include the documented compatibility alias, which is not an available engine.
        val acceptedEngineSettings = EngineType.entries.map { it.id } + "core"
    }
}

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
