<!-- SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Language server settings

Audited development source at commit
[6bf288e2b](https://github.com/albertocavalcante/gvy/commit/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1). All defaults
below are from that revision's implementation. The first released version of each entry (since) is unknown unless
explicitly stated. Verify the installed server version before applying these development-source options. The
[VS Code settings](../user/reference-settings.md) describe the extension manifest, which has a different set of keys.
First shipped versions and packaged runtime behavior remain unverified.

## Server settings

![VS Code settings pass through the extension adapter. Other clients send server options directly. The language server parses the options and imports project dependencies. With --trust-from-client, import waits for a grant; without that flag, it starts without asking.](../website/public/settings-flow.svg)

Supply flat dotted keys in the LSP `initialize.params.initializationOptions` object, not nested objects. For live
changes, send `workspace/didChangeConfiguration` with flat keys in `params.settings`. At the audited revision the server
treats that object as a patch over the settings of the current session: an omitted key keeps its previous value, an
explicit `null` returns that key to its default, and an empty object changes nothing. Initialization starts background
build import on `initialized`.

When the server reads each key, for a change made while it runs:

- **Startup only, restart to apply:** `groovy.languageServer.engine`, `groovy.server.logLevel`, `groovy.java.home`,
  `groovy.gradle.buildStrategy`, `groovy.gradle.targetClasspaths.enabled` and `groovy.gradle.daemon.idleTimeoutMinutes`.
- **Initial compile uses the startup value, restart to apply:** `groovy.compilation.maxWorkspaceFiles`. A live value is
  read only if a later Groovy worker change reindexes the workspace.
- **Applied by a live change:** `groovy.compilation.mode`, `groovy.compilation.cacheMaxEntries`,
  `groovy.server.maxNumberOfProblems`, `groovy.language.version`, `groovy.workers`, `groovy.mode`, the
  `groovy.codenarc.*` and `groovy.diagnostics.*` keys, and the `jenkins.*` keys. Jenkins changes need Jenkins support to
  have started, which it does unless `jenkins.filePatterns` was empty at startup.
- **Parsed, with no effect found in the server:** `groovy.compilation.incrementalThreshold`, `groovy.trace.server` and
  the `groovy.repl.*` keys.

A live update is not a guarantee that the build model is reimported.

One limit is not a setting: a file whose braces, brackets, parentheses and `${}` nest more than 100 deep is not
compiled, and gets an error saying so. This was added after the audited revision, in
[bbd11a7b9](https://github.com/albertocavalcante/gvy/blob/bbd11a7b9297606efb0bd3a5279679d98bc010d6/parser/native/src/main/kotlin/com/github/albertocavalcante/nativeapi/ParseRequest.kt).

Sources:
[configuration parser](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/ServerConfiguration.kt),
[JSON conversion](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/transport/lsp4j/ConfigurationPayload.kt),
[initialization](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/GroovyLanguageServer.kt#L351),
[live handler](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/GroovyWorkspaceService.kt#L140),
[workspace indexing](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/WorkspaceIndexer.kt#L126),
[project startup](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/ProjectStartupManager.kt).

For example, send these server initialization options.

```json
{
  "groovy.compilation.maxWorkspaceFiles": 500,
  "groovy.codenarc.enabled": true,
  "groovy.diagnostics.rules.analysisTypes.disabled": ["HEURISTIC"],
  "jenkins.filePatterns": ["Jenkinsfile", "Jenkinsfile.*"]
}
```

At startup, the server counts each file and its required companions for every planned compilation. If the total exceeds
the larger of 4,096 or eight times `groovy.compilation.maxWorkspaceFiles`, the server skips eager compilation. It still
indexes files on disk and compiles them when opened. Explicit workspace compilation is unaffected. Restart the server
after changing this setting.

| Key                                               | JSON type                              | Accepted values and server default                                                                | Effect / support                                                                                                                                                                                                                                                                                                                                                                  |
| ------------------------------------------------- | -------------------------------------- | ------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `groovy.compilation.mode`                         | string                                 | `workspace` (default), `single-file` (`singlefile` alias)                                         | In `single-file`, editor requests compile the target and can resolve indexed classes on demand, including open buffers. Missing index entries may limit cross-file results. Switching modes clears compiled results. Startup indexing and explicit workspace compilation are separate.                                                                                            |
| `groovy.compilation.incrementalThreshold`         | integer                                | 50; number converted to int                                                                       | Intended threshold for incremental compilation based on file count; parsed, helper has no production caller found.                                                                                                                                                                                                                                                                |
| `groovy.compilation.maxWorkspaceFiles`            | integer                                | 500; number converted to int                                                                      | Workspace compilation file cap. The initial compile uses the startup value.                                                                                                                                                                                                                                                                                                       |
| `groovy.compilation.cacheMaxEntries`              | integer                                | 300; minimum 1                                                                                    | Closed ASTs are evicted least recently used; open documents retained.                                                                                                                                                                                                                                                                                                             |
| `groovy.server.maxNumberOfProblems`               | integer                                | 100                                                                                               | Diagnostic cap, coerced to at least 0 in result production. See [diagnostics orchestrator](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/diagnostics/DiagnosticsOrchestrator.kt#L244).                                                                                          |
| `groovy.languageServer.engine`                    | string                                 | `native` (default), `core` (legacy alias), `openrewrite` (experimental parser selection)          | Applied at startup only. Hover-engine selection. Native is the maintained default; alias source describes removal planned in 0.5.6. Current instance is observable through runtimeFacts.                                                                                                                                                                                          |
| `groovy.java.home`                                | string/path or omitted                 | omitted                                                                                           | Custom Java home for Gradle import, not the JVM already running GLS.                                                                                                                                                                                                                                                                                                              |
| `groovy.language.version`                         | string or omitted                      | omitted                                                                                           | Groovy version the project targets, e.g. `"2.4.21"`. It takes part in runtime selection and, for every file except Gradle scripts, overrides the Jenkins default and the dependency version in the [target version checks](../user/diagnostics-formatting.md#target-groovy-version). Files are still parsed by the compiler gvy ships. An invalid value is ignored with a notice. |
| `groovy.mode`                                     | string                                 | `auto` (default), `groovy`, `jenkins`                                                             | Language/framework-specific mode.                                                                                                                                                                                                                                                                                                                                                 |
| `groovy.server.logLevel`                          | string                                 | `error`, `warn`, `info` (default), `debug`, `trace`                                               | Applied at startup.                                                                                                                                                                                                                                                                                                                                                               |
| `groovy.trace.server`                             | string                                 | `off` (default), `messages`, `verbose`                                                            | Parsed; server tracing effect unverified. The editor may implement independent transport tracing.                                                                                                                                                                                                                                                                                 |
| `groovy.codenarc.enabled`                         | boolean                                | true                                                                                              | CodeNarc static analysis.                                                                                                                                                                                                                                                                                                                                                         |
| `groovy.codenarc.propertiesFile`                  | string/path or omitted                 | omitted                                                                                           | Explicit CodeNarc properties file, e.g. `/path/to/codenarc.properties`, used when `groovy.codenarc.autoDetect` is true. The server sanitizes properties before analysis. Workspace Groovy rulesets are interpreted with restricted syntax.                                                                                                                                        |
| `groovy.codenarc.autoDetect`                      | boolean                                | true                                                                                              | Enable CodeNarc properties file discovery and explicit properties-file override. False disables both. Restricted workspace ruleset interpretation still runs.                                                                                                                                                                                                                     |
| `groovy.diagnostics.providers.enabled`            | string array or comma-separated string | empty                                                                                             | Explicitly enable provider IDs.                                                                                                                                                                                                                                                                                                                                                   |
| `groovy.diagnostics.providers.disabled`           | string array or comma-separated string | empty                                                                                             | Disable provider IDs, even if enabled explicitly.                                                                                                                                                                                                                                                                                                                                 |
| `groovy.diagnostics.rules.enabled`                | string array or comma-separated string | empty                                                                                             | Explicitly enable rule IDs.                                                                                                                                                                                                                                                                                                                                                       |
| `groovy.diagnostics.rules.disabled`               | string array or comma-separated string | empty                                                                                             | Explicitly disable rule IDs.                                                                                                                                                                                                                                                                                                                                                      |
| `groovy.diagnostics.rules.analysisTypes.enabled`  | string array or comma-separated string | empty = all; `AST`, `HEURISTIC`, `SEMANTIC`                                                       | Allowlist of analysis types.                                                                                                                                                                                                                                                                                                                                                      |
| `groovy.diagnostics.rules.analysisTypes.disabled` | string array or comma-separated string | empty; same values                                                                                | Blocklist of analysis types.                                                                                                                                                                                                                                                                                                                                                      |
| `groovy.gradle.buildStrategy`                     | string                                 | `auto` (default), `bsp`, `bsp_preferred`, `bsp-preferred`, `native`, `native_only`, `native-only` | Build strategy when importing. BSP must separately be enabled at launch.                                                                                                                                                                                                                                                                                                          |
| `groovy.gradle.targetClasspaths.enabled`          | boolean                                | false                                                                                             | Additional Gradle Tooling API operation for source-set-specific compile classpaths; machine-scoped in VS Code.                                                                                                                                                                                                                                                                    |
| `groovy.gradle.daemon.idleTimeoutMinutes`         | integer                                | 10; positive values capped at 180                                                                 | Gradle daemon idle lifetime for resolution. Nonpositive/missing values use default.                                                                                                                                                                                                                                                                                               |

String enums above are generally case-insensitive and unknown values fall back to defaults. Numeric fields accepted as a
JSON number are converted to integer; the table specifies intended integral inputs. Diagnostic set values are trimmed
and deduplicated. Unknown analysis types are ignored. Precedence for rules is disabled rule ID, enabled rule ID,
disabled analysis type, allowed analysis types, rule's default enablement. Provider precedence is disabled ID, enabled
ID, provider default.

Sources:
[engine choices](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/engine/config/EngineConfiguration.kt),
[language mode](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/GroovyMode.kt),
[provider selection](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/DiagnosticConfig.kt),
[rule selection](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/DiagnosticRuleConfig.kt),
[analysis types](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/diagnostics/rules/DiagnosticRule.kt),
[Gradle strategy](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/GradleBuildStrategy.kt).

### Provisional or internal settings

| Key / field                                                    | JSON type and default                                             | Support                                                                                                                                                                                                                                                                      |
| -------------------------------------------------------------- | ----------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `groovy.repl.enabled`                                          | boolean, true                                                     | Dormant server parser key. The VS Code REPL client path was retired in [#2989](https://github.com/albertocavalcante/gvy/pull/2989).                                                                                                                                          |
| `groovy.repl.maxSessions`                                      | integer, 10                                                       | Dormant server REPL parser key.                                                                                                                                                                                                                                              |
| `groovy.repl.sessionTimeoutMinutes`                            | integer, 60                                                       | Dormant server REPL parser key.                                                                                                                                                                                                                                              |
| `groovy.workers`                                               | array of objects, empty (built-in descriptors)                    | Internal routing. Each object needs nonempty `id`, `minVersion` strings; optional `maxVersion`, `features` string array/comma list, `connector` (default `in-process`, aliases `inprocess`, `in_process`). Invalid range/version/connector discarded, duplicate IDs ignored. |
| `todoScanEnabled`, `todoPatterns`, `todoSemanticTokensEnabled` | internal Kotlin properties, true / predefined severity map / true | No corresponding map keys in ServerConfiguration.fromMap.                                                                                                                                                                                                                    |
| `typeHints`, `parameterHints`                                  | internal booleans, true                                           | InlayHintsConfiguration has TODO #566 for wiring; no server settings keys here.                                                                                                                                                                                              |

Sources:
[server configuration](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/ServerConfiguration.kt),
[worker validation](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/worker/WorkerRouterFactory.kt),
[inlay configuration](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/InlayHintsConfiguration.kt).

The VS Code adapter's settings map uses a subset of these keys, renames its `groovy.jenkins.*` settings to `jenkins.*`,
and resolves some paths. Settings like `groovy.format.enable` are forwarded but have no server parser entry. In
particular the adapter's Gradle strategy getter type includes `gradle` and `maven`, which are not recognized by the
server parser; the server falls back to auto. Consult
[client settings map](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/client/src/server/client.ts#L441)
and
[manifest](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/package.json)
for editor-specific settings and scope.

## Jenkins integration

| Server key                      | Type                   | Default                                                                                                           | Accepted values and meaning                                                                                                                                                          |
| ------------------------------- | ---------------------- | ----------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `jenkins.filePatterns`          | string array           | `["Jenkinsfile","Jenkinsfile.*","Jenkinsfile-*","Jenkinsfile_*","*.jenkinsfile","*.Jenkinsfile","vars/*.groovy"]` | File patterns for Pipeline treatment. Empty list is accepted.                                                                                                                        |
| `jenkins.sharedLibraries`       | object array           | empty                                                                                                             | Each legacy entry requires `name` and `jar` strings; optional `sourcesJar`. Typed `source` is disabled, and mixing it with jar fields is rejected.                                   |
| `jenkins.gdslPaths`             | string array           | empty                                                                                                             | GDSL paths; the VS Code adapter resolves the globs relative to its workspace.                                                                                                        |
| `jenkins.gdslExecution.enabled` | boolean                | false                                                                                                             | Uses the contributions read from the configured GDSL files. The files are parsed and never executed, despite the key name. Trusted inputs only.                                      |
| `jenkins.pluginsTxtPath`        | string/path or omitted | omitted                                                                                                           | Plugin list to use instead of automatic discovery, e.g. `jenkins/plugins.txt`. Listed plugins are also downloaded for metadata. A relative path resolves against the workspace root. |
| `jenkins.plugins`               | string array           | empty                                                                                                             | Additional plugins, e.g. `"workflow-cps:4000.v5198556e9cea_"` (illustrative format, verify actual version).                                                                          |
| `jenkins.includeDefaultPlugins` | boolean                | true                                                                                                              | Built-ins: workflow-basic-steps, workflow-durable-task-step, pipeline-model-definition, workflow-cps.                                                                                |
| `jenkins.plugins.file`          | string/path or omitted | omitted                                                                                                           | Older plugin list key for metadata downloads, used only when `jenkins.pluginsTxtPath` is omitted or blank. It does not change discovery.                                             |
| `jenkins.metadata.file`         | string/path or omitted | omitted                                                                                                           | Pre-extracted Jenkins metadata JSON. A relative path resolves against the workspace root.                                                                                            |

A live change to the plugin list, plugin selection or metadata file keys reloads Jenkins plugin metadata without a
server restart.

Example Jenkins server configuration.

```json
{
  "groovy.mode": "jenkins",
  "jenkins.sharedLibraries": [
    {
      "name": "pipeline-tools",
      "jar": "/opt/ci/pipeline-tools.jar",
      "sourcesJar": "/opt/ci/pipeline-tools-sources.jar"
    }
  ],
  "jenkins.pluginsTxtPath": "jenkins/plugins.txt"
}
```

Sources:
[Jenkins config](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/JenkinsConfiguration.kt),
[plugin configuration](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/plugins/PluginConfiguration.kt),
[discovery](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/plugins/PluginDiscoveryService.kt),
[metadata loader](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/JenkinsMetadataService.kt),
[GDSL reader](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/dsl/gdsl/src/main/kotlin/com/github/albertocavalcante/gvy/gdsl/GdslExecutor.kt),
[GDSL contribution gate](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/JenkinsContext.kt#L377).

## Gradle, Maven and environment

The server supports Gradle native import, optional BSP, and Maven import according to the detected workspace. Build
scripts, wrappers/plugins and BSP launch commands can execute workspace-controlled code. For client integration, use
`--trust-from-client` on a supported server, and convey user authority explicitly. Without that flag, the server imports
without asking. See [trust protocol](trust-protocol.md). Gradle import settings are listed above. There are no
Maven-specific keys in ServerConfiguration.fromMap; Maven uses its build/toolchain inputs and local environment.

| Variable                   | Type/default or resolution order                                                              | Purpose / location                                                                                                                                                                                                                                           |
| -------------------------- | --------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `GVY_JAR`                  | readable file path; default gvy.jar beside native executable                                  | Native launcher JAR.                                                                                                                                                                                                                                         |
| `GVY_JAVA_HOME`            | existing Java home; unset                                                                     | Native launcher's first Java home candidate.                                                                                                                                                                                                                 |
| `JAVA_HOME`                | existing Java home; unset                                                                     | Native launcher fallback before PATH, JDK source discovery and Maven fallback Java.                                                                                                                                                                          |
| `PATH`                     | platform path list, inherited                                                                 | Java/Maven executable discovery.                                                                                                                                                                                                                             |
| `NO_COLOR`                 | environment convention; unset                                                                 | CLI terminal respects it; root `--no-color` forces off.                                                                                                                                                                                                      |
| `GRADLE_USER_HOME`         | directory, unset                                                                              | Gradle user home when specified.                                                                                                                                                                                                                             |
| `M2_REPO`                  | existing path; then `~/.m2/settings.xml` localRepository if existing, then `~/.m2/repository` | Repository lookup in Aether; Jenkins has separate lookup code.                                                                                                                                                                                               |
| `MAVEN_HOME`, `M2_HOME`    | installation paths, unset                                                                     | Installed Maven lookup after PATH.                                                                                                                                                                                                                           |
| `MAVEN_OPTS`, `MAVEN_ARGS` | option strings, empty                                                                         | Installed Maven launch reproduces supported Maven script option rules along with .mvn/jvm.config.                                                                                                                                                            |
| `JENKINS_PLUGINS_FILE`     | existing plugin list file; then automatic candidates                                          | Legacy JenkinsPluginConfiguration lookup considers this before workspace plugins.txt, jenkins/plugins.txt, .jenkins/plugins.txt, config/plugins.txt. Used by the legacy JenkinsPluginManager path; reachability from the language server needs confirmation. |
| `HOME`                     | process home fallback                                                                         | Process home implementation also considers JVM user.home.                                                                                                                                                                                                    |

Sources:
[native launcher POSIX](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/launcher/src/posixMain/kotlin/com/github/albertocavalcante/gvy/launcher/Main.kt),
[Windows launcher](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/launcher/src/mingwX64Main/kotlin/com/github/albertocavalcante/gvy/launcher/Main.kt),
[Gradle resolver](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/gradle/GradleDependencyResolver.kt),
[Maven repository](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/maven/AetherSessionFactory.kt),
[Maven CLI launch](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/maven/MavenCliLaunch.kt),
[Jenkins plugin config](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/config/JenkinsPluginConfiguration.kt),
[ProcessHome](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/common/src/main/kotlin/com/github/albertocavalcante/gvy/common/home/ProcessHome.kt).

For process launch and diagnostic commands, see [CLI reference](cli-reference.md). For optional requests and
notifications, see the [protocol extensions](protocol-extensions.md).
