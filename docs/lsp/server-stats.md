# Server stats request

After initialization, a client can send the no-parameter JSON-RPC request `groovy/serverStats`. Older servers may return
`MethodNotFound`; treat that as unavailable. The request reads numbers the server already recorded. It does not start
work, resolve dependencies, parse a document or read the workspace.

`tools/perf/startup_stats.py` sends it during repeated fresh server runs and records the results; see
[startup phase measurement](../../tools/perf/startup-stats.md).

The result is an object with `schemaVersion: 1` and these objects:

- `build`: the same bounded build stamp as in [runtime facts](runtime-facts.md): `versionState` and optional `version`,
  `commitState` and optional `commit`, and `dirtyState` and optional `dirty`.
- `startup`: how long each startup phase took.
- `compilation`: cumulative worker-session dispatch and submitted source-entry counts (optional on older servers).

```json
{
  "schemaVersion": 1,
  "build": {
    "versionState": "known",
    "version": "0.5.4-dev+g1234567",
    "commitState": "known",
    "commit": "0123456789abcdef0123456789abcdef01234567",
    "dirtyState": "known",
    "dirty": false
  },
  "startup": {
    "serverStartJvmUptimeMs": 310,
    "observedOffsetMs": 5200,
    "phases": [
      { "name": "lsp.initialize", "status": "completed", "startOffsetMs": 4, "durationMs": 38 },
      { "name": "workspace.setup", "status": "completed", "startOffsetMs": 90, "durationMs": 120 },
      { "name": "dependencies.resolve", "status": "completed", "startOffsetMs": 215, "durationMs": 3900 },
      { "name": "workspace.model.publish", "status": "completed", "startOffsetMs": 4120, "durationMs": 210 },
      { "name": "workspace.index", "status": "running", "startOffsetMs": 4340 },
      { "name": "workspace.compile", "status": "pending" }
    ]
  },
  "compilation": {
    "parseDispatches": 12,
    "workspaceSourceEntries": 30,
    "openSourceEntries": 2,
    "measuredDispatches": 12,
    "dispatchCoverage": {
      "inFlight": 0,
      "cancelled": 0,
      "failed": 0,
      "missing": 0,
      "invalid": 0,
      "workerChanges": 0,
      "overflowed": false
    },
    "compilerWork": {
      "compilerAttempts": 18,
      "astBuildsStarted": 31,
      "astBuildsCompleted": 29,
      "astOrigins": {
        "requested": 14,
        "open": 2,
        "workspace": 6,
        "located": 3,
        "generated": 4,
        "other": 0
      },
      "stubRetries": 3,
      "stubReasons": {
        "unresolved": 2,
        "correction": 1,
        "locatorCap": 0,
        "mixed": 0
      },
      "exclusionRetries": 2,
      "conversionRetries": 1,
      "overflowRetries": 0
    },
    "compilerInternalsCovered": true
  }
}
```

## Startup timings

All times are whole milliseconds, rounded down, and come from a monotonic clock. They are measured from the server
start, which is when the language server object is created. `serverStartJvmUptimeMs` is how long the JVM had already run
at that moment; it is left out when the JVM does not say. `observedOffsetMs` is the time of this request on the same
scale.

`phases` always lists all six phases in this order:

| Phase                     | What it covers                                                                                        |
| ------------------------- | ----------------------------------------------------------------------------------------------------- |
| `lsp.initialize`          | Handling the `initialize` request.                                                                    |
| `workspace.setup`         | Opening the workspace and starting project strategies, before dependency resolution.                  |
| `dependencies.resolve`    | Resolving the build's dependencies, from the start of the request to its first outcome.               |
| `workspace.model.publish` | Publishing the resolved classpath and source roots to the compiler, and what it rebuilds in response. |
| `workspace.index`         | Indexing the workspace's source files.                                                                |
| `workspace.compile`       | The one-time compile of the whole workspace, done only within the file-count limit.                   |

Each phase has a `status`:

| Status      | Meaning                                                                                                                                             | Numbers present               |
| ----------- | --------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------- |
| `pending`   | The phase has not begun.                                                                                                                            | none                          |
| `running`   | The phase began and has not ended.                                                                                                                  | `startOffsetMs`               |
| `completed` | The step returned. It does not say the step found no errors.                                                                                        | `startOffsetMs`, `durationMs` |
| `failed`    | The step threw, or the server acted on a failed outcome (see below).                                                                                | `startOffsetMs`, `durationMs` |
| `cancelled` | The step was stopped before it ended. The server records this, but it refuses this request once shutdown begins, so a client does not see it today. | `startOffsetMs`, `durationMs` |
| `skipped`   | The phase did not run: there was nothing to do or an earlier phase failed. If its work runs later, that run replaces this status.                   | none                          |

A workspace with no root skips all five workspace phases. An unsupported JDK, found before resolution starts, skips
every phase from `dependencies.resolve` on. A failed dependency resolution skips the three phases after it, because the
server then neither publishes a model nor indexes the workspace. A model publish that throws an exception ends as
`failed` and skips indexing and compiling. A workspace with no source files skips `workspace.index` and
`workspace.compile`; one over the file-count limit skips only `workspace.compile`. A failed index skips
`workspace.compile`.

### How to read the numbers

- **A skipped phase is replaced by its first real run.** If the work of a skipped phase runs later, for example after a
  watcher failure ended resolution early, the stats show that run. A phase that began is never replaced. After a
  failure, later phases stay `pending` instead of `skipped` in two cases: a JVM `Error`, such as running out of memory,
  and a failure in `workspace.setup`, which propagates out of the `initialized` notification before resolution starts.
