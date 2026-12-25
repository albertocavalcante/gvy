# Startup phase measurement

Startup timings were only reachable from an editor session. `startup_stats.py` starts the packaged server jar as a fresh
process, waits until every startup phase has ended, and writes the server's own
[`groovy/serverStats`](../../docs/lsp/server-stats.md) result for each run to one JSON file. It needs Python 3.11 or
newer and no packages.

This is a measurement tool. It records numbers; it does not compare them with a budget and does not fail on slow
startup. Issue [#1562](https://github.com/albertocavalcante/gvy/issues/1562) tracks the phase timings and
[#1564](https://github.com/albertocavalcante/gvy/issues/1564) the baseline work built on them.

## What a run does

```mermaid
sequenceDiagram
    participant T as startup_stats.py
    participant S as java -jar server (stdio)
    T->>S: spawn (fresh JVM, pinned flags, scrubbed environment)
    T->>S: initialize, initialized
    loop on every quiescent groovy/status and every poll interval
        T->>S: groovy/serverStats
        S-->>T: phases and statuses
    end
    Note over T: settled when every phase is completed, failed, cancelled or skipped
    T->>S: groovy/runtimeFacts, shutdown, exit
    Note over T,S: if the process stays up: terminate, then kill (own child only)
```

- **Command line:** `java <editor default flags> --enable-native-access=ALL-UNNAMED -jar <jar>`, the editor's launch
  command for Java 16 and later (the tool needs Java 17 or newer). It copies `DEFAULT_SERVER_VM_ARGS` and the argument
  order of `buildJavaArgs` in [`launchArgs.ts`](../../editors/code/client/src/server/launchArgs.ts); a unit test fails
  when either side changes.
- **Environment:** `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS`, `_JAVA_OPTIONS` and `CLASSPATH` are removed from the child.
  The report records, for each name, whether it was set (not its value).
- **Server requests:** every request from the server gets an answer, an array of nulls for `workspace/configuration` and
  null for anything else.
- **Outcome per run:**

| Outcome             | Meaning                                                                                 |
| ------------------- | --------------------------------------------------------------------------------------- |
| `settled`           | Every phase reached a terminal status.                                                  |
| `timeout`           | Not settled within `--timeout-seconds`. The last snapshot is kept.                      |
| `server-exited`     | The server closed its output or exited first.                                           |
| `protocol-error`    | A malformed frame or response, or a `serverStats` result that failed the privacy check. |
| `stats-unavailable` | The server answered `groovy/serverStats` with MethodNotFound (an older server).         |

## Run it

From the repository root, with `java` 17 or newer on `PATH`:

```sh
python3 tools/perf/startup_stats.py \
  --jar path/to/gls-<version>-all.jar \
  --runs 5 \
  --label my-workspace \
  --output startup-stats.json \
  /path/to/workspace
```

| Option                          | Default  | Meaning                                                                                                             |
| ------------------------------- | -------- | ------------------------------------------------------------------------------------------------------------------- |
| `--jar`                         | required | The server jar (`gls-*-all.jar`).                                                                                   |
| `--runs`                        | 5        | Fresh server processes to start, one after another, 1 to 100.                                                       |
| `--label`                       | required | A token for the workspace, matching `^[a-z0-9][a-z0-9._-]{0,63}$`.                                                  |
| `--output`                      | required | The JSON file to create. It must not exist; the tool never overwrites a file.                                       |
| `--timeout-seconds`             | 600      | Per-run limit, up to 86400. Wrapping up adds at most 20.5 s plus up to 2 s when sampling is enabled.                |
| `--poll-interval-ms`            | 1000     | Interval between `groovy/serverStats` polls.                                                                        |
| `--resource-sample-interval-ms` | disabled | On macOS/Linux, sample the launched server's RSS and cumulative CPU independently of LSP responses (1000–60000 ms). |

Exit status: 0 when every run settled and exited cleanly; 2 for a usage error; 1 for everything else:

- a run did not settle (the file is still written);
- a run exited without a successful shutdown exchange or with a nonzero process return code (the file is still written);
- the runs disagree on the build stamp or on the runtime identity, or the jar changed while they ran (no file is
  written);
- `java` cannot be started;
- the output cannot be written (a partly written file is removed).

What the tool does after a run's outcome is known depends on that outcome. Waits are upper bounds; SIGKILL follows
SIGTERM only if the server is still up after 5 s more.

| Outcome                                                                                  | Sent to the server                                                      | Longest wrap-up |
| ---------------------------------------------------------------------------------------- | ----------------------------------------------------------------------- | --------------- |
| `settled`, `timeout`                                                                     | `groovy/runtimeFacts` (5 s), `shutdown` (5 s), `exit`, then 5 s to exit | 20 s            |
| `stats-unavailable`, `protocol-error` from a response or request that failed validation  | `shutdown` (5 s), `exit`, then 5 s to exit                              | 15 s            |
| `server-exited`, `protocol-error` from a malformed, oversized or too deeply nested frame | nothing; 1 s for the process to exit                                    | 6 s             |

In every row, a server still up after its wait gets SIGTERM, and 5 s later SIGKILL. Only the server process the tool
started is managed: a process that the server starts, such as a build daemon, is neither stopped nor waited for. The
tool notices the server's exit by polling the process, so such a process holding the output pipe open does not turn an
exit into a timeout. After reaping the child, the tool allows the stdout reader up to 0.5 s to detect final framing
faults, including an incomplete frame at confirmed EOF. A protocol fault observed during wrap-up changes the run to
`protocol-error` even if all startup phases were already settled. The last valid snapshot remains available as
`lastServerStats`, outside the timing summaries.

There is no Gradle step. To get a jar without building, download the `groovy-lsp-jar-*` artifact of a CI run on the
commit you want to measure:

```sh
gh run download <run-id> --repo albertocavalcante/gvy --pattern 'groovy-lsp-jar-*' --dir <empty-directory>
```

Without a jar, the unit tests still run against a scripted stand-in server; see [Tests](#tests).

## Cold and warm

The tool cannot produce a truly cold start. Purging the operating system's file cache needs root, the Gradle daemons,
`~/.gls/cache` and `~/.groovy-lsp` are shared with other processes, and isolating `user.home` would force downloads. It
controls a fresh JVM for every run, the JVM flags, the environment and the run order.

Run 0 is therefore labelled `first`: the state before it is unknown, and it is never called cold. Later runs are
`repeat`. The summary pools `repeat` runs only. Run `--runs 1` for a `first` measurement alone.

## Output

One JSON object with `schema: "gvy-startup-stats"` and `schemaVersion: 1`. Values below are illustrative.

```json
{
  "workspaceLabel": "my-workspace",
  "identity": {
    "artifactSha256": "…",
    "build": { "versionState": "known", "version": "0.5.4-dev+g1234567" },
    "javaFeature": 17,
    "javaVersion": "17.0.13",
    "maxHeapBytes": 2147483648,
    "os": "linux",
    "arch": "x64",
    "cpuCount": 4,
    "jvmArgs": ["-Xlog:disable", "…"],
    "removedEnvironment": { "JAVA_TOOL_OPTIONS": false, "…": false }
  },
  "plannedRuns": 5,
  "runs": [
    {
      "index": 0,
      "position": "first",
      "outcome": "settled",
      "spawnToInitializeResponseMs": 812,
      "spawnToSettledMs": 6400,
      "quiescentObserved": true,
      "statusFilesTotal": 1,
      "serverStats": { "schemaVersion": 1, "build": {}, "startup": {} },
      "lastServerStats": null,
      "shutdown": "clean",
      "returnCode": 0,
      "processResources": null
    }
  ],
  "summary": {
    "pooledPosition": "repeat",
    "spawnToSettledMs": { "n": 4, "medianMs": 5900, "minMs": 5700, "maxMs": 6100 },
    "phases": [
      { "name": "workspace.compile", "completedRuns": 4, "otherRuns": 0, "medianMs": 90, "minMs": 80, "maxMs": 110 }
    ]
  }
}
```

`spawnToInitializeResponseMs` is the time from starting the process until the `initialize` response arrived. The file
also holds `recordedAt`, `toolSha256`, `timeoutMs`, `pollIntervalMs` and `resourceSampleIntervalMs`. `shutdown` is
`clean` (shutdown acknowledged and process exit code zero), `terminated`, `killed` or `exited`. `returnCode` is the
actual child return code (a negative value on POSIX identifies the terminating signal). `serverStats` holds the
validated settled snapshot or the last validated snapshot at timeout. If the server exits or fails the protocol after a
valid snapshot, `lastServerStats` retains that observation without counting it in phase timing summaries.
`identity.build` is taken from the first validated snapshot, and Java and heap values come from `groovy/runtimeFacts`. A
value the server does not report as known is `null`.

The summary holds, for each of the six phases in the schema, the number of repeat runs that `completed` it, the number
of runs with any other status or with no snapshot at all (`otherRuns`), and the median, minimum and maximum of their
`durationMs`. Medians of an even count are rounded down. `summary.spawnToSettledMs` covers the repeat runs that settled.

## Profile an unresponsive startup

Add `--resource-sample-interval-ms 5000` to collect a numeric process timeline even when `groovy/serverStats` stops
responding. For example:

```sh
python3 tools/perf/startup_stats.py \
  --jar path/to/gls-all.jar --runs 1 --label piper-profile \
  --timeout-seconds 1800 --resource-sample-interval-ms 5000 \
  --output startup-profile.json /path/to/workspace
```

`processResources` reports `scope` as `server-process`, sampling status, interval, attempted and missing sample counts,
an attempt-limit indicator, the highest sampled RSS, and a timeline (`offsetMs`, `rssKiB`, `cpuTimeMs`). Each offset is
measured on the host's monotonic clock when `ps` returns. The interval is the delay after each probe, so actual sample
spacing includes probe duration and scheduling. The sampler attempts at most 1800 observations per run. It stops on
child exit or run cleanup. An individual `ps` probe has a one-second timeout; sampling cleanup can add up to two seconds
to the run. Blank or invalid readings count as missing. The status is `sampled`, `unavailable`, `unsupported` on other
OSes, or `stop-timeout` when the sampler does not finish within its cleanup deadline. Missing values remain `null`; zero
is only a measured value. A sample limit or missing observation narrows coverage.

Per-run samples measure the launched process. The editor, build daemons and total host pressure require separate
measurements. Sample maxima are lower bounds on actual peaks, RSS includes memory outside the Java heap, and CPU is
cumulative, so compare deltas over time. Capture heap/GC independently before attributing RSS growth to retained Java
objects. Sampling is opt-in because its overhead affects comparisons.

The tool still writes one receipt after its planned runs; externally terminating the measurement tool can lose in-memory
observations. A server crash preserves its last validated phase and sampled resource data. Keep each run's observations
separate when comparing peaks.

## Reading the numbers

- **Phase durations and offsets** in `serverStats` are measured by the server on its monotonic clock, in whole
  milliseconds. They are exact to the server's resolution.
- **`spawnToSettledMs`** is the time from starting the process until the response that showed every phase terminal
  arrived. It includes JVM start, which the server's offsets do not, and it is quantized by the poll interval: the tool
  asks on every quiescent status and every `--poll-interval-ms`, so a run can be seen as settled up to one interval
  after its last phase ended. Use phase offsets for precision and `spawnToSettledMs` for what a user waits.
- **A phase that never leaves `pending`** (a `workspace.setup` failure or a JVM `Error`) is not a failure the tool can
  see, so that run ends at the timeout.
- **FIXME(#2514):** after a build-file watcher failure the server can report `dependencies.resolve` as `failed` while
  resolution is still running, so a snapshot can look settled early. The tool cannot detect this; it is tracked in
  [#2514](https://github.com/albertocavalcante/gvy/issues/2514). The CI fixture is not affected.

## Privacy

The report holds the label, numbers, fixed words and the strings of `serverStats` that match `^[A-Za-z0-9._+-]{1,64}$`.
Before a result is embedded, its `schemaVersion` must be 1 and every string in it must match that pattern; otherwise the
run is a `protocol-error` and the result is dropped. The workspace path and name, the jar path, the host name, message
texts and the server's stderr are never recorded, and stderr is read and discarded. The report is an allowlist, not a
redaction of free text, in line with the [logging delivery plan](../../kb/LOGGING_DELIVERY_PLAN.md).

## Tests

```sh
uv run --offline --locked --project .reuse ruff format --check tools/perf/startup_stats.py tools/perf/fake_lsp_server.py tools/perf/test_startup_stats.py
uv run --offline --locked --project .reuse ruff check tools/perf/startup_stats.py tools/perf/fake_lsp_server.py tools/perf/test_startup_stats.py
uv run --offline --locked --project .reuse basedpyright tools/perf/startup_stats.py tools/perf/fake_lsp_server.py tools/perf/test_startup_stats.py
uv run --offline --locked --project .reuse ty check tools/perf/startup_stats.py tools/perf/fake_lsp_server.py tools/perf/test_startup_stats.py
python3 -m unittest tools.perf.test_startup_stats
```

The unit tests run the tool against `fake_lsp_server.py`, a scripted peer, and need no jar. `RealServerTest` runs only
when `GVY_STARTUP_STATS_JAR` names a server jar; it opens a copy of `tests/e2e/resources/workspaces/hover-basic` twice
and expects both runs to settle with all six phases completed. `GVY_REQUIRE_REAL_SERVER=1` turns that skip into a
failure. `GVY_STARTUP_STATS_OUTPUT` names the file the real run writes, so it can be kept.

## How CI exercises it

The `smoke-test` job's Ubuntu leg already downloads the built jar. It then runs the four static checks above and the
unit tests with `GVY_REQUIRE_REAL_SERVER=1` against that jar, and uploads the report as the `startup-stats` artifact for
7 days. This is a smoke run that shows the tool works against the packaged server, not a performance gate; a CI runner's
numbers are not a baseline.

## Not covered

No committed baseline, budget gate, memory figures, per-method latency or corpus of larger workspaces yet, and no macOS
or Windows run.

## Project Piper nightly corpus

The nightly build runs a separate source-only qualification job on the tested nightly JAR, available on scheduled and
main manual runs. It uses the same LSP framing and startup phase reader as this tool and produces a small
`piper-corpus.json` artifact even when a measured gate fails. It does not add a PR runner or a second JVM build.

The pinned
[SAP/jenkins-library revision](https://github.com/SAP/jenkins-library/tree/03f64d0d14d158d60fc91514840001834b63f8a4)
(licensed [Apache-2.0](https://github.com/SAP/jenkins-library/blob/03f64d0d14d158d60fc91514840001834b63f8a4/LICENSE))
contains 414 Groovy files across `vars/`, `src/`, and `test/groovy/`. The script also fetches `resources/`, the Maven
descriptor, license, and one authentic `@Library` Jenkinsfile under `documentation/docs/samples/`. Acquisition is
shallow and sparse, checked against the 2 GiB footprint ceiling, and removed after the run. No Piper code, builds,
tests, or Jenkins jobs are executed. The server runs with `--trust-from-client` and denied execution authority, so it
refuses to import Piper's `pom.xml` (`MavenBuildTool.resolve` requires an execution permit), with a private user home
and a 1 GiB heap. This is not a network sandbox.

Run with the exact artifact and its embedded clean gvy commit:

```bash
python3 -m tools.perf.piper_corpus --jar /path/to/gls.jar \
  --gvy-commit FULL_COMMIT --output /path/to/piper-corpus.json
```

The two sequential fresh sessions measure default startup and an explicit index-only diagnostic control with
`groovy.compilation.maxWorkspaceFiles=1`. The default session must pass independently. The control keeps the range
checks observable if eager compilation stalls. The startup budget is 120 seconds and individual requests must complete
within 25 seconds (the editor interactive deadline). The report retains startup phases, measured request latency and
per-method p50/p95, counts, shutdown outcome, and failure reasons. An atomic checkpoint is updated after acquisition and
each session; an interrupted run retains its incomplete status. This first slice checks cold hover, a typed cross-file
method definition, document symbol selection ranges, and full semantic tokens on pinned vars steps, a src class, a JUnit
test, and the sample Jenkinsfile. The range checks reject missing exact reviewed anchors, overlapping tokens,
out-of-bounds ranges, and split UTF-16 surrogate pairs. The unit tests inject malformed results.

Known gaps are tracked by [#2961](https://github.com/albertocavalcante/gvy/issues/2961) and
[#1571](https://github.com/albertocavalcante/gvy/issues/1571) (eager compilation contention),
[#2064](https://github.com/albertocavalcante/gvy/issues/2064) (overlapping Jenkins tokens), and
[#2702](https://github.com/albertocavalcante/gvy/issues/2702) (cross-file definition with eager compile skipped), and
[#3031](https://github.com/albertocavalcante/gvy/issues/3031) (definition source range coverage). They remain gate
failures when observed. This corpus contributes to [#2727](https://github.com/albertocavalcante/gvy/issues/2727); the
qualification does not evaluate its separate CPS false-positive budgets.
