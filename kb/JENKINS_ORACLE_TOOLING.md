<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# Jenkins oracle tooling and corpus layout

The [CPS and sandbox checks design](JENKINS_CPS_SANDBOX_CHECKS.md) rests on results from maintainer probes that
contributors cannot rerun. Until lanes 0 and 1 run in the repository, every planned rule would ship on unreproducible
evidence, and a lane run could quietly change what the corpus claims.

This note decides how the test-only oracle lanes are built, fed and gated, so that PRs O1 to O6 implement one agreed
shape:

- the harness for lanes L0 and L1a/L1b/L1c;
- pinned artifacts, their checksums and the fetch rules;
- the CI job;
- the corpus layout;
- the `case.toml` schema, which keeps **reviewed expectations** separate from **generated observations**.

Status: **design for O0 ([#2712]), 2026-12-17. Proposed; nothing here is implemented.** Lane 2 placement belongs to D4
([decision 1](JENKINS_CPS_SANDBOX_CHECKS.md#4-decisions)).

> [!NOTE]
>
> **Evidence.** While writing this design, the author checked the following and nothing else:
>
> - each coordinate below with an HTTP request;
> - the SHA-256 of the downloaded bytes, cross-checked against the repository's published `.sha1` and, where one is
>   published, `.sha256`;
> - the Jenkins core, `workflow-cps`, `script-security`, `groovy-cps` and Guava POMs;
> - the file listing of `groovy-all-2.4.21.jar`.
>
> No lane was run. Statements about lane behavior are `[inferred]` or come from the maintainer probes described in the
> [catalog](JENKINS_PIPELINE_INVARIANTS.md#executed-evidence-at-a-glance).

## Contents

- [Decisions at a glance](#decisions-at-a-glance)
- [From pinned jars to the gate](#from-pinned-jars-to-the-gate)
- [Harness shape](#harness-shape)
- [Pinned artifacts](#pinned-artifacts)
- [Corpus layout](#corpus-layout)
- [`case.toml`: reviewed expectations](#casetoml-reviewed-expectations)
- [`oracle.json`: generated observations](#oraclejson-generated-observations)
- [Run states and the gate](#run-states-and-the-gate)
- [CI job](#ci-job)
- [Changes to the delivery plan](#changes-to-the-delivery-plan)
- [Debt and open questions](#debt-and-open-questions)

## Decisions at a glance

| Decision    | Choice                                                                                                                                                             | What flips it                                                                                                                                                                                            |
| ----------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Harness     | Scripts: typed, stdlib-only Python orchestration in `tools/jenkins_oracle/`, plus Groovy 2.4 driver scripts run by the pinned Groovy jar. No Gradle project.       | A lane that needs gvy's own Kotlin code in the same JVM. Then a Gradle test-only project wins, but only after Gradle dependency verification and a filtered `repo.jenkins-ci.org` repository land first. |
| Artifacts   | A committed **lane lock** per profile: Maven coordinates, exact URL, SHA-256. Versions are derived from the existing profile locks, not from the probe's versions. | Nothing, for the checksum rule. Byte identity with the controller is checked against the WAR and plugin archives whenever the generator has them.                                                        |
| Network     | Fetch is `cache-only` unless `--connected` is passed. Only the two exact origins in the lock are used and redirects are refused. Lane runs never fetch.            | Central rate-limiting (HTTP 429) in CI. Then the lock adds the Maven Central mirror already used by `settings.gradle.kts` as a second exact origin; the bytes stay SHA-256-pinned.                       |
| CI          | A `jenkins-oracle` job in `ci.yml` behind a new applicability output, required through Validation Check. Ubuntu only, 10-minute timeout, no Gradle.                | If the lanes outgrow about 3 minutes of wall time, they move to a path-filtered workflow. The offline gate stays in `ci.yml`.                                                                            |
| Corpus root | `tests/corpus/<suite>/<case>/`, shared with the Groovy 5 and 6 syntax corpora ([#2335], [#2349])                                                                   | M4.1 landing first with a different root. Then the suites move with a mechanical rename, because case identity never includes the root.                                                                  |
| Schema      | `case.toml` holds reviewed expectations keyed `expect.<lane>.<profile>.<context>`. Lanes write `oracle.json` next to it and never touch `case.toml`.               | Nothing. This separation is a requirement of [#2712].                                                                                                                                                    |

## From pinned jars to the gate

```mermaid
flowchart LR
  PL["profile locks<br/>current, legacy"] --> LL["lane lock<br/>coordinates + SHA-256"]
  LL --> F["fetch<br/>connected, 2 exact origins"] --> CA[("verified jar cache")]
  CT["case.toml<br/>reviewed expectations"] -->|"run plan, read-only"| R
  SRC["case sources"] --> R
  CA --> R["lane run L0, L1a-c<br/>cache-only, -Xmx512m"]
  R --> SC{"lane<br/>self-check"}
  SC -->|fails| INV["every observation<br/>status = invalid"]
  SC -->|passes| OBS["oracle.json<br/>generated observations"]
  INV --> G{"gate"}
  OBS --> G
  CT --> G
  G -->|"every key passing"| OK["green"]
  G -->|"failing, invalid, unexecuted,<br/>stale or unreviewed"| RED["red until a fix or a<br/>reviewed case.toml change lands"]
```

Text equivalent:

1. The lane lock is derived from the existing profile locks. It pins every jar by coordinate, URL and SHA-256.
2. A connected fetch fills a local cache and verifies every byte against the lock.
3. A lane run reads `case.toml` only to learn which keys to run. It runs the case sources on the verified jars with no
   network, and runs its self-check controls first.
4. If the self-check fails, every observation of that run is written as `invalid`. Otherwise the lane writes the
   observed outcomes to `oracle.json`.
5. The gate compares `oracle.json` with `case.toml` key by key. It is green only when every expected key is passing. Any
   other state stays red until someone fixes the cause or a reviewer approves a change to `case.toml`.

## Harness shape

**Decision: scripts, not a Gradle test-only project.**

```text
tools/jenkins_oracle/
  cli.py            fetch | run | gate | lock   (typed Python 3.11+, stdlib only: tomllib, hashlib, json, subprocess)
  locks/<profile>.json   lane lock (generated by `lock`, reviewed like any lock)
  drivers/          Groovy 2.4 driver scripts, run as `java -Xmx512m -cp <verified jars> groovy.ui.GroovyMain <driver>`
    l0_compile.groovy    full compile (CompilationUnit to CLASS_GENERATION, in memory), Grape disabled
    l1_run.groovy        CpsTransformer + Continuable inside Continuable.categories, plain run, serialization round trip
  shims/            IteratorHack emulation from the profile's workflow-cps sources (O3, MIT, REUSE-attributed)
  test_*.py         unit tests of the schema, the gate and fetch (no network, no Java)
```

Reasons:

1. **No Gradle dependency verification exists in gvy.** There is no `gradle/verification-metadata.xml`. Repositories are
   declared once in `settings.gradle.kts` (AGENTS.md rule 12) and do not include `repo.jenkins-ci.org`. That repository
   is the only one that hosts `groovy-cps` and `groovy-sandbox`; both return HTTP 404 on Maven Central (checked for this
   design). Adding it to the single global block would widen resolution for every project, and those jars would still
   not be checksum-pinned.
2. **Groovy 2.4.21 must not meet gvy's Groovy 4.0.33.** A separate JVM with an explicit classpath isolates it by
   construction. A Gradle project would need careful isolation from the Groovy toolchain that the build itself uses.
3. **It matches the existing oracle.** The Declarative oracle in `tools/jenkins-extractor/oracle/` already uses a
   SHA-256 lock and runs `java` as a subprocess with an explicit heap. The test strategy already budgets the CI lanes at
   about 10 s with `-Xmx512m`, which leaves no room for a Gradle daemon.
4. **It follows the repository's language rule.** AGENTS.md prefers typed Python for new standalone tooling and
   discourages new `.mjs`. Python's `tomllib` reads `case.toml` without adding a dependency. The checks reuse the
   existing pinned `.reuse` toolchain: `ruff format`, `ruff check`, `basedpyright`, `ty` and `unittest`. The directory
   is named `tools/jenkins_oracle` so that `python -m unittest tools.jenkins_oracle.test_gate` works the same way as the
   existing `tools.ci` and `tools.quality` tests.

The drivers are Groovy 2.4 scripts that the pinned Groovy jar runs itself. There is no compile step, and drivers cannot
use Groovy 3+ syntax by accident. Each lane and profile runs in **one JVM** to amortise startup, with a per-case
wall-clock limit.

**What flips it:** a lane that needs gvy's own Kotlin analysis in-process. Then a Gradle test-only project
(`tests:jenkins-oracle`) wins. It must not land before Gradle dependency verification covers its configurations and
`repo.jenkins-ci.org` is added as an `exclusiveContent` repository limited to `com.cloudbees` and `org.kohsuke`. The L3
comparison does **not** trigger this. gvy's tests read `case.toml` as test data (the TOML reader is a test-scope choice
for K1) and never need the oracle jars.

## Pinned artifacts

### Coordinates and checksums

Versions come from the profiles in `tools/jenkins-extractor/oracle/locks/{current,legacy}.json`, never from the probe:

- `groovy-all` and Guava come from that profile's Jenkins core POM;
- `groovy-cps` takes the same version string as the locked `workflow-cps` plugin;
- `groovy-sandbox` is the version that the locked `script-security` plugin declares.

| Coordinate                       | `current` (2.580.2)    | `legacy` (2.479.3)    | Origin                        | SHA-256 (checked for this design)                                                                                                                     |
| -------------------------------- | ---------------------- | --------------------- | ----------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------- |
| `org.codehaus.groovy:groovy-all` | 2.4.21                 | 2.4.21                | `https://repo1.maven.org`     | `de65260cf2070442e99882f2f3d72e7531725c1e6a257446cc0cea525c607bd0`                                                                                    |
| `com.cloudbees:groovy-cps`       | `4403.v471713a_cea_19` | `4165.vf547819734da_` | `https://repo.jenkins-ci.org` | current `f1d717b6775fabfde548fd3f97b99e786f831882785655c13ac33bfa823ae293`; legacy `52c71f0eaaec63cdb7ad8b45243e151c7318f6ac1719f14573f924fae9a0e6b0` |
| `org.kohsuke:groovy-sandbox`     | 1.34.2                 | 1.34.2                | `https://repo.jenkins-ci.org` | `8f03ef2e616f81e1db498b013fee8ba4eb1e76e5501559850b98a1b9e3f4001a`                                                                                    |
| `com.google.guava:guava`         | 33.7.1-jre             | 33.3.0-jre            | `https://repo1.maven.org`     | current `796d8e28ac64e83a47c4c5935a8fecc4682650a04bbdead738ef0f5a3a0e6c46`; legacy `dfadc3bce3101eff1452aae47d7c833fee443b47bdf9ef13311b6c7cab663ddf` |
| `com.google.guava:failureaccess` | 1.0.3                  | 1.0.2                 | `https://repo1.maven.org`     | current `cbfc3906b19b8f55dd7cfd6dfe0aa4532e834250d7f080bd8d211a3e246b59cb`; legacy `8a8f81cf9b359e3f6dfa691a1e776985c061ef2f223c9b2c80753e1b458e8064` |

Download size is about 11 MiB per profile. The committed lane lock is authoritative. These values are what O1's `lock`
command must reproduce. If it does not, that is a finding, not a reason to edit the table.

**Differences from the maintainer probe**, and why:

- **`groovy-all`, not `groovy` plus `groovy-json`.** Jenkins core depends on `groovy-all` 2.4.21. Its extension-module
  descriptor registers `NioGroovyMethods`, `SqlGroovyMethods`, `XmlGroovyMethods`, `SwingGroovyMethods` and
  `ScriptExtensions` (checked in the jar listing). The probe's pair lacks those GDK members, so lane 0 and the
  `gdk-2.4.21.json` product would under-report what a controller accepts.
- **`groovy-cps` per profile, 4403 and 4165, not 4395.** Oracle rule 5 re-pins to the profile's versions. This settles
  the lane side of the "evidence pinned to 4407 while the lane runs 4395" debt; re-pinning the catalog's line citations
  to these versions stays with O1 and O2.
- **`groovy-sandbox` 1.34.2, not 1.34.1.** The `groovy-cps` POM declares 1.34.1, but on a controller `workflow-cps` gets
  it from its `script-security` 1436 dependency, which declares 1.34.2 (`[inferred]` from plugin class loading; the lock
  generator's embedded-copy check can confirm it by finding that jar in the `script-security` archive).
- **No `-tests` classifier by default.** O2 pins it the same way only if its driver reuses harness classes from it.

### Lane lock and fetch rules

The lane lock reuses the field names of the existing profile lock, so the two fetchers can later be merged mechanically:

```json
{
  "schemaVersion": 1,
  "profile": "current",
  "derivedFrom": {
    "profileLock": "tools/jenkins-extractor/oracle/locks/current.json",
    "jenkinsCore": "2.580.2",
    "workflowCps": "4403.v471713a_cea_19",
    "scriptSecurity": "1436.v1082791135e4"
  },
  "jdk": { "feature": 21, "distribution": "temurin" },
  "origins": ["https://repo1.maven.org", "https://repo.jenkins-ci.org"],
  "artifacts": [
    {
      "coordinate": "com.cloudbees:groovy-cps:4403.v471713a_cea_19",
      "lanes": ["L1a", "L1b", "L1c"],
      "file": "groovy-cps-4403.v471713a_cea_19.jar",
      "url": "https://repo.jenkins-ci.org/releases/com/cloudbees/groovy-cps/4403.v471713a_cea_19/groovy-cps-4403.v471713a_cea_19.jar",
      "sha256": "f1d717b6775fabfde548fd3f97b99e786f831882785655c13ac33bfa823ae293",
      "derivation": "workflow-cps 4403.v471713a_cea_19 POM, compile dependency",
      "embedded": "unchecked"
    }
  ]
}
```

Rules, mirroring the [Declarative oracle's fetch](../tools/jenkins-extractor/README.md#run-the-real-oracle):

- **Exact URLs.** The URL must equal the Maven path derived from the coordinate on one of the lock's `origins`. Any
  other URL is `INVALID_URL`.
- **Verify before publishing.** A download is checked against `sha256` before an atomic rename into the cache. A cache
  hit is re-verified, and anything over 256 MiB is refused. The cache is untrusted: a restored CI cache gets the same
  check.
- **Maintainer-only lock generation.** `lock` is an explicit connected maintainer operation, like `generate-lock.mjs`.
  It derives the versions from the profile lock and the POMs, records the digest of each POM it read, and computes the
  SHA-256. It refuses to write a lock when the repository's published `.sha1` (or `.sha256`) disagrees with the bytes.
  When the profile's WAR or plugin archive is already in the maintainer's cache, it also compares each jar with the copy
  embedded under `WEB-INF/lib`, records `embedded: "match"`, and refuses a mismatch.
- **Offline consistency check.** The gate checks that the lane lock still matches its profile lock, for example that the
  `groovy-cps` version equals the locked `workflow-cps` version. A profile bump therefore fails until the lane lock is
  regenerated.

### Network policy

The [network-policy contract](network-policy-contract.md) governs gvy's own clients. It states that build and CI
acquisition need external enforcement. The oracle fetcher is development tooling, but it adopts the contract's semantics
so there is one vocabulary:

- **Default `cache-only`.** Without `--connected`, any missing artifact fails with `CACHE_ONLY`.
- **Exact origins.** Connected mode allows only the lock's `origins`. A redirect is refused with `ORIGIN_NOT_ALLOWED`
  instead of being followed. Neither origin redirected when checked for this design.
- **Lane runs are cache-only by construction.** The orchestrator passes the drivers verified file paths only. The
  drivers set `groovy.grape.enable=false` and run in a private temporary home that is removed afterwards. This is not a
  process network sandbox, and the design does not claim one.

## Corpus layout

```text
tests/corpus/
  README.md                       envelope and state semantics (this note is the design source)
  REUSE.toml                      annotations for generated and byte-sensitive files
  groovy-syntax/                  #2335/#2349 plus the L0 release-notes seed
    suite.toml
    3.0/<case>/  4.0/<case>/  5.0/<case>/  6.0/<case>/
  jenkins/                        CPS, sandbox and language cases, grouped by invariant family
    suite.toml
    controls/<case>/              lane self-check controls (C6, L0 ctl_*, IteratorHack shim controls)
    c1/<case>/  c6/<case>/  l1/<case>/  p1/<case>/ …
  jenkins-heldout/<release>/<case>/   O6: written blind from the catalog; rotated per release
  jenkins-realworld/              O6: manifest + licence ledger in the style of tools/perf/bench/corpus
<case>/
  case.toml                       reviewed expectations (hand-written, reviewed)
  Jenkinsfile | case.groovy | vars/… | src/…   the fixture files the case lists
  oracle.json                     generated by the Jenkins lanes; never hand-edited
```

- **One directory per case.** A case's identity is its `id` plus the digests of its files, **never** its path under the
  root. Moving a suite does not invalidate observations.
- **Fixtures.** Sources carry an SPDX header unless they are byte-sensitive. Byte-sensitive files and the generated
  `oracle.json` are covered by `tests/corpus/REUSE.toml`. Imported material keeps its licence in the suite's licence
  ledger, as `tools/perf/bench/corpus/licenses/` does.
- **Applicability.** `tools/ci/ci-applicability.mjs` treats only root files and Markdown under `kb/`, `docs/` and
  `.agent/` as narrative, so every file under `tests/corpus/`, its README included, is an executable input and runs CI.

### Agreement with the Groovy 5 and 6 corpora (#2335, #2349)

Both issues require "the corpus layout and runner defined by packet M4.1"
([incremental reparse plan](INCREMENTAL_REPARSE_DELIVERY_PLAN.md#m41--establish-the-independent-syntax-comparison-corpus-and-runner)),
which has not landed. This design proposes the shared part and leaves the rest to its owners:

| Shared by every suite                                                                                                                            | Owned per suite                                                                     |
| ------------------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------- |
| `tests/corpus/<suite>/…/<case>/` with one `case.toml` per case                                                                                   | the lanes it registers, for example gvy's analysis compiler outline for #2335/#2349 |
| the `case.toml` envelope: `schema`, `id`, `summary`, `files`, `provenance`, `cites`                                                              | the outcome fields of its lanes, for example the expected outline                   |
| expectations under `expect.<lane>.<profile>.<context>`; each runner writes **one** generated file per case (`oracle.json` for the Jenkins lanes) | the runner and its generated file name                                              |
| the run states and gate semantics [below](#run-states-and-the-gate)                                                                              | xfail handling: a `FIXME(#n)` expectation is a reviewed expectation of failure      |

The two corpora share source files. L0 also runs on `groovy-syntax/5.0` and `6.0` and records what Groovy 2.4.21 does
with each construct. When gvy's parser moves to a newer Groovy, `jenkins-lang-syntax` then already has an executed
answer for every new construct. The release-notes seed for 3.0 and 4.0 that O1 needs goes into the same suite, so each
construct has one source file measured by both programs. If M4.1 lands first with a different root, these suites move
there by rename.

## `case.toml`: reviewed expectations

### Keys

An expectation is addressed by **lane**, **profile** and **context**. A TOML table path encodes the key, so a duplicate
key is a TOML parse error rather than a silent override:

| Key part | Values                                                                     | Notes                                                                                                                                                                                           |
| -------- | -------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| lane     | `L0`, `L1a`, `L1b`, `L1c` (later `L2` after D4)                            | registered per suite in `suite.toml`                                                                                                                                                            |
| profile  | `current`, `legacy`                                                        | a profile exists only if both its profile lock and its lane lock exist                                                                                                                          |
| context  | `any` (L0 only), `trusted` (L1a, L1b), `sandboxed` (L1c, **compile only**) | lane 2 adds the trust-matrix contexts in D4. A lane asked for a context it cannot observe is a **schema error**: L1 has no runtime sandbox, so it can never report a sandboxed runtime outcome. |

`suite.toml` lists the **required** keys for each case kind. A case may add keys. It may leave out a required key only
with an `[omit.<lane>]` entry that gives a reason. This makes a lane silently dropped from a case's coverage a gate
failure, not a quiet loss.

### Outcome fields per lane

Unknown fields and fields that a lane cannot observe are schema errors, the same strictness the network-policy parser
uses.

| Field           | L0  | L1a/L1b | L1c | Meaning                                                                                                                                   |
| --------------- | --- | ------- | --- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| `state`         | yes | yes     | yes | `"executed"` (default) or `"unsupported"` with `reason`. `invalid` and `unexecuted` cannot be expected.                                   |
| `compile`       | yes | yes     | yes | `"ok"`, or `{ error = "<class>", contains = "<substring>", line = n }`. For L0 this is a full compile at CLASS_GENERATION.                |
| `cps`           |     | yes     |     | the CPS run: `{ exception = { class = "…", contains = "…" } }` **or** `{ value = { class = "…", inspect = "…" } }`, plus `mismatches = n` |
| `plain`         |     | yes     |     | the same source under plain Groovy 2.4.21, same shape as `cps`. A case where `plain` also fails is not a CPS divergence (oracle rule 6).  |
| `serialization` |     | yes     |     | `"ok"`, or `{ exception = "java.io.NotSerializableException", contains = "<class>" }` from the round trip at each suspension              |
| `parity`        |     |         | yes | `"same"` or `"differs"`, comparing the `SandboxCpsTransformer` compile with the L1a `CpsTransformer` compile of the same case (O4)        |

Values are **coincidence-proof**: inputs are chosen so that a wrong behavior cannot produce the expected value by
chance. The driver renders a value as its runtime class plus `InvokerHelper.inspect`, computed in plain code after the
run. That rendering is part of the driver identity.

### Example

The values below are illustrative; O2 records the real ones.

```toml
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
schema = 1
id = "jenkins/c6/sort-two-arg-closure"
summary = "sort with a two-argument closure in CPS code returns the comparator's result"
invariants = ["C6"]
kind = "positive"            # positive | negative | control
role = "jenkinsfile"         # jenkinsfile | vars | src | loaded
files = ["Jenkinsfile"]
provenance = "original"      # original | review-import | upstream:<licence-ledger-id>
cites = ["kb/JENKINS_PIPELINE_INVARIANTS.md#c-cps-transformation"]

[expect.L0.current.any]
compile = "ok"

[expect.L0.legacy.any]
compile = "ok"

[expect.L1a.current.trusted]
compile = "ok"
cps = { value = { class = "java.lang.Integer", inspect = "-1" }, mismatches = 0 }
plain = { value = { class = "java.util.ArrayList", inspect = "[1, 2, 3]" }, mismatches = 0 }
serialization = "ok"

[expect.L1a.legacy.trusted]
compile = "ok"
cps = { value = { class = "java.lang.Integer", inspect = "-1" }, mismatches = 0 }
plain = { value = { class = "java.util.ArrayList", inspect = "[1, 2, 3]" }, mismatches = 0 }
serialization = "ok"

[expect.L1c.current.sandboxed]
compile = "ok"
parity = "same"
```

**Who writes `case.toml`.** Only people, through reviewed PRs. No subcommand opens a `case.toml` for writing, and the
writer refuses any destination named `case.toml`. When the gate fails it prints the observed outcome as a TOML snippet.
An author may copy that snippet only after deciding that the new behavior is correct, and the reviewer then sees it as a
`case.toml` diff. O5 imports the reviewer cases **once** from the reviewers' own records. Those records are an
independent source of expectations, never this repository's lane output.

## `oracle.json`: generated observations

### Identity

Each observation carries enough identity for the gate to detect that it no longer describes the files it claims to
describe:

| Identity  | Contents                                                                                                                                                                                                    | Stale when                                       |
| --------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------ |
| source    | `case.toml`'s `role` and the SHA-256 of each listed fixture file; `fixture` is the digest over the sorted `(path, sha256)` pairs and the role                                                               | a fixture byte or the role changed               |
| toolchain | the lane, the profile, the SHA-256 of every lane-lock artifact the lane uses, the JDK feature version and distribution, and the SHA-256 of the driver and shim files; `lane` is the digest over all of them | a jar, the JDK major, a driver or a shim changed |
| run       | the self-check verdict and the number of controls it checked                                                                                                                                                | (not a freshness input)                          |

Expectations are deliberately **not** part of the identity. Editing `case.toml` outcomes does not make observations
stale; editing its `role` or `files` does. Volatile data (timestamps, durations, full JDK build strings, host names)
never enters `oracle.json`, so regeneration is byte-reproducible. They go to the CI log instead.

### Example

```json
{
  "schema": 1,
  "case": "jenkins/c6/sort-two-arg-closure",
  "source": {
    "role": "jenkinsfile",
    "files": { "Jenkinsfile": "<sha256>" },
    "fixture": "<sha256>"
  },
  "observations": {
    "L1a": {
      "current": {
        "trusted": {
          "status": "executed",
          "toolchain": { "lane": "<sha256>", "groovyCps": "4403.v471713a_cea_19", "jdk": "21/temurin" },
          "selfCheck": { "passed": true, "controls": 5 },
          "compile": "ok",
          "cps": { "value": { "class": "java.lang.Integer", "inspect": "-1" }, "mismatches": 0 },
          "plain": { "value": { "class": "java.util.ArrayList", "inspect": "[1, 2, 3]" }, "mismatches": 0 },
          "serialization": "ok"
        }
      }
    }
  }
}
```

Lanes write `status` as `executed`, `invalid` or `unsupported`. The last two require a `reason` code: `self-check`,
`timeout`, `driver-error`, `malformed-output`, or for `unsupported` `context-not-observable` or `role-not-emulated`.

## Run states and the gate

### States

| State         | Produced by | Meaning                                                                                                                                                                | Gate                                                                            |
| ------------- | ----------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------- |
| `passing`     | gate        | executed and fresh, and every expected field equals the observation                                                                                                    | green                                                                           |
| `failing`     | gate        | executed and fresh, but a field differs                                                                                                                                | red                                                                             |
| `invalid`     | lane        | the lane's self-check failed (for example C6 controls deviate because the categories are missing), the driver crashed, the case timed out, or the output was malformed | red, always. An invalid run is kept as evidence, never as an outcome.           |
| `unsupported` | lane        | the lane cannot run this case for this profile and context, for example a `loaded` role needs the `load` step, which L1 lacks                                          | green only when the expectation is `state = "unsupported"` with the same reason |
| `unexecuted`  | gate        | an expected key has no observation                                                                                                                                     | red                                                                             |
| `stale`       | gate        | an observation's source or toolchain identity differs from what the current tree and lane lock compute                                                                 | red                                                                             |
| `unreviewed`  | gate        | an observation has no matching expectation key                                                                                                                         | red                                                                             |

**Self-checks are intrinsic, not expectation-driven.** Each lane checks a property of its own controls before writing
any observation:

- L0: every `ctl_*` compiles.
- L1a: every C6 control has a CPS value equal to its plain value and no mismatch callback.
- L1b: the shim controls behave as the shim's source says.
- L1c: the parity controls compile under both transformers.

A lane run with **zero** controls also fails its self-check, so deleting the controls cannot make a broken lane pass. O2
keeps a regression test that runs the L1a driver with the categories switched off and requires `invalid` for every
observation.

### Gate rules

The gate is offline, needs no Java, and checks every case in the same fixed order:

1. Load `case.toml` strictly; schema errors fail the gate.
2. Check coverage against `suite.toml`.
3. Recompute source and toolchain identity, and check the lane lock against its profile lock.
4. Match expectation keys with observation keys.
5. For each key, compare `state`, then `compile`, then `cps` and `plain` (**exception and mismatches first, value
   second**, as the oracle rules require), then `serialization` and `parity`.

It reports the first failing field per key. Every red state in the table fails the gate.

The **reproducibility check** is the second half of oracle freshness. CI regenerates every observation into a temporary
directory and requires it to be byte-identical to the committed `oracle.json`. That catches hand-edited observations and
host-dependent output.

### Acceptance: injected faults fail without editing any expectation

O1 lands these as unit tests of the gate (`tools/jenkins_oracle/test_gate.py`). Each test copies a small corpus to a
temporary directory and injects the fault into the **lane output or the toolchain only**. It then asserts the verdict, a
non-zero exit status, and that every `case.toml` digest is unchanged after `run` and `gate`.

| Injected fault     | Injection                                                                                                                                       | Verdict                                                                                        | Only ways to green                                                                               |
| ------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------ |
| changed value      | the L1a fake driver returns `[3, 1, 2]` where the case expects `-1`                                                                             | `failing` at `cps.value`                                                                       | fix the cause, or a reviewed `case.toml` change                                                  |
| changed exception  | the driver throws `MissingMethodException` where the case expects `CpsCallableInvocation`                                                       | `failing` at `cps.exception`, reported before any value check                                  | the same                                                                                         |
| missing lane       | the L1a run is dropped (lane removed from the run plan, or the driver dies before writing), so the `L1a.current.trusted` key has no observation | `unexecuted`. With no controls, `invalid` (self-check).                                        | run the lane. The expectation cannot be deleted silently, because `suite.toml` requires the key. |
| mismatched profile | the `current` observation is produced with the `legacy` lane lock (`groovy-cps` 4165), or only `legacy` observations are present                | `stale` (toolchain identity differs from `current`'s), or `unexecuted` for every `current` key | regenerate with the right profile                                                                |

A fifth test covers the reproducibility check. A hand-edited `oracle.json` that matches its expectation passes the
offline gate but fails byte-equality with the regenerated file.

## CI job

### Placement and applicability

- **Where.** A job `jenkins-oracle` (display name "Jenkins oracle lanes") in `.github/workflows/ci.yml`, with
  `needs: [check-paths, license]`, added to Validation Check's `needs`. It follows the existing Zed and JetBrains
  pattern: `tools/ci/ci-applicability.mjs` gains a `run_jenkins_oracle_ci` output, and `tools/ci/check-readiness.mjs`
  accepts a skip of the job only when that output is false.
- **Applicable paths.**
  - `tests/corpus/jenkins/**` and `tests/corpus/groovy-syntax/**` (L0 reads the syntax suites);
  - `tools/jenkins_oracle/**`;
  - `tools/jenkins-extractor/oracle/locks/**` (a profile bump must revalidate the lane lock);
  - `.github/workflows/ci.yml` and `tools/ci/ci-applicability.mjs`;
  - an empty change list, as on manual runs.

  The held-out and real-world suites join in O6.
- **Steps.**
  1. Checkout with `persist-credentials: false`; set up Temurin JDK 21 and Python 3.11 with the existing pinned `.reuse`
     bootstrap.
  2. Lint and type-check `tools/jenkins_oracle/*.py` and run its unit tests.
  3. Run `gate` offline. This fails fast with no network and no Java.
  4. Restore the jar cache with `actions/cache/restore`, keyed by the lane-lock digests. Only pushes to `main` save it.
  5. Run `fetch --connected`; every cached byte is re-verified.
  6. Run `run --all --out "$RUNNER_TEMP/observed"`, one JVM per lane and profile.
  7. Run the reproducibility diff against the committed `oracle.json` files.
  8. On failure, upload the regenerated observations and the gate report as an artifact so the author can commit
     generated files without running Java locally.
- **Permissions.** `contents: read` only, and no secrets. Pinned action SHAs carry verified version comments.

### Cost budget

| Item             | Budget                                                                                                            |
| ---------------- | ----------------------------------------------------------------------------------------------------------------- |
| runner           | one `ubuntu-24.04` job; no OS matrix (lane semantics are JVM-level, and the identity records the JDK, not the OS) |
| job timeout      | `timeout-minutes: 10`                                                                                             |
| target wall time | at most 3 minutes, including setup; the lanes themselves at most 60 s per profile for 500 cases                   |
| heap             | `-Xmx512m` per lane JVM; at most one lane JVM at a time                                                           |
| per-case limit   | 10 s wall clock; a timeout yields `invalid: timeout` for that key                                                 |
| network          | about 11 MiB per profile on a cache miss; none on a hit                                                           |
| Gradle           | none                                                                                                              |

### Never shipped

- `tools/jenkins_oracle/` is not a Gradle, Bazel or Buck target. Nothing in `settings.gradle.kts` includes it.
- The jars exist only in the runner or maintainer cache, never in the repository.
- No server, launcher or extension artifact depends on Groovy 2.4.21 or `groovy-cps`.
- gvy's own tests read only `case.toml`, in test scope.
- O1's acceptance includes a check that no release artifact contains `tools/jenkins_oracle` or a `groovy-cps` class.

### Trust boundary

L1 **executes** corpus code, unlike the Declarative oracle, which never executes fixture Pipelines. On pull requests,
this is the same trust level as the Gradle tests that a PR already runs:

- the job has a read-only token and no secrets;
- a restored cache is re-verified byte for byte;
- Grape is disabled;
- each JVM runs in a private temporary home that is removed afterwards.

The job does not claim a network or process sandbox.

## Changes to the delivery plan

This design changes the oracle rows of the
[PR ledger](JENKINS_CPS_SANDBOX_CHECKS.md#33-oracle-tooling-test-only-never-shipped-in-the-server) as follows. The other
rows are unchanged.

- **O1** carries the shared infrastructure, because it is the first lane:
  - the `tools/jenkins_oracle` skeleton;
  - the lane lock and fetch;
  - the corpus layout and `case.toml` validator;
  - the gate with the four injected-fault tests and the reproducibility check;
  - the CI job and its applicability output.

  Lane 0 uses `groovy-all`.
- **O2** runs each profile's `groovy-cps` from the lane lock and records the self-check in every observation.
- **O5** imports expectations once from the reviewers' records.
- **O6** places its sets under `tests/corpus/jenkins-heldout/` and `tests/corpus/jenkins-realworld/`.

The `gdk-2.4.21.json` data product reflects `groovy-all-2.4.21.jar`, including its extension modules.

## Debt and open questions

| Item                                                                                      | Impact                                           | Next action and acceptance                                                                                                                                                  | Owner scope |
| ----------------------------------------------------------------------------------------- | ------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------- |
| Two fetchers with one contract: the Declarative oracle's Node fetch and this Python fetch | the rules can drift                              | O1 writes a shared conformance fixture (exact URL, digest, size cap, cache re-verify) that both fetchers' tests load. Consolidate when the Declarative oracle next changes. | O1          |
| No Gradle dependency verification repository-wide                                         | blocks the Gradle flip; unrelated to these lanes | Not filed by this design. File it only if the flip condition occurs.                                                                                                        | none now    |
| JDK feature version per profile is `[inferred]` (21 for both)                             | a profile might officially require another major | O1 checks each profile's documented Java support and records it in the lane lock.                                                                                           | O1          |
| `groovy-cps` 4165 on the legacy profile: driver API compatibility not yet run             | the legacy lane may need `unsupported` keys      | O2 runs the C6 controls on both profiles. If an API differs, the legacy keys are expected `unsupported` with a reason, never silently skipped.                              | O2          |
| M4.1 corpus runner not landed                                                             | #2335 and #2349 may choose another root          | Confirm the shared envelope with the #2335/#2349 owners in this PR's review. If M4.1 lands first, rename the suites.                                                        | O0 review   |

[#2335]: https://github.com/albertocavalcante/gvy/issues/2335
[#2349]: https://github.com/albertocavalcante/gvy/issues/2349
[#2712]: https://github.com/albertocavalcante/gvy/issues/2712
