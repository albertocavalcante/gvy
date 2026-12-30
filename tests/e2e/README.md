# E2E Test Suite

End-to-end tests for the Groovy Language Server that verify complete LSP request/response cycles.

## Quick Start

```bash
# Focused harness controls, without assembling the fat server JAR or distribution
./gradlew :tests:harnessTest

# Run all E2E tests
./gradlew :tests:e2eTest

# Run a specific scenario
./gradlew :tests:e2eTest -Dgroovy.lsp.e2e.filter=initialize-basic

# Run with parallel forks (memory permitting)
./gradlew :tests:e2eTest -Pe2eParallelForks=4
```

`harnessTest` runs an inspected allowlist of parser, schema, assertion, scenario execution/resource and known-failure
controls. It reuses the E2E test sources and resources, but does not depend on `shadowJar` or `installDist`. Normal
compilation and thin library JAR dependencies still run as needed. It does not prove actual server transport or editor
behavior. `e2eTest` continues to run the full suite, including these controls and the artifact-dependent tests. Use
`make harness-test` for the same focused command.

## Compare semantic tokens during an edit

Run `./gradlew :tests:e2eTest --tests '*PackagedHighlightingTest' --rerun` from a clean Git commit. This uses the
[reviewed highlighting inputs](../../tools/perf/bench/corpus/highlighting.json) and the same source-verified server
launch as cold recovery. It checks full-document changes. A changed synchronization capability requires reviewing the
client replay before using that server.

For Bazel, run `//tests:e2e_test` in a clean checkout before generating local dependencies or Gradle outputs there.
Check `tools/build-info/workspace-status` first. Ignored files under source paths, including generated fixture copies
under `tests/build`, can make the source identity unknown. The packaged replay must refuse that launch. The POSIX
storage test uses an isolated directory under `/tmp` because Bazel's own temporary tree can have a `.git` ancestor. The
capture writer rejects those ancestors, including symbolic links.

The first session opens seven synthetic files. A fresh process opens the incomplete Edit buffer by itself. A third
process opens the valid version, deletes `trim()`, restores it, closes and reopens the same URI at version 1. For each
snapshot the client requests tokens immediately, waits for matching terminal diagnostics, then requires two identical
nonempty decoded answers. Look for `Highlight Edit` in the test output.