- **First run only.** Each phase records its first run after the server starts. A later build-file change repeats
  resolution, publishing, indexing and compiling, but those runs are not recorded here.
- **Phases overlap and leave gaps.** Resolution ends on a background thread, and indexing runs after publishing. The
  time between the end of one phase and the start of the next is work the stats do not name, such as the Java version
  check that runs before resolution.
- **`failed` means the first outcome the server acted on** for `dependencies.resolve`. The server publishes its failure
  status at that same moment. A build-file watcher that fails to start is reported through the same failure path while
  resolution carries on, so `failed` can appear before resolution has finished, and the later phases then show their
  real outcome when they run. This is tracked in [#2514](https://github.com/albertocavalcante/gvy/issues/2514).

## Compilation dispatch counts

`compilation.parseDispatches` counts calls handed to a worker session, including calls that fail or are cancelled.
`workspaceSourceEntries` and `openSourceEntries` sum the sizes of those request fields, even when a mode ignores them or
entries overlap. They are not distinct file counts, actual source trees or compiler attempts. The counters include
captured sessions and background indexing; they exclude parsing that bypasses the worker-session manager. Each snapshot
reads all counts together. Counts start with this server instance and contain no source names or contents.

`measuredDispatches` counts calls that returned valid native `CompilationWork`. When present, `compilerWork` sums
compiler attempts, AST builds started and completed, and retries by stub, exclusion, conversion and overflow. AST counts
include companion sources and generated stubs. A failed AST build starts without completing. These values cover only
calls routed through this manager.

When available, `compilerWork.astOrigins` splits completed AST builds by the way the compiler acquired the source.
`requested` counts the requested document, `open` other supplied buffers, `workspace` explicit disk companions,
`located` on-demand class lookups (including buffers), and `generated` generated missing-class stubs. `other` counts
sources the compiler acquired outside those routes. A retry counts each tree it builds again. The six counts must sum to
`astBuildsCompleted`. If a contributing worker lacks this detail, the whole breakdown is omitted.

The optional `compilerWork.stubReasons` counts rounds, regardless of the number of names learned per round. `unresolved`
adds previously unresolved names, `correction` changes an existing stub's kind or type parameter count, and `locatorCap`
adds classes skipped at the locator limit. A round combining categories counts only as `mixed`. The four counts sum to
`stubRetries`. Older workers can omit either breakdown independently.

`compilerInternalsCovered` is true when at least one dispatch was observed, every call returned a valid measurement and
the totals fit in signed 64-bit counters. In-flight calls leave coverage incomplete. A thrown exception, cancellation
without a result or invalid measurement leaves the cumulative totals partial. Each attempt after the first must have
exactly one retry reason. Counts must be nonnegative and completed AST builds cannot exceed started builds. The server
omits `compilerWork` when no measurements are available or a total overflows. A measured zero stays visible.

### Measuring work between polls

The optional `dispatchCoverage` object explains gaps in the cumulative measurements. At each poll, `parseDispatches`
equals `measuredDispatches` plus these five counts.

| Field       | What it counts                                        |
| ----------- | ----------------------------------------------------- |
| `inFlight`  | Calls still running or waiting to record their result |
| `cancelled` | Calls that threw a cancellation exception             |
| `failed`    | Calls that threw another exception or error           |
| `missing`   | Results without a measurement                         |
| `invalid`   | Results with inconsistent measurements                |

Only `inFlight` can decrease. `workerChanges` counts changes to the selected worker descriptor, including a switch back
to a previous worker. `overflowed` stays true once the aggregate no longer fits.

For example, one cancelled startup parse keeps `compilerInternalsCovered` false even after five successful edits. To
measure just those edits, compare two polls of the same running server. Both need valid `compilerWork` totals, zero
calls in flight and no overflow. Require unchanged cancellation, failure, missing, invalid and worker change counts, and
check that the counters and their differences are consistent. If only one poll has `dispatchCoverage`, skip the
interval. On older servers without the field, use only fully covered cumulative snapshots. The interval includes any
background work between the polls. A session captured before a worker change can still dispatch later. These totals
cover this server instance and cannot identify which worker handled a particular request.

## Compatibility

Adding an optional field or a new phase keeps `schemaVersion: 1`, so consumers should ignore names and fields they do
not know. Renaming or removing a field or phase, or changing what a value means, raises `schemaVersion`.

The result holds numbers, `true` or `false`, fixed words (phase names, statuses, and the build stamp states `known`,
`unknown` and `malformed`), and the build `version` and `commit`. Those two are the pattern-checked strings that
[runtime facts](runtime-facts.md) also reports: a `version` such as `0.5.4`, `0.5.4-SNAPSHOT` or `0.5.4-dev+g1234567`
(at most 64 characters, matching `[0-9]+\.[0-9]+\.[0-9]+(-SNAPSHOT|-dev\+(unknown|g<7 to 64 hex digits>(\.dirty)?))?`),
and a `commit` of 40 or 64 hex digits. Any other text is dropped and its state is `malformed`. The result never contains
file paths, URIs, project names, exception text or environment values.

Before `initialize` succeeds, the request fails with `ServerNotInitialized`; after shutdown is requested it fails with
`InvalidRequest`. It adds no fields to standard LSP initialization responses.
