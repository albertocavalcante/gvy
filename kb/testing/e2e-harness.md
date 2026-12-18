# End-to-End Harness (Scaffolding)

The [hardening delivery plan](e2e-hardening-plan.md) tracks the assertion, lifecycle, protocol and coverage acceptance
gates for the current harness work.

The E2E harness drives full LSP sessions against the `groovy-lsp` process. It launches the server in **stdio** mode
(matching VS Code’s behaviour), copies a fixture workspace into a temporary directory, and executes YAML-defined steps.

## Running

```bash
./gradlew :tests:e2eTest
```

Gradle sets the following system properties for the runner:

| Property                         | Purpose                                                                |
| -------------------------------- | ---------------------------------------------------------------------- |
| `groovy.lsp.e2e.scenarioDir`     | Directory containing YAML scenarios (`tests/e2e/resources/scenarios`). |
| `groovy.lsp.e2e.execJar`         | Path to the shaded `groovy-lsp` JAR used for process launches.         |
| `groovy.lsp.e2e.serverClasspath` | Fallback classpath if the JAR is unavailable.                          |
| `groovy.lsp.e2e.mainClass`       | Fully-qualified entry point (`MainKt`).                                |
| `groovy.lsp.e2e.gradleUserHome`  | Optional override for the isolated Gradle user home used by the LSP.   |

Keep the default shared Gradle user home for the outer build so checkouts can reuse its distributions and caches. If
provisioning is unavailable, pre-install the required distribution there. On a shared host, run heavy commands through
the installed build-slot wrapper.

The harness launches the language server with an isolated Gradle user home (`build/e2e-gradle-home` by default, or
`GROOVY_LSP_E2E_GRADLE_USER_HOME` / `groovy.lsp.e2e.gradleUserHome` if set) to avoid cache lock contention with the
outer Gradle build.

## YAML DSL (initial slice)

```yaml
name: initialize-basic
description: Basic lifecycle handshake
workspace:
  fixture: empty-workspace
steps:
  - initialize: {}
  - initialized: {}
  - shutdown: {}
  - exit: {}
```

Each step is an object with a single key:

- `initialize` – issues `initialize` with optional `rootUri`, `initializationOptions` and `capabilities` (raw client
  capabilities that replace the default, or the `client.profile` capabilities; see the e2e README).
- `initialized` – sends the follow-up `initialized` notification.
- `shutdown` – performs graceful shutdown.
- `exit` – sends the `exit` notification once shutdown completes.

Fixtures live under `tests/e2e/resources/workspaces`. They are copied into a temp workspace so tests can mutate state
without affecting source files.

## Shared Test Client

The harness talks to the language server through the reusable client in
`tests/lsp-client/kotlin/com/github/albertocavalcante/gvy/gls/testing/client`. If you need to stub extra client
behaviour (for example `workspace/configuration` responses), extend that module rather than the scenario runner so unit
and e2e tests share the same LSP-facing surface.

A scenario scripts the client's answers to server-to-client requests with a top-level `client.replies` map (a `result`
of any JSON or an `error` with a chosen JSON-RPC code per method; unlisted methods keep the default). The client records
every such request, and `assert` reads them with `source: client.requests`. See the e2e README for the shape. Ordered
per-request scripts, applying edits and stateful configuration remain in #1654.

`client.profile` names a recorded real client instead. `ClientProfiles` loads its file from
`tests/e2e/resources/client-profiles/<profile>.yaml` (beside the scenario directory, so Gradle and Bazel find it the
same way), and `InitializeStepExecutor` sends the profile's capabilities on every `initialize` and installs its replies.
The profile is all-or-nothing: `Scenario` and `ClientConfig` reject `client.replies` or declared `initialize`
capabilities alongside it, so a scenario never silently mixes a real client with hand-written behaviour. The first
profile, `claude-code`, records Claude Code 2.1.332's captured `initialize` capabilities and its `-32601` replies
(observed for `window/workDoneProgress/create`, assumed for the other scriptable requests).

Two steps cover a client that disappears. `closeStdin` closes the server process's stdin without `shutdown` or `exit`.
`awaitExit` waits for the process to leave by itself, takes `timeoutMs`, `expectExitCode` and `saveAs`, and fails with a
`server still alive` assertion otherwise. Both are stdio-only (`closeServerInput` and `awaitProcessExit` on the session)
and use `Process.onExit()`, so no step sleeps. They exist for gvy#2701 (tracker #2707).

## Logging

`make e2e` runs Gradle with `--info --console=plain` and the harness ships a `logback-test.xml` (under
`tests/e2e/resources/`) that promotes harness/server logs to `INFO` while keeping other libraries at `WARN`. You should
see step-by-step progress like:

```
16:45:11.234 INFO  c.g.a.g.e.ScenarioExecutor - Running step 1 (Initialize) for scenario 'initialize-basic'
```

Shutdown requests use a dedicated timeout (`groovy.lsp.e2e.shutdownTimeoutMs`, default 30s) to let Gradle daemons close
cleanly on busy runners.

## Scenario Features

Details and examples are in [`tests/e2e/README.md`](../../tests/e2e/README.md).

- **Cursor markers**: `|^|` or `|^name|` in `openDocument.text`, full-text `changeDocument.text` and `workspace.files`
  are stripped before the server sees the text and exposed as `{{cursor}}` / `{{cursor.name}}` (UTF-16 columns).
- **Inline files**: `workspace.files` maps workspace-relative paths to text, written over the fixture before
  `initialize`; the file is indexed but not opened unless the scenario opens it.
- **Snapshots**: `expect: { snapshot: <path> }` compares with `tests/e2e/resources/snapshots/<path>`;
  `-Dgroovy.lsp.e2e.updateSnapshots=true` rewrites them locally (refused on CI and under Bazel).
- **Known failures**: `xfail: { issue, reason, match? }` keeps a scenario for an open bug in the suite. It aborts with
  the reason while it fails and fails with "appears fixed" once it passes, so the marker cannot go stale. `_`-prefixed
  files are skipped but must parse and carry a `# disabled:` header.

## Next Steps

Original byte evidence and its independent offline inspection are described in
[Inspecting original protocol evidence](wire-evidence.md).

- Add socket-mode launch as an opt-in for CLI parity.
- Add repros for the open scenario bugs (#1523-#1543) as `xfail` scenarios, one per issue.
