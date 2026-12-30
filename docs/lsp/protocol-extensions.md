<!-- SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Language server protocol extensions

Audited development-server registration at
[6bf288e2b](https://github.com/albertocavalcante/gvy/commit/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1). These are
optional JSON-RPC extensions to LSP. First shipped versions are unverified. The linked runtime facts and server stats
contracts specify their own independent schema version. The registration includes 12 incoming requests, two incoming
notifications and two outgoing notifications. Live wire and packaged compatibility checks remain unverified.

Use standard LSP initialize/initialized/shutdown/exit, document synchronization, diagnostics and navigation. For
optional extensions, support must be established for the selected server/client pair; older versions may return
MethodNotFound. JSON field names below are case-sensitive. Required URI fields use protocol URIs, not native path
strings, except explicit path fields.

Primary server wire registration:
[GroovyLanguageServer](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/GroovyLanguageServer.kt#L473).
Server-to-client registration:
[GroovyLanguageClient](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/GroovyLanguageClient.kt).
Tooling contract mirror:
[GroovyLspApi](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/tests/lsp-client/kotlin/com/github/albertocavalcante/gvy/gls/testing/api/GroovyLspApi.kt).

## Read-only observability

| Client → server request   | Parameters                                                                         | Result                                                                                                         | Status                              |
| ------------------------- | ---------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------- | ----------------------------------- |
| `groovy/runtimeFacts`     | none                                                                               | object, `schemaVersion: 1`; actual runtime, embedded build identity, hover engine state                        | Tooling, read only                  |
| `groovy/serverStats`      | none                                                                               | object, `schemaVersion: 1`; embedded build identity, startup timings and compilation dispatch counts           | Tooling, read only                  |
| `groovy/awaitDiagnostics` | `uri: string` absolute URI; optional `version: int32`                              | terminal diagnostics result for current buffer/config generation                                               | Instrumentation, cancellable waiter |
| `groovy/ast`              | `uri: string`, `parser: "core" or "native"`, optional `expectedSourceHash: string` | `ast: string` (JSON-encoded tree), `parser: string`, optional `documentVersion: integer`, `sourceHash: string` | AST viewer                          |

### Runtime facts

Full [runtime-facts contract](runtime-facts.md). The result has:

- `runtime` containing `processState`/optional `processId`, `javaState`/optional `javaFeature` and `javaVersion`,
  `heapState`/optional `maxHeapBytes`.
- `build` containing `versionState`/optional `version`, `commitState`/optional `commit`, `dirtyState`/optional `dirty`.
- `hoverEngine` containing `configured`, `state`, optional `instantiated`. States `known`, `unknown`,
  `not_instantiated`. OpenRewrite configuration ID is `openrewrite`, instantiated ID is `rewrite`.

Runtime/build states are `known`, `unknown`, `malformed`; absent unknown/malformed values are intentional. Positive
numeric identity/heap fields fit JS safe integers. The engine snapshot is current observation, with no attribution to
earlier hover. Initial engine application during initialized may occur after initialize response. No environment values,
paths or project content in this receipt.

### Server stats

Full [server-stats contract](server-stats.md). The result contains the same build stamp and `startup` with optional
`serverStartJvmUptimeMs`, `observedOffsetMs`, and `phases` (each `name`, `status`, optional `startOffsetMs`, optional
`durationMs`). All values are milliseconds. `serverStartJvmUptimeMs` is the JVM uptime when the server recorder was
created. `observedOffsetMs` is elapsed time since server creation; phase start offsets and durations use the monotonic
clock. Phase names are `lsp.initialize`, `workspace.setup`, `dependencies.resolve`, `workspace.model.publish`,
`workspace.index`, `workspace.compile`. Statuses are pending, running, completed, failed, cancelled, skipped. First
actual run only; later reimports are not timing samples. Completed means step returned. Payload excludes paths, project
identifiers and exception strings.

Both no-parameter requests are used by
[startup measurement tools](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/tools/perf/startup-stats.md).
Before initialize they fail with ServerNotInitialized; after shutdown starts, InvalidRequest. The same explicit
lifecycle check applies to awaitDiagnostics and prepareFileExecution.

Example JSON-RPC request (body, before framing):

```json
{ "jsonrpc": "2.0", "id": 1, "method": "groovy/runtimeFacts" }
```

### Terminal diagnostics

`groovy/awaitDiagnostics` validates URI and version (32-bit integral number, numeric representation at most 64
characters; absent/null version allowed). InvalidParams for invalid input and ContentModified when the requested
analysis is unavailable. Request cancellation cancels its waiter independently of diagnostics work. Result fields are
`uri`, nullable `version`, `runId`, `configurationGeneration`, `diagnostics: Diagnostic[]`, `providerIds: string[]`,
`failures`, `skippedProviderIds: string[]`, optional `compilerOutcome`, `sourceMembershipKnown`,
`sourceVisibilityKnown`, and `complete: true`. `skippedProviderIds` names providers that are listed in `providerIds` but
were not run because the source was not compiled. It was added after the audited revision, in
[bbd11a7b9](https://github.com/albertocavalcante/gvy/blob/bbd11a7b9297606efb0bd3a5279679d98bc010d6/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/diagnostics/DiagnosticsRunResult.kt).
Completion is terminal evidence, not a clean result: check `skippedProviderIds`, `failures` and the compiler status
first.

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "method": "groovy/awaitDiagnostics",
  "params": { "uri": "file:///workspace/Example.groovy", "version": 3 }
}
```

Sources:
[request validation](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/diagnostics/DiagnosticsRequestHandler.kt),
[result DTO](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/diagnostics/DiagnosticsRunResult.kt).
The terminal query is used by test/harness tooling; standard push diagnostics remains the editor baseline. Standard pull
diagnostics is tracked in [#2948](https://github.com/albertocavalcante/gvy/issues/2948).

### AST

The document must be open. The expected source hash guards against stale results. Invalid parameters produce
InvalidParams, changed document/hash ContentModified, unavailable canonical AST RequestFailed. The returned ast is a
JSON string to decode, independent of the standard document outline. The core AST view remains a distinct request option
from legacy core hover-engine settings.

Sources:
[AST handler and DTO](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/ast/AstRequestHandler.kt),
[VS Code AST consumer](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/client/src/features/ast/AstProvider.ts).

## Execution plans and testing

Every request below is client → server. A returned command or plan describes a proposed invocation. Adapters are
responsible for authority, validating paths/workspace identity, and executing it only under their normal
trusted-workspace workflow.

| Method                        | Params (string fields unless stated)                                                         | Result                                                                                                                                                                                          |
| ----------------------------- | -------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `groovy/prepareFileExecution` | URI, document version, action run/compile, trust and optional plan selection/options (below) | FileExecutionResponse                                                                                                                                                                           |
| `groovy/discoverTests`        | `workspaceUri`                                                                               | Array of suites: `uri`, `suite` qualified name, `line` integer **1-based**, `tests` array of `{test,line}`, `inheritsTests` boolean default false (true means list omits inherited methods).    |
| `groovy/runTest`              | `uri`, `suite`, optional `test` (omit/null = entire suite), `debug` boolean default false    | `executable`, `args: string[]`, `cwd`, `env: Record<string,string>` default empty. Client executes.                                                                                             |
| `groovy/getBuildToolInfo`     | `workspaceUri`                                                                               | `name` gradle/maven/bsp/unknown, `detected` boolean, `supportsTestExecution`, `supportsDebug`, `supportsCoverage` boolean flags default false. Provisional; no production VS Code caller found. |
| `groovy/getTestResults`       | `workspaceUri`, optional `modifiedSinceMillis` integer epoch milliseconds                    | `results` and `summary`, parsed reports, currently Maven Surefire/Failsafe.                                                                                                                     |
| `groovy/getCoverage`          | `workspaceUri`                                                                               | `files` and `summary`, JaCoCo XML report data.                                                                                                                                                  |

Test discovery and plans are consumed by VS Code testing APIs. Build-tool info has a typed client wrapper but no
observed UI caller, see [#2954](https://github.com/albertocavalcante/gvy/issues/2954). The current test planning and
build-tool-info delegate uses the workspace manager root; runTest returns InvalidParams when no root exists,
InternalError when no manager/tool or command exists, and getBuildToolInfo returns unknown/detected=false when absent.
Multi-root limitations tracked in [#726](https://github.com/albertocavalcante/gvy/issues/726) and
[#2144](https://github.com/albertocavalcante/gvy/issues/2144).

Sources:
[request delegate](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/testing/TestRequestDelegate.kt),
[test wire DTOs](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/testing/TestDiscoveryDtos.kt),
[test command DTO](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/TestCommand.kt),
[result query](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/testing/GetTestResultsParams.kt),
[coverage query](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/coverage/GetCoverageParams.kt),
[client schemas](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/client/src/features/testing/TestService.ts).

### File selection and process planning

`groovy/prepareFileExecution` parameters:

| Field                                              | Type / default                        |
| -------------------------------------------------- | ------------------------------------- |
| uri                                                | string, empty                         |
| version                                            | integer, -1                           |
| action                                             | string, empty; valid run or compile   |
| trusted                                            | boolean, false                        |
| contextId, entryPoint                              | optional string                       |
| forceProject, forceEntryPoint                      | boolean, false                        |
| preparationToken, launchToken, savedScopeDirectory | optional string                       |
| options                                            | object, default empty/default options |

Options: optional strings `javaExecutable`, `projectJavaHome`, `workingDirectory`; optional string arrays
`explicitRuntime`, `localRuntime`, `bundledRuntime`; string arrays `arguments`, `jvmArguments`, `classpath` default
empty; string map `environment` default empty; `outputDirectory` string default empty.

Result `kind` is one of unavailable, choices, save, preparation, ready. Optional string fields include reason,
reasonCode, alternativeCommand, choiceType, contextLabel, runtimeLabel, token, launchToken, scopeDirectory,
outputDirectory; optional `choices` array of id/label strings and optional `process`, `compile`, `launch` process
objects (executable, string arguments array, workingDirectory, environment map). For `save`, the client saves dirty file
documents within `scopeDirectory` and retries with that directory as `savedScopeDirectory`. The VS Code client stops if
a save fails. Repeated calls supply the selected context/entry or prior token. Follow the planner and client handshake;
tokens and freshness checks are part of the contract, not interchangeable user strings.

Illustrative denied query:

```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "method": "groovy/prepareFileExecution",
  "params": { "uri": "file:///workspace/Example.groovy", "version": 3, "action": "run", "trusted": false }
}
```

Sources:
[plan DTOs and state machine](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/execution/FileExecutionPlanner.kt),
[request handler](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/execution/FileExecutionRequestHandler.kt),
[VS Code execution orchestration](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/client/src/features/fileExecution/index.ts).

### Test results and coverage response

Test results: each item has testId, name, status (SUCCESS, FAILURE, SKIPPED, ERROR), durationMs, optional output,
failureMessage, stackTrace, className; summary contains total, passed, failed, skipped, errors, durationMs. The
modification cutoff excludes reports older than the requested epoch. It is not a server-run identity.

Coverage: each file has uri, lines array (line integer (1-based), covered boolean, optional branchInfo with
covered/total integers), and summary of linesCovered, linesTotal, branchesCovered, branchesTotal. Overall summary adds
lineCoveragePercent and branchCoveragePercent. The boolean `covered` replaces misleading legacy hitCount; see
[coverage migration](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/docs/lsp/feature-support.md#coverage-response-migration).
Reports can carry project paths and test output; privacy is distinct from observability receipts. Source schemas:
[server test result DTOs](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/reports/results/src/main/kotlin/com/github/albertocavalcante/reports/results/model/TestResultModel.kt),
[server coverage DTOs](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/reports/coverage/src/main/kotlin/com/github/albertocavalcante/reports/coverage/model/CoverageModel.kt),
[TestService TypeScript contracts](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/client/src/features/testing/TestService.ts).

## Workspace data and export

| Request                         | Parameters                                                       | Result                                                                        | Support                                                                                                                                                      |
| ------------------------------- | ---------------------------------------------------------------- | ----------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `groovy/workspace/dependencies` | `workspaceUri: string`                                           | `dependencies: [{name,version,scope,path,isTransitive}]`, `buildTool: string` | VS Code Dependencies tree. Scope examples compile, runtime, test, provided; path is file URI, isTransitive boolean; buildTool gradle/maven/unknown.          |
| `groovy/exportIndex`            | `format: "SCIP" or "LSIF"`, `outputPath: string` filesystem path | string success message, file output                                           | Provisional tooling. Security/path confinement issue [#2843](https://github.com/albertocavalcante/gvy/issues/2843); CLI index preferred for offline exports. |

Sources:
[dependency DTO](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/dependencies/DependencyDtos.kt),
[dependency consumer](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/client/src/features/dependencies/DependencyService.ts),
[export DTO](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/indexing/ExportIndexParams.kt),
[export service](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/IndexExportService.kt).

## Notifications and capability handshake

| Direction       | Method                           | Params and meaning                                                                                                                                                                                                                                 |
| --------------- | -------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Client → server | `gvy/authorityChanged`           | `{execution: "granted" or "denied"}`; honoured only when launched with `--trust-from-client`; exact case; malformed/missing denies.                                                                                                                |
| Client → server | `groovy/documentAnalysisSession` | `{uri: string, sessionId: string}`; send immediately before didOpen for that incarnation. Nonempty session <=128 chars; at most 1024 pending URIs; invalid payload ignored.                                                                        |
| Server → client | `groovy/status`                  | health string (ok/warning/error, default ok), quiescent boolean (default true), optional message, filesIndexed and filesTotal integers, errorCode string, errorDetails typed object. Persistent health/readiness, legacy unsolicited notification. |
| Server → client | `groovy/documentAnalysis`        | uri, nullable version, runId integer, nullable sessionId, compiler object, providerFailures array. Terminal document analysis, negotiated.                                                                                                         |

Compiler fields: complete boolean, nullable phase/reason strings, optional sourceMembershipKnown/sourceVisibilityKnown
booleans and sourceModelMessage string. Provider failure fields: provider, message, optional configurationUri, optional
LSP range. A client checks uri, incarnation/session, version and run before applying UI status; reopen of same
URI/version must not reuse old evidence.

The server advertises `capabilities.experimental.groovyDocumentAnalysis: true` in initialize result. A client that
supports terminal analysis advertises the same boolean in its initialize capabilities. Only when negotiated should the
adapter pair the session notification with its didOpen. Rich status currently lacks equivalent explicit capability
negotiation ([#2953](https://github.com/albertocavalcante/gvy/issues/2953)).

Trust is a distinct authority channel. Without `--trust-from-client`, build import is disabled by default and
`authority` options / `gvy/authorityChanged` are ignored. With the launch flag present, the initial decision is
`initializationOptions.authority.execution` and defaults to denied. Later grants start/reimport builds; revocation
cancels where supported and drops the imported model; already executed code cannot be reversed. In socket mode every
peer is considered the launching client, so restrict socket access. See [trust protocol](trust-protocol.md).

```json
{
  "jsonrpc": "2.0",
  "method": "groovy/documentAnalysisSession",
  "params": { "uri": "file:///workspace/Example.groovy", "sessionId": "open-1" }
}
```

```json
{ "jsonrpc": "2.0", "method": "gvy/authorityChanged", "params": { "execution": "denied" } }
```

Sources:
[notification DTOs](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/GroovyLanguageClient.kt),
[status and error union](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/ServerStatus.kt),
[server registration](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/GroovyLanguageServer.kt#L473),
[client negotiation](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/client/src/server/client.ts).

## Standard executeCommand and adapter commands

The standard workspace/executeCommand advertises exactly one server command, `groovy.version`, with version display
string result. Unknown commands fail InvalidParams. Use initialize result serverInfo when possible. See
[command handler](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/GroovyWorkspaceService.kt#L98).

The server emits client-owned command IDs in standard CodeAction/CodeLens payloads: groovy.showAnalysisDetails,
groovy.retryDependencyResolution, groovy.openAnalysisConfiguration, groovy.test.run, groovy.test.debug,
groovy.test.runWithCoverage, groovy.runFile. These require local adapter handlers. Execution plans can also suggest
groovy.compileFile. No generic server executeCommand handler exists for those IDs. Track capability gating and standard
navigation under [#2950](https://github.com/albertocavalcante/gvy/issues/2950) and
[#2949](https://github.com/albertocavalcante/gvy/issues/2949).

## Unsupported client RPC calls

| Method               | Client payload    | Current status                                                                                                                                                              |
| -------------------- | ----------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `groovy/gradleTasks` | workspaceUri      | Client wrapper exists. Server handler absent; MethodNotFound disables per-client dynamic task discovery. See [#1208](https://github.com/albertocavalcante/gvy/issues/1208). |
| `groovy/execute`     | expression string | No server handler. The dormant VS Code client path was retired by [#2989](https://github.com/albertocavalcante/gvy/pull/2989).                                              |

Sources:
[Gradle task client](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/editors/code/client/src/features/gradle/GradleService.ts).
Examples such as `groovy/updateDependencies` in design notes do not establish registration.