| Check                           | How to interpret it                                                                                                                                                                                                        |
| ------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| First and settled counts, drift | The first answer can be empty. Drift compares ordered tokens and modifiers even at equal counts.                                                                                                                           |
| Edit losses                     | The historical sequence was 9 → 2 → 9. Removing the call explains one loss. Six others disappeared, including the method and parameter declarations. The summary lists changed roles by zero-based line and UTF-16 column. |
| Fresh open, undo and reopen     | Compare exact normalized roles, modifiers, text and ranges. Undo has a new version. Reopening starts a new generation even when the version and text recur.                                                                |
| Capture passed                  | The evidence was consistent. The declaration losses remain a separate recovery defect tracked in [#2082](https://github.com/albertocavalcante/gvy/issues/2082).                                                            |

For private inspection on a POSIX host, export `GVY_HIGHLIGHT_CAPTURE_DIR` to a fresh absolute, canonical directory you
own outside any Git checkout, with permissions `0700`. Gradle inherits the variable. For Bazel, explicitly pass
`--test_env=GVY_HIGHLIGHT_CAPTURE_DIR --nocache_test_results` to `bazel test //tests:e2e_test`. Exporting alone does not
forward the variable to Bazel's test process. Use a new destination for each run. The three files `original.json`,
`incomplete.json` and `edits.json` use create-new only and mode `0600`. Treat them as sensitive. They include raw
protocol frames, local paths, launch facts, the negotiated legend, client versions and request identities. Keep them out
of CI uploads. Use only complete JSON from the current successful test with all three audited sessions. Each observation
indexes the ordered samples and their corresponding wire bindings. `firstNonempty` is a delivery observation. Semantic
correctness still needs the independent role rubric.

The [wire checker](kotlin/com/github/albertocavalcante/gvy/gls/e2e/HighlightWire.kt) reconstructs text and version from
transmitted events and verifies each request and response ID independently. Separate streams do not establish
cross-stream chronology. The packaged client waits for each answer before editing. Rapid replacements, late answers,
cancellation and UTF-16 range edits are synthetic controls only. No live cancellation, token delta, cross-target or
editor behavior is inferred. Run `./gradlew :tests:harnessTest --tests '*Highlight*Test'` for those controls.

## Check a scenario against controlled responses

Use `ScenarioAssertionFixture` to exercise a named result in a checked-in scenario. Pair a valid response with a near
miss. Check the failing JSONPath when the reason for rejection matters.

- `accepts` and `rejects` check a single saved value directly. They bypass notification selection.
- `replayWait` delivers events to a fresh client and returns the publication selected by a required named wait.
- `replayNotification` runs that wait and the separate assertion on its saved value. A missing assertion is an error.

Both replay methods poll only the events you supply. They use the real wait predicates with a zero timeout. They skip
earlier scenario actions, so they cannot establish which action caused a publication. Use the full scenario for ordering
and live server behavior. See `DiagnosticScenarioAssertionsTest` for examples.

Add each new server-free control class to the `harnessTest` allowlist in `tests/build.gradle.kts` and verify its JUnit
results. Keep classes that require the packaged server or CLI distribution in `e2eTest`.

```bash
./gradlew :tests:harnessTest --tests '*DiagnosticScenarioAssertionsTest'
```

## Named scenario outcomes

Named checks produce a versioned JSON outcome before JUnit reports a pass, failure or known-failure abort. The report
retains every planned, observed and blocked check, issue-linked statuses, counts, execution and cleanup outcomes.
`isSuccessful` is false for known failures, unexpected passes, blocked checks and incomplete cleanup. A skipped JUnit
test therefore does not establish successful product behavior.

Gradle logs a fresh invocation directory under `tests/build/test-results/<task>/scenario-outcomes/`; each execution
publishes a separate UUID-named JSON file there. The existing E2E result upload includes this directory. Bazel uses
`TEST_UNDECLARED_OUTPUTS_DIR/scenario-outcomes`. For direct test-runner invocation, configure the JVM property
`groovy.lsp.e2e.outcomeDir`. Synthetic runner controls must override it to a private test directory.

Only completed `.json` files are outcomes. Publication failures fail the run and retain the unpublished outcome in the
exception; they cannot be reclassified as a known product defect. Reports from a cached or earlier invocation are
historical evidence. These outcome files do not supply server artifact or source-snapshot provenance on their own;
packaged recovery replays must capture and bind that evidence separately.

`SemanticTokenDecoder` is a test-only oracle for full-document token responses. Supply the initialized legend and the
exact authored source for that request. It validates UTF-16 tuples, bounds, surrogate boundaries and non-overlap,
including LF, CRLF and CR input. Omitted position encoding uses the LSP UTF-16 default; other encodings are rejected.
Its pure mutation tests establish decoding behavior, not product recovery or request/source provenance. The packaged
recovery workload must still bind request identities and assert current names, kinds and spans.

`ColdIncompleteBufferRecoveryTest` launches a fresh packaged stdio process and empty workspace for each cold first
feature, using unsaved handwritten source. Valid controls and malformed LF/CRLF cases exercise exact class tokens, hover
ranges, outline ranges and declared enum members. The sealed named report includes launch/runtime facts, initialized
capabilities, original bounded wire and request/source bindings. Missing or inconsistent evidence fails the test; these
requests do not provide response document versions where LSP omits them. Dirty packaged sources are rejected by the
existing launch verifier, so commit the test source before a qualifying packaged run.

This is the cold replay slice of M0.1a. Warm edits, reused-version reopen, actual supplementary-character coordinates
and shadowed/unknown completion receivers still require their own packaged controls. Pure decoder tests do not close
those gates. Passing-test server-log diagnostic coverage remains tracked in #1603.

The named `diagnostics.integrity` control checks terminal URI/version, completion, provider failures and source bounds;
it preserves all supplied diagnostic metadata in the bound response. It does not establish the expected syntax-error
location or attribution. Those semantic diagnostic assertions remain part of #2082's open workload gates.

The initial packaged baseline observed missing before-anchor facts with 26 passed, 6 failed and 6 blocked checks. After
classifying only those observed failures, the next run reached all after-anchor checks: 26 passed, 6 known failures, 6
failed and none blocked. The final issue-linked metadata therefore covers only measured missing class tokens, absent
class hovers and absent outline declarations in malformed buffers. The server answered those hovers with empty content
then; it now answers `null`, the protocol's "no hover", and the metadata names that. Valid controls and enum completion
remain required. Any unexpected pass fails until the corresponding metadata is removed; known failures never make
`isSuccessful` true.

The Make targets inherit the outer build's Gradle user home, preserving shared caches and daemons. Server processes
still use the harness's isolated runtime Gradle home unless a scenario explicitly configures one.

The `e2eTest` task always starts a fresh test process, including filtered invocations and snapshot update runs. It does
not reuse cached test results or report itself as up-to-date: those results cannot establish the current server,
transport or host-tool readiness. Compilation and server packaging retain their normal caches. Use the focused
`harnessTest` task for cacheable harness controls.

## Architecture

```
tests/e2e/
├── kotlin/                    # Test harness implementation
│   └── .../e2e/
│       ├── ScenarioRunnerTest.kt    # JUnit test factory
│       ├── ScenarioLoader.kt        # YAML scenario parser
│       ├── ScenarioExecutor.kt      # Step execution engine
│       ├── StepExecutors.kt         # Individual step handlers
│       ├── ScenarioContext.kt       # Runtime state & assertions
│       ├── JsonBridge.kt            # JSON conversion utilities
│       └── LanguageServerSessionFactory.kt  # Server lifecycle
├── resources/
│   ├── scenarios/             # YAML test scenarios
│   └── fixtures/              # Test workspaces
└── README.md                  # This file
```

## Server Launch Modes

| Mode        | Description                            | Boundary exercised                         |
| ----------- | -------------------------------------- | ------------------------------------------ |
| `stdio`     | Starts a separate server JVM           | Subprocess transport and process lifecycle |
| `inProcess` | Creates the server inside the test JVM | In-memory transport and shared JVM state   |

For `stdio`, `server.args` follows the `lsp stdio` command and `server.env` overrides inherited environment values. An
explicit `GRADLE_USER_HOME` also overrides the isolated runtime home; otherwise the harness must prepare an isolated
home successfully. Bazel uses `TEST_TMPDIR` for that default. The server JVM defaults to a 1 GiB maximum heap.
In-process mode rejects process arguments and environment overrides, since it shares the test JVM.

`LanguageServerSession.exit()` waits for the process exit or in-process exit callback and checks its code (zero by
default). Closing a session releases its resources independently, so failed scenarios can be cleaned up without claiming
a successful protocol exit. The YAML `exit` step expects code zero; nonzero expectations currently use the Kotlin
session API.

`stdio` remains the default. Select `inProcess` for scenarios intended to share the test JVM:

```yaml
server:
  mode: inProcess
```

Server initialization still runs in either mode. Keep subprocess transport and lifecycle controls in `stdio`; an
in-process pass does not verify those boundaries. Measure the selected scenario set before changing its mode or fork
count.

## Scenario Format

Scenarios are YAML files defining LSP interaction sequences:

```yaml
name: example-test
description: Brief description of what this tests
server:
  mode: stdio          # or inProcess
workspace:
  fixture: my-fixture  # Directory under resources/workspaces/ or resources/fixtures/
  files:               # Optional inline files written over the fixture before initialize
    src/Helper.groovy: |
      class |^helper|Helper {}
steps:
  - initialize: {}
  - initialized: {}
  - openDocument:
      path: src/Main.groovy
      languageId: groovy
      version: 1
      text: |
        println "Hello"
  - request:
      method: textDocument/hover
      params:
        textDocument:
          uri: '{{workspace.uri}}/src/Main.groovy'
        position: { line: 0, character: 0 }
      saveAs: hoverResult
  - assert:
      source: hoverResult
      checks:
        - jsonPath: $.contents.value
          expect: { type: CONTAINS, value: "println" }
  - shutdown: {}
  - exit: {}
```

## Available Step Types

| Step               | Description                                                                     |
| ------------------ | ------------------------------------------------------------------------------- |
| `initialize`       | Sends `initialize` with optional `initializationOptions` and `capabilities`     |
| `initialized`      | Sends `initialized` notification                                                |
| `shutdown`         | Sends `shutdown` request                                                        |
| `exit`             | Sends `exit` notification                                                       |
| `closeStdin`       | Closes the server process's stdin without `shutdown` or `exit` (stdio only)     |
| `awaitExit`        | Waits for the server process to exit by itself (stdio only)                     |
| `openDocument`     | Opens a document via `textDocument/didOpen`                                     |
| `changeDocument`   | Modifies a document via `textDocument/didChange`                                |
| `saveDocument`     | Saves a document via `textDocument/didSave`                                     |
| `closeDocument`    | Closes a document via `textDocument/didClose`                                   |
| `writeFile`        | Creates or overwrites a file on disk; sends nothing to the server               |
| `deleteFile`       | Deletes a file on disk; sends nothing to the server                             |
| `request`          | Sends a request through the configured protocol route and captures its response |
| `notification`     | Sends any LSP notification                                                      |
| `waitNotification` | Waits for a notification from the server                                        |
| `assert`           | Asserts conditions on saved results                                             |
| `completion`       | Sends `textDocument/completion` at `position` or `line`/`character`             |
| `rename`           | Sends `textDocument/rename` at `position` or `line`/`character`                 |
| `codeAction`       | Sends `textDocument/codeAction` with a range and response checks                |
| `formatting`       | Sends `textDocument/formatting` with formatting options and response checks     |
| `wait`             | Pauses for the configured duration in milliseconds                              |
| `downloadPlugin`   | Downloads a Jenkins plugin and stores its path                                  |
| `goldenAssert`     | Compares an output file with a checked-in golden file                           |
| `cli`              | Runs a command with captured stdout, stderr and exit status                     |

Cursor markers (`|^|`, `|^name|`) in `openDocument.text`, full-text `changeDocument.text` and `workspace.files` are
stripped before the server sees the text. There is no escape syntax, so text such as `~/(a|^b|c)/` is read as a marker.
See [Cursor Markers and Inline Files](resources/scenarios/README.md#cursor-markers-and-inline-files).

### Client capabilities on `initialize`

`initialize` sends the harness default client capabilities (nested document symbols only) unless the step declares its
own. A declared `capabilities` object replaces the default and reaches the server as written, so unknown keys and even
invalid shapes such as `false` or `[]` survive for negative protocol tests. Placeholders such as `{{workspace.uri}}` are
interpolated. A string that is exactly one placeholder takes the value's JSON type, and an unknown placeholder fails the
step. Omitting `capabilities` keeps today's behavior.

```yaml
steps:
  - initialize:
      capabilities:
        textDocument:
          definition: { linkSupport: true }
```

The object is not merged with the default: add `textDocument.documentSymbol.hierarchicalDocumentSymbolSupport: true`
yourself if the scenario needs nested symbols. See `initialize-capabilities-definition-link` for an end-to-end example.
Declared capabilities only change what the server is told. By default the harness client still answers
`workspace/configuration`, `client/registerCapability`, `window/workDoneProgress/create`, `workspace/applyEdit` and
`workspace/workspaceFolders` itself, so a server that consults a capability is exercised against a client that
over-delivers. To behave like an agent client, script the replies (next section) or name a
[client profile](#client-profiles).

### Scripted client replies

A top-level `client.replies` map scripts how the harness client answers requests the server sends to it, including
JSON-RPC errors. Each entry is keyed by method and has exactly one of `result` (any JSON, `null` included) or `error`
(`code` integer, `message` string, optional `data`). Methods that are not listed keep the default answer, and a listed
method gets the same reply for every request. Placeholders such as `{{workspace.uri}}` are interpolated. Scriptable
methods: `window/showMessageRequest`, `window/workDoneProgress/create`, `workspace/workspaceFolders`,
`workspace/configuration`, `workspace/applyEdit`, `client/registerCapability`, `client/unregisterCapability`.

```yaml
client:
  replies:
    # What Claude Code does: decline with "method not found".
    window/workDoneProgress/create:
      error: { code: -32601, message: Unhandled method window/workDoneProgress/create }
    workspace/configuration:
      result: [null]
steps:
  - initialize:
      capabilities: { workspace: { configuration: false } }
```

Every server-to-client request is recorded with its method and params, scripted or not, and an `assert` step reads the
list with `source: client.requests`, e.g. `$[?(@.method == 'window/workDoneProgress/create')]`. Notifications are not in
that list; use `waitNotification` for them. The reply is installed when `initialize` runs. See
`repro-lifecycle-progress-without-capability` for an end-to-end example. The remaining client behavior in #1654
(applying edits, stateful configuration, ordered scripts per request) is still open.

### Client profiles

`client.profile` makes the harness client behave like a recorded real client in one line. The profile supplies the
`initialize` capabilities of every `initialize` step and the replies to every scriptable server request.

```yaml
client:
  profile: claude-code
steps:
  - initialize:
      initializationOptions: { groovy.codenarc.enabled: false } # options stay the scenario's own
```

- `claude-code`: Claude Code 2.1.332. No dynamic registration, no `workspace/configuration` and no work-done progress;
  every scriptable server request is answered with error `-32601` and the message `Unhandled method <method>`.

Each profile is one documented file, [`resources/client-profiles/<profile>.yaml`](resources/client-profiles/), holding
the captured `capabilities` and the `replies`. Its header says which client version and capture it records. A profile is
complete, so a scenario that names one cannot also declare `client.replies` (not even `{}`) or `capabilities` on any
`initialize` step: the scenario fails to parse with a message naming the conflict. To deviate from a real client, drop
the profile and spell out both. A profile does not set `initializationOptions`, `clientInfo`, workspace folders or the
order of client messages. The Kotlin DSL takes `client { profile(ClientProfile.CLAUDE_CODE) }`.

### Closing the server's stdin and awaiting its exit

`exit` sends the LSP `exit` notification and waits. To model a client that crashes or is killed, the server's input just
ends, so two steps work without sending anything:

```yaml
steps:
  - closeStdin: {}              # closes the server process's stdin; closing twice is harmless
  - awaitExit:
      timeoutMs: 5000           # optional, default 5000
      expectExitCode: 0         # optional; omitted accepts any exit code
      saveAs: exit              # optional; saves { "exitCode": <n> }
```

`awaitExit` waits for the process to exit on its own. When it does not, the step fails with an assertion whose message
starts `server still alive`, so an `xfail` can pin it with `match`. Both steps need a stdio server and fail fast against
the in-process server, which has no process. A scenario that ends without `exit` still stops the server process when it
finishes. See `repro-lifecycle-stdin-eof-exits-promptly` (a client that disappears) and
`lifecycle-shutdown-exit-awaited` (`awaitExit` against a server that was sent `shutdown` and `exit`).

## Snapshots

`expect: { snapshot: hover/println.md }` compares a value with a checked-in file under `resources/snapshots/`. Workspace
locations are normalized, and `-Dgroovy.lsp.e2e.updateSnapshots=true` rewrites files locally (never on CI or Bazel). See
[snapshots/README.md](resources/snapshots/README.md).

## Known failures (`xfail`) and disabled scenarios

A scenario for a bug that is not fixed yet carries an `xfail` block instead of being disabled:

```yaml
name: hover-type-inference
xfail:
  issue: 432                        # gvy issue that tracks the bug (required)
  reason: hover shows no inferred type  # what is wrong (required)
  match: "Actual:.*Variable"        # optional regex the failure message must contain
```

- It runs as `[xfail gvy#432] hover-type-inference`. An assertion failure or an LSP error response (or a timeout, only
  when `match` is set) is reported as aborted (skipped) with the reason; any other error (bad YAML, crashed server)
  still fails, and so does a failure whose message does not match `match`.
- When the scenario passes, the test **fails** with `gvy#432 appears fixed: remove xfail from <file>`. Remove the block
  (and close or update the issue) in the fix that makes it pass.
- Request and notification-wait timeouts are capped at 15 seconds so a hung request does not eat shard time.
  `initialize` and the `groovy/status` readiness wait are never capped, since a slow machine would otherwise fail the
  scenario.
- Write `match` so it describes the expected failure (for example the actual value), not just the assertion path; a
  timeout needs one because it can also be caused by a slow machine.
- Unknown keys under `xfail` are rejected.

Prefer `xfail` to the `_` filename prefix. A `_`-prefixed file is skipped by the runner but must still parse and must
start with a `# disabled: <reason or issue>` comment (checked by `ScenarioCatalogTest`).

### Scorecard in CI

Every pull request and push to `main` shows the scenario scorecard in the summary of its **Smoke Test (ubuntu-24.04)**
job: first the delta against the base branch commit the pull request was tested against (scenarios added or removed,
known failures added or fixed, regressions, disabled scenarios, with issue numbers), then the full scorecard in a
collapsed block. The two reports are also uploaded as the `scenario-scorecard` artifact. Run
`tools/quality/scorecard_ci.sh` or `tools/quality/scenario_scorecard.py` locally to produce the same output.

On a pull request, one row of the delta fails the build: a scenario that is **removed or disabled** (a deleted file, a
file renamed or moved to another path, or a `_` prefix added). Otherwise a deleted or disabled scenario would pass every
test silently. A scenario that regresses to a known failure is not gated here, because the end-to-end tests already fail
on it. Deleting the whole scenario directory also fails. Pushes to `main` are never blocked. When no delta could be
computed (no base commit, a scenario file that does not parse, or a tool error) the gate claims nothing; an invalid
scenario file fails the end-to-end tests instead.

When the removal is intended, acknowledge it and re-run the job:

1. Add the `scorecard-ack` label to the pull request, for example
   `gh pr edit <number> --repo albertocavalcante/gvy --add-label scorecard-ack`.
2. Re-run the failed jobs of the CI run (`gh run rerun <run-id> --failed`). The gate reads the labels when it runs, so
   the re-run passes with a warning instead of an error.

The label acknowledges every removal in the pull request, including ones pushed after it was added. Remove it if a later
push should be checked again. The label is defined in `tools/github-issues/github-labels.json`.

## Assertion Syntax

```yaml
checks:
  - jsonPath: $.some.path
    expect: { type: EQUALS, value: "expected value" }
  - jsonPath: $.array
    expect: { type: CONTAINS, value: "item" }
  - jsonPath: $.field
    expect: { type: MATCHES_REGEX, value: "pattern.*" }
  - jsonPath: $.optional
    expect: { type: EXISTS }
  - jsonPath: $.size
    expect: { type: SIZE, value: 5 }
    message: Shown when the check fails # belongs to the check, not to `expect`
```

`expect` accepts `type` (an `ExpectationType` from `Scenario.kt`), `value` and `values`, or a standalone `snapshot`
path. Unknown fields are rejected, so `expect: { contains: "x" }` fails during scenario loading. Equality requires a
`value`; `value: null` represents JSON null. An empty `expect: {}` checks existence. See the
[scenario schema notes](resources/scenarios/README.md) for validation details.

## Variable Interpolation

Use `{{variable}}` syntax to reference runtime values:

```yaml
- openDocument:
    uri: '{{workspace.uri}}/src/File.groovy'
    text: 'println "{{someValue}}"'
```

Built-in variables:

- `{{workspace.uri}}` - Workspace root URI
- `{{workspace.path}}` - Workspace root path
- `{{outside.uri}}`, `{{outside.path}}` - A directory next to the workspace, outside it (no trailing slash); see
  [Changing files on disk](resources/scenarios/README.md#changing-files-on-disk-without-telling-the-server)
- `{{cursor}}`, `{{cursor.name}}` - Cursor marker positions, with `.line`, `.character`, `.uri` and `.path`

A string that is exactly one placeholder keeps the value's JSON type: `position: "{{cursor.name}}"` sends an object.

## Execution limits

Each scenario has a 300000 ms deadline, starting before workspace preparation and covering server startup and all steps.
Set `-Dgroovy.lsp.e2e.scenarioTimeoutMs=<milliseconds>` to change it. The value must be a positive integer; explicit
blank or invalid values fail before setup.

Expiration interrupts the scenario worker; interrupted request waits cancel their unfinished RPC futures. The harness
allows a 30-second worker-cleanup grace. If an owned worker does not exit, the failure reports cleanup as unconfirmed.
This infrastructure failure cannot satisfy `xfail`.

The language server starts on first use, so CLI-only scenarios avoid an unused LSP session. CLI steps own their direct
child process and streams on success and failure. Direct-process exit confirmation retries interruption within a
five-second budget and restores the signal after cleanup. Capture-reader shutdown has a separate five-second budget; a
shared CLI cleanup budget is still part of [#1670](https://github.com/albertocavalcante/gvy/issues/1670). CLI steps
capture stdout and stderr concurrently, with a default 1048576-byte limit per stream. Set
`-Dgroovy.lsp.e2e.cliOutputLimitBytes=<bytes>` to an ASCII decimal integer from 1 through 16777216; explicit blank or
invalid values fail before launch. Within the budget, the complete output strings remain available for assertions.
Overflow fails as a harness error before assertions, with the stream name, limit, observed-byte lower bound and a sample
of at most 256 captured bytes. Cleanup reports direct-process and reader termination as confirmed or unconfirmed;
descendant containment remains open in [#1670](https://github.com/albertocavalcante/gvy/issues/1670).

## Performance Considerations

1. **Memory**: Budget for the test JVM and each active server JVM. The `stdio` server defaults to a 1 GiB maximum heap;
   other JVM allocations also use memory.
2. **Parallelism**: Local `e2eTest` runs default to one worker. GitHub Actions defaults to two workers on macOS/Windows
   and three on Linux. `-Pe2eParallelForks=N` overrides that count; include all workers and active server JVMs in the
   memory budget for either mode. The focused `harnessTest` task always uses one worker.
3. **Timeouts**: The whole-scenario deadline and bounded cleanup grace apply as described above.
