<!-- SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Language server settings

Audited development source at commit
[045174392](https://github.com/albertocavalcante/gvy/commit/045174392b7ca0aa6c79f337c4ece9a83df146ab). All defaults
below are from that revision's implementation. The first released version of each entry (since) is unknown unless
explicitly stated. Verify the installed server version before applying these development-source options. The
[VS Code settings](../user/reference-settings.md) describe the extension manifest, which has a different set of keys.
First shipped versions and packaged runtime behavior remain unverified.

## Server settings

![VS Code settings pass through the extension adapter. Other clients send server options directly. The language server parses the options and imports project dependencies when authorized.](../website/public/settings-flow.svg)

Supply flat dotted keys in the LSP `initialize.params.initializationOptions` object. Send the full desired settings map
in `workspace/didChangeConfiguration.params.settings` for live changes. At the audited revision the server parses a
replacement configuration, so omitted keys revert to defaults. Send flat keys instead of nested objects. Initialization
starts background build import on `initialized`. Build import options and log level are applied during startup; use a
fresh session after changing startup options. The live handler updates configuration, active strategies, cache limit and
runtime selection. A live update alone is not a guarantee that the build model is reimported.

Sources:
[configuration parser](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/ServerConfiguration.kt),
[JSON conversion](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/transport/lsp4j/ConfigurationPayload.kt),
[initialization](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/GroovyLanguageServer.kt#L352),
[live handler](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/GroovyWorkspaceService.kt#L129),
[project startup](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/ProjectStartupManager.kt).

For example, send these server initialization options.

```json
{
  "groovy.compilation.mode": "workspace",
  "groovy.compilation.maxWorkspaceFiles": 500,
  "groovy.codenarc.enabled": true,
  "groovy.diagnostics.rules.analysisTypes.disabled": ["HEURISTIC"],
  "jenkins.filePatterns": ["Jenkinsfile", "Jenkinsfile.*"]
}
```

| Key                                               | JSON type                              | Accepted values and server default                                                                | Effect / support                                                                                                                                                                                                                                                                         |
| ------------------------------------------------- | -------------------------------------- | ------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `groovy.compilation.mode`                         | string                                 | `workspace` (default), `single-file` (`singlefile` alias)                                         | Intended cross-file compilation or individual files; parsed with no production consumer found beyond the configuration helper at the audited revision.                                                                                                                                   |
| `groovy.compilation.incrementalThreshold`         | integer                                | 50; number converted to int                                                                       | Intended threshold for incremental compilation based on file count; parsed, helper has no production caller found.                                                                                                                                                                       |
| `groovy.compilation.maxWorkspaceFiles`            | integer                                | 500; number converted to int                                                                      | Workspace compilation file cap.                                                                                                                                                                                                                                                          |
| `groovy.compilation.cacheMaxEntries`              | integer                                | 300; minimum 1                                                                                    | Closed ASTs are evicted least recently used; open documents retained.                                                                                                                                                                                                                    |
| `groovy.server.maxNumberOfProblems`               | integer                                | 100                                                                                               | Diagnostic cap, coerced to at least 0 in result production. See [diagnostics orchestrator](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/diagnostics/DiagnosticsOrchestrator.kt#L244). |
| `groovy.languageServer.engine`                    | string                                 | `native` (default), `core` (legacy alias), `openrewrite` (experimental parser selection)          | Hover-engine selection. Native is the maintained default; alias source describes removal planned in 0.5.6. Current instance is observable through runtimeFacts.                                                                                                                          |
| `groovy.java.home`                                | string/path or omitted                 | omitted                                                                                           | Custom Java home for Gradle import, not the JVM already running GLS.                                                                                                                                                                                                                     |
| `groovy.language.version`                         | string or omitted                      | omitted                                                                                           | Groovy version request for runtime selection; example `"4.0.28"`; effective version depends on observed runtime and worker availability.                                                                                                                                                 |
| `groovy.mode`                                     | string                                 | `auto` (default), `groovy`, `jenkins`                                                             | Language/framework-specific mode.                                                                                                                                                                                                                                                        |
| `groovy.server.logLevel`                          | string                                 | `error`, `warn`, `info` (default), `debug`, `trace`                                               | Applied at startup.                                                                                                                                                                                                                                                                      |
| `groovy.trace.server`                             | string                                 | `off` (default), `messages`, `verbose`                                                            | Parsed; server tracing effect unverified. The editor may implement independent transport tracing.                                                                                                                                                                                        |
| `groovy.codenarc.enabled`                         | boolean                                | true                                                                                              | CodeNarc static analysis.                                                                                                                                                                                                                                                                |
| `groovy.codenarc.propertiesFile`                  | string/path or omitted                 | omitted                                                                                           | Explicit CodeNarc properties file, e.g. `/path/to/codenarc.properties`. The server sanitizes properties before analysis. Workspace Groovy rulesets are never evaluated.                                                                                                                  |
| `groovy.codenarc.autoDetect`                      | boolean                                | true                                                                                              | Detect project-specific rulesets.                                                                                                                                                                                                                                                        |
| `groovy.diagnostics.providers.enabled`            | string array or comma-separated string | empty                                                                                             | Explicitly enable provider IDs.                                                                                                                                                                                                                                                          |
| `groovy.diagnostics.providers.disabled`           | string array or comma-separated string | empty                                                                                             | Disable provider IDs, even if enabled explicitly.                                                                                                                                                                                                                                        |
| `groovy.diagnostics.rules.enabled`                | string array or comma-separated string | empty                                                                                             | Explicitly enable rule IDs.                                                                                                                                                                                                                                                              |
| `groovy.diagnostics.rules.disabled`               | string array or comma-separated string | empty                                                                                             | Explicitly disable rule IDs.                                                                                                                                                                                                                                                             |
| `groovy.diagnostics.rules.analysisTypes.enabled`  | string array or comma-separated string | empty = all; `AST`, `HEURISTIC`, `SEMANTIC`                                                       | Allowlist of analysis types.                                                                                                                                                                                                                                                             |
| `groovy.diagnostics.rules.analysisTypes.disabled` | string array or comma-separated string | empty; same values                                                                                | Blocklist of analysis types.                                                                                                                                                                                                                                                             |
| `groovy.gradle.buildStrategy`                     | string                                 | `auto` (default), `bsp`, `bsp_preferred`, `bsp-preferred`, `native`, `native_only`, `native-only` | Build strategy when importing. BSP must separately be enabled at launch.                                                                                                                                                                                                                 |
| `groovy.gradle.targetClasspaths.enabled`          | boolean                                | false                                                                                             | Additional Gradle Tooling API operation for source-set-specific compile classpaths; machine-scoped in VS Code.                                                                                                                                                                           |
| `groovy.gradle.daemon.idleTimeoutMinutes`         | integer                                | 10; positive values capped at 180                                                                 | Gradle daemon idle lifetime for resolution. Nonpositive/missing values use default.                                                                                                                                                                                                      |

String enums above are generally case-insensitive and unknown values fall back to defaults. Numeric fields accepted as a
JSON number are converted to integer; the table specifies intended integral inputs. Diagnostic set values are trimmed
and deduplicated. Unknown analysis types are ignored. Precedence for rules is disabled rule ID, enabled rule ID,
disabled analysis type, allowed analysis types, rule's default enablement. Provider precedence is disabled ID, enabled
ID, provider default.

Sources:
[engine choices](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/engine/config/EngineConfiguration.kt),
[language mode](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/GroovyMode.kt),
[provider selection](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/DiagnosticConfig.kt),
[rule selection](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/DiagnosticRuleConfig.kt),
[analysis types](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/diagnostics/rules/DiagnosticRule.kt),
[Gradle strategy](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/GradleBuildStrategy.kt).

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
[server configuration](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/ServerConfiguration.kt),
[worker validation](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/worker/WorkerRouterFactory.kt),
[inlay configuration](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/InlayHintsConfiguration.kt).

The VS Code adapter's settings map uses a subset of these keys, renames its `groovy.jenkins.*` settings to `jenkins.*`,
and resolves some paths. Settings like `groovy.format.enable` are forwarded but have no server parser entry. In
particular the adapter's Gradle strategy getter type includes `gradle` and `maven`, which are not recognized by the
server parser; the server falls back to auto. Consult
[client settings map](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/editors/code/client/src/server/client.ts#L407)
and
[manifest](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/editors/code/package.json)
for editor-specific settings and scope.

## Jenkins integration

| Server key                      | Type                   | Default                                                                                                           | Accepted values and meaning                                                                                                                        |
| ------------------------------- | ---------------------- | ----------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------- |
| `jenkins.filePatterns`          | string array           | `["Jenkinsfile","Jenkinsfile.*","Jenkinsfile-*","Jenkinsfile_*","*.jenkinsfile","*.Jenkinsfile","vars/*.groovy"]` | File patterns for Pipeline treatment. Empty list is accepted.                                                                                      |
| `jenkins.sharedLibraries`       | object array           | empty                                                                                                             | Each legacy entry requires `name` and `jar` strings; optional `sourcesJar`. Typed `source` is disabled, and mixing it with jar fields is rejected. |
| `jenkins.gdslPaths`             | string array           | empty                                                                                                             | GDSL paths; the VS Code adapter resolves the globs relative to its workspace.                                                                      |
| `jenkins.gdslExecution.enabled` | boolean                | false                                                                                                             | GDSL execution is explicit opt-in; trusted inputs only.                                                                                            |
| `jenkins.pluginsTxtPath`        | string/path or omitted | omitted                                                                                                           | Override plugin list discovery (e.g. `jenkins/plugins.txt`).                                                                                       |
| `jenkins.plugins`               | string array           | empty                                                                                                             | Additional plugins, e.g. `"workflow-cps:4000.v5198556e9cea_"` (illustrative format, verify actual version).                                        |
| `jenkins.includeDefaultPlugins` | boolean                | true                                                                                                              | Built-ins: workflow-basic-steps, workflow-durable-task-step, pipeline-model-definition, workflow-cps.                                              |
| `jenkins.plugins.file`          | string/path or omitted | omitted                                                                                                           | Metadata-service plugin list file, distinct from plugin discovery override.                                                                        |
| `jenkins.metadata.file`         | string/path or omitted | omitted                                                                                                           | Pre-extracted Jenkins metadata JSON.                                                                                                               |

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
[Jenkins config](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/JenkinsConfiguration.kt),
[plugin configuration](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/plugins/PluginConfiguration.kt),
[discovery](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/plugins/PluginDiscoveryService.kt),
[metadata loader](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/JenkinsMetadataService.kt),
[GDSL execution path](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/JenkinsContext.kt#L378).

## Gradle, Maven and environment

The server supports Gradle native import, optional BSP, and Maven import according to the detected workspace. Build
scripts, wrappers/plugins and BSP launch commands can execute workspace-controlled code. For client integration, use
`--trust-from-client` on a supported server, and convey user authority explicitly. See
[trust protocol](trust-protocol.md). Gradle import settings are listed above. There are no Maven-specific keys in
ServerConfiguration.fromMap; Maven uses its build/toolchain inputs and local environment.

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
[native launcher POSIX](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/launcher/src/posixMain/kotlin/com/github/albertocavalcante/gvy/launcher/Main.kt),
[Windows launcher](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/launcher/src/mingwX64Main/kotlin/com/github/albertocavalcante/gvy/launcher/Main.kt),
[Gradle resolver](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/gradle/GradleDependencyResolver.kt),
[Maven repository](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/maven/AetherSessionFactory.kt),
[Maven CLI launch](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/maven/MavenCliLaunch.kt),
[Jenkins plugin config](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/config/JenkinsPluginConfiguration.kt),
[ProcessHome](https://github.com/albertocavalcante/gvy/blob/045174392b7ca0aa6c79f337c4ece9a83df146ab/common/src/main/kotlin/com/github/albertocavalcante/gvy/common/home/ProcessHome.kt).

For process launch and diagnostic commands, see [CLI reference](cli-reference.md). For optional requests and
notifications, see the [protocol extensions](protocol-extensions.md).
