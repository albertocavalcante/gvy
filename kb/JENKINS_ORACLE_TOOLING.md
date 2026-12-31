<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# Jenkins oracle tooling and corpus layout

The [CPS and sandbox checks design](JENKINS_CPS_SANDBOX_CHECKS.md) rests on results from maintainer probes that
contributors cannot rerun. Until lanes 0 and 1 run in the repository, every planned rule would ship on unreproducible
evidence, and a lane run could quietly change what the corpus claims.

This note decides how the test-only oracle lanes are built, fed and gated, so that O1a to O6 implement one agreed shape:
the harness for lanes L0 and L1a/L1b/L1c, pinned artifacts and fetch rules, the CI job, the corpus layout, and the
`case.toml` schema, which keeps **reviewed expectations** separate from **generated observations**.

Status: **design for O0 ([#2712]), 2026-12-18. Proposed; nothing here is implemented.** Lane 2 placement belongs to D4
([decision 1](JENKINS_CPS_SANDBOX_CHECKS.md#4-decisions)).

> [!NOTE]
>
> **Evidence.** The author checked only this, while writing the design:
>
> - a **GET** of each coordinate: Maven Central answers 200. On `repo.jenkins-ci.org/releases` only the `groovy-cps`
>   jars answer **302** to a short-lived presigned URL on `jfrog-prod-use1-shared-virginia-main.s3.amazonaws.com` (HEAD
>   answers 200); `groovy-sandbox`, `pipeline-groovy-lib`, the POMs and the `.sha1` files answer 200 directly;
> - each jar's SHA-256 against the published `.sha1`/`.sha256` and against the copy under `WEB-INF/lib` in the locked
>   WARs and `workflow-cps`/`script-security` archives (all ten match, including both `pipeline-groovy-lib` jars against
>   the copy in the locked plugin archive);
> - the core, `jenkins-bom`, `workflow-cps`, `script-security`, `groovy-cps` and Guava POMs; both WAR manifests
>   (`Add-Opens: java.base/java.lang java.base/java.io java.base/java.util`); the `groovy-all-2.4.21.jar` listing.
>
> No lane was run; lane behavior is `[inferred]` or from the
> [maintainer probes](JENKINS_PIPELINE_INVARIANTS.md#executed-evidence-at-a-glance).

## Contents

- [Decisions at a glance](#decisions-at-a-glance)
- [From pinned jars to the gate](#from-pinned-jars-to-the-gate)
- [Harness shape](#harness-shape)
- [Pinned artifacts](#pinned-artifacts)
- [Corpus layout](#corpus-layout)
- [`case.toml`: reviewed expectations](#casetoml-reviewed-expectations)
- [`oracle.json`: generated observations](#oraclejson-generated-observations)
- [Run states, controls and the gate](#run-states-controls-and-the-gate)
- [CI job](#ci-job)
- [Debt and open questions](#debt-and-open-questions)

## Decisions at a glance

| Decision    | Choice                                                                                                                                                   | What flips it                                                                                        |
| ----------- | -------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------- |
| Harness     | Scripts: typed, stdlib-only Python in `tools/jenkins_cps_oracle/` driving Groovy 2.4 scripts on the pinned jar. No Gradle project.                       | A lane needing gvy's Kotlin code in-process (and only after Gradle dependency verification lands)    |
| Artifacts   | A committed **lane lock** per profile: coordinate, exact URL, SHA-256, derived from the existing profile locks                                           | Nothing, for the checksum rule                                                                       |
| Network     | `cache-only` unless `--connected`; two exact primary origins, one HTTPS redirect hop to one listed redirect-only origin; lane runs never fetch           | Unstable redirect hosts: check only the first origin and rely on the digest                          |
| CI          | Job `jenkins-cps-oracle` in `ci.yml`, behind its own applicability output, required through Validation Check; no Gradle                                  | Lanes over about 3 minutes: move them to a path-filtered workflow, keep the offline gate in `ci.yml` |
| Corpus root | `tests/corpus/<suite>/<case>/`, proposed to the Groovy 5 and 6 corpora ([#2335], [#2349])                                                                | M4.1 landing first elsewhere: a mechanical rename                                                    |
| Schema      | `case.toml` holds reviewed expectations keyed `expect.<lane>.<profile>.<context>`; lanes write `oracle.json` and never write `case.toml` or `suite.toml` | Nothing; [#2712] requires it                                                                         |

## From pinned jars to the gate

```mermaid
flowchart LR
  PL["profile locks<br/>current, legacy"] --> LL["lane lock<br/>coordinates + SHA-256"]
  LL --> F["fetch<br/>connected, exact origins"] --> CA[("verified jar cache")]
  CT["case.toml + suite.toml<br/>reviewed"] -->|"run plan, read-only"| R
  SRC["case sources"] --> R
  CA --> R["lane run L0, L1a-c<br/>cache-only, -Xmx512m"]
  R --> SC{"lane<br/>controls"}
  SC -->|fail| INV["status = invalid<br/>for every key"]
  SC -->|pass| OBS["oracle.json<br/>generated observations"]
  INV --> OBS
  OBS --> G{"gate"}
  CT --> G
  OBS --> RP{"reproducible?<br/>regenerated tree = committed tree"}
  G -->|"every key passing"| OK["green"]
  RP -->|yes| OK
  G -->|"failing, invalid, unexecuted,<br/>stale or unreviewed"| RED["red until a fix or a<br/>reviewed case.toml change lands"]
  RP -->|"no, or orphan files"| RED
```

Text equivalent: the lane lock, derived from the profile locks, pins every jar; a connected fetch fills a verified
cache. A lane run reads `case.toml` and `suite.toml` only to learn which keys and controls to run, runs its controls
first, and writes `oracle.json`; if a control fails, every key of that run is `invalid`. The gate compares `oracle.json`
with `case.toml` key by key, and CI separately requires the regenerated tree to equal the committed tree in both
directions. Green needs both; anything else stays red until a fix or a reviewed `case.toml` change lands.

## Harness shape

**Decision: scripts, not a Gradle test-only project.**

```text
tools/jenkins_cps_oracle/
  cli.py            fetch | run | gate | lock   (typed Python 3.11+, stdlib only)
  locks/<profile>.json   lane lock (written by `lock`, reviewed like any lock)
  drivers/          Groovy 2.4 scripts run as `java <pinned JVM arguments> -cp <verified jars> groovy.ui.GroovyMain`
  default-imports.json   gvy's JenkinsDefaultImports set, checked against it by a :jenkins test
  shims/            IteratorHack emulation from the profile's workflow-cps sources (O3, MIT, REUSE-attributed)
  test_*.py         schema, gate, fetch and fault-injection tests (no network, no Java)
```

1. **No Gradle dependency verification exists in gvy** (no `gradle/verification-metadata.xml`). Repositories are
   declared once in `settings.gradle.kts` (see CONTRIBUTING.md) and exclude `repo.jenkins-ci.org`, the only host of
   `groovy-cps` and `groovy-sandbox` (both 404 on Maven Central). Adding it globally would widen resolution for every
   project without pinning these jars.
2. **Isolation.** Groovy 2.4.21 must not meet the build's Groovy 4.0.33; a separate JVM with an explicit classpath
   isolates it, and drivers run by the pinned jar cannot use Groovy 3+ syntax by accident. One JVM per lane and profile,
   with a per-case wall-clock limit.
3. **Precedent and cost.** The Declarative oracle in `tools/jenkins-extractor/oracle/` already uses a SHA-256 lock and a
   `java` subprocess with an explicit heap. No Gradle daemon fits the CI budget.
4. **Language rule.** CONTRIBUTING.md prefers typed Python for new tooling. `tomllib` reads `case.toml` with no new
   dependency, and the checks reuse the pinned `.reuse` toolchain (`ruff`, `basedpyright`, `ty`, `unittest`). The
   underscore keeps `python -m unittest tools.jenkins_cps_oracle.test_gate` working like `tools.ci`.

**What flips it:** a lane that needs gvy's Kotlin analysis in-process. Then a Gradle test-only project wins, after
dependency verification covers it and `repo.jenkins-ci.org` becomes an `exclusiveContent` repository for `com.cloudbees`
and `org.kohsuke`. L3 does not trigger this: gvy's tests read `case.toml` as data.

## Pinned artifacts

### Coordinates and checksums

Versions come from the profiles in `tools/jenkins-extractor/oracle/locks/{current,legacy}.json`, never from the probe:

- `groovy-all` and Guava (with `failureaccess`) are the versions the profile's Jenkins core resolves. Core takes them
  from its `jenkins-bom`; the published core POM is flattened, so the generator reads the resolved version there. The
  `groovy-cps` POM's own Guava (33.6.0-jre in 4403) is **not** used: the controller loads core's copy.
- `groovy-cps` has the same version string as the locked `workflow-cps` plugin.
- `groovy-sandbox` is the copy bundled in the locked `script-security` archive. `workflow-cps` bundles none.
- `pipeline-groovy-lib` (its plain jar, for the `@Library` default import below) has the locked plugin's version.

| Coordinate                               | `current` (2.580.2)    | `legacy` (2.479.3)    | Primary origin                | SHA-256                                                                                                                                               |
| ---------------------------------------- | ---------------------- | --------------------- | ----------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------- |
| `org.codehaus.groovy:groovy-all`         | 2.4.21                 | 2.4.21                | `https://repo1.maven.org`     | `de65260cf2070442e99882f2f3d72e7531725c1e6a257446cc0cea525c607bd0`                                                                                    |
| `com.cloudbees:groovy-cps`               | `4403.v471713a_cea_19` | `4165.vf547819734da_` | `https://repo.jenkins-ci.org` | current `f1d717b6775fabfde548fd3f97b99e786f831882785655c13ac33bfa823ae293`; legacy `52c71f0eaaec63cdb7ad8b45243e151c7318f6ac1719f14573f924fae9a0e6b0` |
| `org.kohsuke:groovy-sandbox`             | 1.34.2                 | 1.34.2                | `https://repo.jenkins-ci.org` | `8f03ef2e616f81e1db498b013fee8ba4eb1e76e5501559850b98a1b9e3f4001a`                                                                                    |
| `com.google.guava:guava`                 | 33.7.1-jre             | 33.3.0-jre            | `https://repo1.maven.org`     | current `796d8e28ac64e83a47c4c5935a8fecc4682650a04bbdead738ef0f5a3a0e6c46`; legacy `dfadc3bce3101eff1452aae47d7c833fee443b47bdf9ef13311b6c7cab663ddf` |
| `com.google.guava:failureaccess`         | 1.0.3                  | 1.0.2                 | `https://repo1.maven.org`     | current `cbfc3906b19b8f55dd7cfd6dfe0aa4532e834250d7f080bd8d211a3e246b59cb`; legacy `8a8f81cf9b359e3f6dfa691a1e776985c061ef2f223c9b2c80753e1b458e8064` |
| `io.jenkins.plugins:pipeline-groovy-lib` | `822.vc95f70dea_db_7`  | `752.vdddedf804e72`   | `https://repo.jenkins-ci.org` | current `73bde9c5806103c2cef8d17a75601e87fb737f2ec4ebe40e20481278606fec94`; legacy `21dea3d24e105b4228f4512be0f264fe63095adaac8a0a597e3417f07d17be65` |

About 11 MiB per profile. The committed lane lock is authoritative; O1a's `lock` command must reproduce these values,
and a difference is a finding, not a reason to edit the table.

<details>
<summary>Differences from the maintainer probe, and why</summary>

- **`groovy-all`, not `groovy` plus `groovy-json`.** Jenkins bundles `groovy-all-2.4.21.jar` (byte-identical to
  Central). Its extension-module descriptor registers `NioGroovyMethods`, `SqlGroovyMethods`, `XmlGroovyMethods`,
  `SwingGroovyMethods` and `ScriptExtensions`. The probe's pair lacks those GDK members, so lane 0 and the
  `gdk-2.4.21.json` product would under-report what a controller accepts.
- **`groovy-cps` per profile, 4403 and 4165, not 4395.** Oracle rule 5 re-pins to the profile's versions. This settles
  the lane side of the "4407 versus 4395" debt; re-pinning the catalog's line citations stays with O1b and O2.
- **`groovy-sandbox` 1.34.2, not 1.34.1.** The `groovy-cps` POM declares 1.34.1, but the only copy on a controller is
  the one in `script-security` 1436.
- **No `-tests` classifier by default.** O2 pins it the same way only if its driver reuses harness classes from it.

</details>

### Lane lock and fetch rules

- **Origins are `{origin, base}` pairs:** `https://repo1.maven.org` with `/maven2/`, and `https://repo.jenkins-ci.org`
  with `/releases/`. A URL must equal origin + base + the Maven path derived from the coordinate, or it is
  `INVALID_URL`. The virtual `/public/` repository, which aggregates proxied remotes, is rejected.
- **Redirects** follow the [network-policy contract](network-policy-contract.md): each hop is authorized **before** it
  is requested. The lock lists redirect-only origins per primary origin, today
  `https://jfrog-prod-use1-shared-virginia-main.s3.amazonaws.com` for `repo.jenkins-ci.org` (only the `groovy-cps` jars
  redirect). A hop is allowed only when all of these hold, otherwise it is `ORIGIN_NOT_ALLOWED`:
  - the status is 301, 302, 303, 307 or 308, and the method stays GET;
  - `Location` is absolute; a relative one, which would resolve back to the primary origin, is refused;
  - the parsed origin matches a listed one **exactly**: `https`, lowercase host, port 443 only, no userinfo, no suffix
    or wildcard matching;
  - it is the first and only hop, and no request headers are forwarded.

  The presigned URL is never cached, logged or retried: a retry restarts from the primary URL, and a refusal reports the
  host without its query string. The fetcher **ignores proxy environment variables** (an explicit empty proxy handler,
  since Python's `urllib` honours `HTTPS_PROXY` by default); a proxy is used only when the lock or a flag configures
  one. Integrity rests on the SHA-256, not on the host. O1a's tests cover a no-hop and a one-hop download.
- **Verify before publishing.** Bytes are checked against `sha256` before an atomic rename into the cache; cache hits
  and restored CI caches are re-verified; over 256 MiB is refused. Without `--connected`, a missing artifact fails with
  `CACHE_ONLY`. Lane runs receive verified file paths only.
- **Maintainer-only lock generation.** `lock` derives versions from the profile lock and the POMs, records each POM's
  digest, refuses a lock when a published `.sha1` or `.sha256` disagrees, and compares each jar with the copy embedded
  in the WAR or plugin archive when those are cached (`embedded: "match"`; a mismatch is refused).
- **Offline consistency.** The gate checks that the lane lock still matches its profile lock, so a profile bump fails
  until the lane lock is regenerated.

This is stricter than the Declarative fetcher, which checks only the initial origin. **What flips it:** if redirect
hosts prove unstable, check only the first origin and rely on the digest. The Python tests load the exact-origin subset
of `build-tool/src/test/resources/network-policy/conformance.json`.

<details>
<summary>Lane lock example</summary>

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
  "jdk": { "distribution": "temurin", "version": "<exact build, pinned by O1a>" },
  "jvmArgs": [
    "-Xmx512m",
    "-Dfile.encoding=UTF-8",
    "-Duser.language=en",
    "-Duser.country=US",
    "-Duser.timezone=UTC",
    "-Dgroovy.grape.enable=false",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED"
  ],
  "origins": [
    {
      "origin": "https://repo1.maven.org",
      "base": "/maven2/",
      "redirectOrigins": []
    },
    {
      "origin": "https://repo.jenkins-ci.org",
      "base": "/releases/",
      "redirectOrigins": ["https://jfrog-prod-use1-shared-virginia-main.s3.amazonaws.com"]
    }
  ],
  "artifacts": [
    {
      "coordinate": "com.cloudbees:groovy-cps:4403.v471713a_cea_19",
      "lanes": ["L0", "L1a", "L1b", "L1c"],
      "file": "groovy-cps-4403.v471713a_cea_19.jar",
      "url": "https://repo.jenkins-ci.org/releases/com/cloudbees/groovy-cps/4403.v471713a_cea_19/groovy-cps-4403.v471713a_cea_19.jar",
      "sha256": "f1d717b6775fabfde548fd3f97b99e786f831882785655c13ac33bfa823ae293",
      "derivation": "workflow-cps 4403.v471713a_cea_19 POM, compile dependency",
      "embedded": "match"
    }
  ]
}
```

The `--add-opens` arguments mirror the `Add-Opens` attribute of the profile's WAR manifest.

</details>

## Corpus layout

```text
tests/corpus/
  README.md  REUSE notes        envelope and state semantics; this note is the design source
  groovy-syntax/                #2335/#2349 plus the L0 release-notes seed
    suite.toml  3.0/<case>/  4.0/<case>/  5.0/<case>/  6.0/<case>/
  jenkins/                      CPS, sandbox and language cases, by invariant family
    suite.toml  controls/<case>/  c1/<case>/  c5/<case>/  l1/<case>/  p1/<case>/ …
  jenkins-heldout/<release>/<case>/   O6: written blind from the catalog; rotated per release
  jenkins-realworld/            O6: committed sources, manifest and licence ledger (tools/perf/bench/corpus style)
<case>/
  case.toml                     reviewed expectations
  <fixture files>               as listed in case.toml
  oracle.json                   generated by the Jenkins lanes; never hand-edited
```

- **Identity, not paths.** A case is its `id` plus its files' digests, never its path under the root, so moving a suite
  does not invalidate observations.
- **Applicability.** `ci-applicability.mts` treats as narrative only root `README.md`, `AGENTS.md`, `CONTRIBUTING.md`,
  `REVIEW.md`, `CHANGELOG.md`, `LICENSE*` and Markdown under `kb/`, `docs/`, `.agent/`, so all of `tests/corpus/` runs
  CI.
- **REUSE decision.** `case.toml`, `suite.toml` and original fixtures carry SPDX headers. Byte-sensitive fixtures
  (imported files, or cases whose first line is the construct) get **exact** `REUSE.toml` records and
  `BYTE_SENSITIVE_FIXTURE_PATHS` entries in `.reuse/check.py`, like the benchmark corpus. Generated `oracle.json` gets
  **one narrow annotation**, `tests/corpus/**/oracle.json`: the reproducibility diff proves every such file is tool
  output. **What flips it:** if the exact-path rule admits no exception, O1a adds exact records and the gate lists
  missing ones.
- **O6 real-world corpus** commits its sources with a licence ledger: offline and reviewable, each file under the 700
  KiB limit. If licence review or size rules that out, O6 adds its own reviewed lock of SHA-pinned archives under the
  same fetch rules.

### Agreement with the Groovy 5 and 6 corpora (#2335, #2349)

Both issues require "the corpus layout and runner defined by packet M4.1"
([incremental reparse plan](INCREMENTAL_REPARSE_DELIVERY_PLAN.md#m41--establish-the-independent-syntax-comparison-corpus-and-runner)),
which has not landed. This design **proposes** the shared part; agreement by those owners is still open.

| Shared by every suite                                                                | Owned per suite                                                                     |
| ------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------- |
| `tests/corpus/<suite>/…/<case>/`, one `case.toml` per case                           | the lanes it registers, for example gvy's analysis compiler outline for #2335/#2349 |
| the envelope: `schema`, `id`, `summary`, `files`, `provenance`, `cites`              | the outcome fields of its lanes, for example the expected outline                   |
| `expect.<lane>.<profile>.<context>` keys; **one** generated file per runner per case | the runner and its generated file name                                              |
| the run states and gate semantics [below](#run-states-controls-and-the-gate)         | xfail handling: a `FIXME(#n)` expectation is a reviewed expectation of failure      |

**Status:** the first slice of the `groovy-syntax` suite exists:
[`tools/groovy_oracle/`](../tools/groovy_oracle/README.md) runs one pinned core jar per release line (2.4 to 6.0) over
`tests/corpus/groovy-syntax/<feature-id>/` with committed `oracle.json` results
([#3147](https://github.com/albertocavalcante/gvy/issues/3147)); its layout is by feature id, not by version directory.

L0 is **optional** in `groovy-syntax/suite.toml`: the Jenkins lanes may add `expect.L0.any.any` keys to those cases, but
the Groovy 5 and 6 work never depends on them. When gvy's parser moves to a newer Groovy, `jenkins-lang-syntax` then
already has an executed answer for each new construct.

## `case.toml`: reviewed expectations

### Keys

| Key part | Values                                                                | Notes                                                                                                                                                                                                                                           |
| -------- | --------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| lane     | `L0`, `L1a`, `L1b`, `L1c` (`L2` after D4)                             | registered per suite in `suite.toml`                                                                                                                                                                                                            |
| profile  | `current`, `legacy`, or `any`                                         | `any` only for L0 on syntax suites, where no profile-specific jar is on the classpath. Its toolchain identity uses the `current` lane lock's `groovy-all` entry, and the gate checks that every profile's lock has the same `groovy-all` digest |
| context  | `any` (L0), `trusted` (L1a, L1b), `sandboxed` (L1c, **compile only**) | lane 2 adds the trust-matrix contexts in D4. Asking a lane for a context it cannot observe is a **schema error**: L1 has no runtime sandbox, so it never reports a sandboxed runtime outcome.                                                   |

A TOML table path encodes the key, so a duplicate key is a parse error. `suite.toml` lists the **required** keys per
invariant family and case kind (for example `c*` positives need L1a on both profiles, `l*` cases need L0) and the
**required control IDs** per lane. A case may leave out a required key only with an `[omit.<lane>]` entry giving a
reason, so a lane silently dropped from coverage fails the gate.

**L0 scope.** L0 compiles syntax-suite cases with no customizer (profile `any`), and Jenkins-suite **language-family**
cases (`l*`) with the Pipeline default imports and that profile's jars (per-profile keys). CPS-family cases get their
compile outcome from L1a, never from L0.

**Default imports.** The three star imports of `CpsGroovyShellFactory` are not the whole set: plugins add imports
through `GroovyShellDecorator`, for example `pipeline-groovy-lib`'s `@Library` class import (`[inferred]` beyond that
one). The lanes therefore use **the same set as gvy**, `JenkinsDefaultImports.STAR_IMPORTS` plus `CLASS_IMPORTS` (added
in [#2764](https://github.com/albertocavalcante/gvy/pull/2764)): the tool keeps a copy, `default-imports.json`, and a
test-scope Kotlin test in `:jenkins` fails when the two differ, so the oracle and gvy cannot drift apart silently. Every
Jenkins lane (L0 on `l*` cases, L1a, L1b, L1c) applies this set and records its digest in the toolchain identity.
Following `LibraryDecorator`, the class import is not applied to trusted-library roles; gvy currently applies it
everywhere, which the lanes will expose as a divergence rather than hide. `pipeline-groovy-lib`'s jar is on the
classpath so that the `@Library` import resolves; `org.jenkinsci.plugins.workflow.libs.Library` depends only on
`java.base` (checked with `jdeps`), and the jar registers no AST transforms or extension modules. `jenkins-core` is
**not** on the classpath, so a case naming a core type (for example `Result r`) would fail with a false "unable to
resolve class": such cases are expected `unsupported` with reason `class-not-on-lane` in every lane here, and take their
compile outcome from lane 2. A `NoClassDefFoundError` for a class missing from the lane classpath (for example another
`pipeline-groovy-lib` class that needs `jenkins-core`) maps to the same reason, not to `invalid: driver-error`. The
`:jenkins` sync test declares `default-imports.json` as an input of its test task, so a cached test result cannot skip
the check.

### Outcome fields per lane

Unknown fields and fields a lane cannot observe are schema errors.

| Field           | L0  | L1a/L1b | L1c | Meaning                                                                                                                      |
| --------------- | --- | ------- | --- | ---------------------------------------------------------------------------------------------------------------------------- |
| `state`         | yes | yes     | yes | `"executed"` (default) or `"unsupported"` with `reason`. `invalid` and `unexecuted` cannot be expected.                      |
| `compile`       | yes | yes     | yes | `"ok"`, or `{ error = "<class>", contains = "<substring>", line = n }`; L0 compiles fully, to CLASS_GENERATION               |
| `cps`           |     | yes     |     | the CPS run: `{ exception = { class, contains } }` **or** `{ value = { class, inspect } }`, plus `mismatches = n`            |
| `plain`         |     | yes     |     | the same source on plain Groovy 2.4.21, same shape; a case where `plain` also fails is not a CPS divergence (oracle rule 6)  |
| `serialization` |     | yes     |     | `"ok"`, or `{ exception = "java.io.NotSerializableException", contains = "<class>" }` from the round trip at each suspension |
| `parity`        |     |         | yes | `"same"` or `"differs"`: the `SandboxCpsTransformer` compile against the L1a `CpsTransformer` compile (O4)                   |

Values are **coincidence-proof**: inputs are chosen so a wrong behavior cannot produce the expected value by chance. The
driver renders a value as its runtime class plus `InvokerHelper.inspect`, computed in plain code after the run, and
strips identity hashes (`@[0-9a-f]+`) from messages and renderings. Those rules are part of the driver identity.

### Example

Values are illustrative; O2 records the real ones.

```toml
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
schema = 1
id = "jenkins/c5/sort-two-arg-closure"
summary = "a CPS closure passed to sort returns the comparator's result instead of the sorted list"
invariants = ["C5"]
kind = "positive"            # positive | negative | control
files = [{ path = "Jenkinsfile", role = "jenkinsfile" }]   # roles: jenkinsfile | vars | src | loaded
provenance = "original"      # original | review-import | upstream:<licence-ledger-id>
cites = ["kb/JENKINS_PIPELINE_INVARIANTS.md#c-cps-transformation"]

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

**Who writes `case.toml` and `suite.toml`.** Only people, through reviewed PRs. No subcommand opens either for writing,
and the writer refuses any destination with those names. On failure, the gate prints the observed outcome as a TOML
snippet that an author may copy only after deciding the new behavior is correct; the reviewer then sees a `case.toml`
diff. The CI job summary lists every `case.toml` outcome change against the base, so a reviewer cannot miss one. O5
imports the reviewer cases **once** from the reviewers' own records, an independent source, never from lane output.

**Variants** from the generator (rename, wrap, move to `vars/`, add `@NonCPS`) are **observation-only**. They have no
`case.toml`, are never `passing`, are not committed, and gate only on `invalid` and the lane controls. A variant that
should back a rule becomes a reviewed case with its own `case.toml`.

## `oracle.json`: generated observations

Each key records `status` (`executed`, `invalid` or `unsupported`; the last two with a `reason` such as
`control-failed`, `timeout`, `driver-error`, `malformed-output`, `context-not-observable`, `role-not-emulated` or
`class-not-on-lane`), the control result, the outcome fields, and two identities the gate recomputes:

- **source:** the SHA-256 of every listed file, with its path and role;
- **toolchain:** the lane, the profile, every lane-lock jar digest, the exact JDK, a digest of the JVM arguments, the
  driver, shim and customizer digests, and a **control-set digest** over the control IDs and fixture digests the run
  used.

Expectations are not part of the identity: editing an outcome in `case.toml` does not make observations stale, editing
`files` does. The file is **canonical JSON**: UTF-8, keys sorted, two-space indentation, LF line endings, a final
newline, integers only. Timestamps, durations and host names stay in the CI log. `run` refuses a JDK that differs from
the lock's exact build, so a patch update cannot silently change messages.

<details>
<summary><code>oracle.json</code> example</summary>

```json
{
  "case": "jenkins/c5/sort-two-arg-closure",
  "observations": {
    "L1a": {
      "current": {
        "trusted": {
          "compile": "ok",
          "controls": { "passed": true, "required": 5, "run": 5 },
          "cps": { "mismatches": 0, "value": { "class": "java.lang.Integer", "inspect": "-1" } },
          "plain": { "mismatches": 0, "value": { "class": "java.util.ArrayList", "inspect": "[1, 2, 3]" } },
          "serialization": "ok",
          "status": "executed",
          "toolchain": {
            "controls": "<sha256>",
            "groovyCps": "4403.v471713a_cea_19",
            "jdk": "temurin <exact build>",
            "lane": "<sha256 over jars, JDK, JVM arguments, driver, shim, customizer, controls>"
          }
        }
      }
    }
  },
  "schema": 1,
  "source": {
    "digest": "<sha256 over the sorted (path, role, sha256) triples>",
    "files": [{ "path": "Jenkinsfile", "role": "jenkinsfile", "sha256": "<sha256>" }]
  }
}
```

</details>

## Run states, controls and the gate

### States

| State         | From | Meaning                                                                                               | Gate                                                           |
| ------------- | ---- | ----------------------------------------------------------------------------------------------------- | -------------------------------------------------------------- |
| `passing`     | gate | executed and fresh, every expected field equal                                                        | green                                                          |
| `failing`     | gate | executed and fresh, a field differs                                                                   | red                                                            |
| `invalid`     | lane | a control failed, the driver crashed, the case timed out, or output was malformed                     | red, always; kept as evidence, never as an outcome             |
| `unsupported` | lane | the lane cannot run this case for this profile and context (for example a `loaded` role needs `load`) | green only when expected as `unsupported` with the same reason |
| `unexecuted`  | gate | an expected key has no observation                                                                    | red                                                            |
| `stale`       | gate | source or toolchain identity differs from what the tree and lane lock compute                         | red                                                            |
| `unreviewed`  | gate | an observation has no matching expectation key                                                        | red                                                            |

### Lane controls

Every lane runs its controls first; they are what the design's oracle rules call the lane's **self-check**. `suite.toml`
names them, so deleting a control makes the run `invalid` instead of green. Each lane has a **misconfiguration control**
that fails if the lane is wired wrongly:

| Lane | Controls                                                                                                                                                                                          | Misconfiguration regression (required test)             |
| ---- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------- |
| L0   | `GroovySystem.version == "2.4.21"`; `===` and a lambda are rejected (only 2.4 rejects them); a non-final switch `default` compiles (only 2.4 accepts it); every `ctl_*` compiles                  | run on a Groovy 4 jar: every key `invalid`              |
| L1a  | every C6 control has a CPS value equal to its plain value and no mismatch callback                                                                                                                | categories switched off: every key `invalid`            |
| L1b  | a control that fails without the shim, for example a list iterator held across a suspension that serializes only with `IteratorHack` (`[inferred]`; O3 confirms)                                  | shim removed: every key `invalid`                       |
| L1c  | a control proving the sandbox transform ran: the compiled class calls `org.kohsuke.groovy.sandbox.impl.Checker` (`[inferred]`), and a `finalize` override that compiles under L1a fails under L1c | plain `CpsTransformer` substituted: every key `invalid` |

O1a requires the misconfiguration-regression mechanism; each lane PR adds its own test.

### Gate rules

The gate is offline and needs no Java. Per case it loads `case.toml` and `suite.toml` strictly, checks coverage and
required controls, recomputes identities, checks the lane lock against its profile lock, matches keys, and compares
`state`, `compile`, then `cps` and `plain` (**exception and mismatches before value**), then `serialization` and
`parity`, reporting the first failing field per key. The **reproducibility check** runs in CI: it regenerates every
observation into a temporary tree and diffs it against the committed tree **in both directions**, so a hand-edited
`oracle.json`, a host-dependent value or an orphaned `oracle.json` from a deleted case all fail.

### Acceptance: injected faults fail without editing any expectation

O1a lands these as tests in `tools/jenkins_cps_oracle/test_gate.py`. Each copies a small corpus, injects the fault into
**lane output or the toolchain only**, and asserts the verdict, a non-zero exit status, and that every `case.toml` and
`suite.toml` digest is unchanged after `run` and `gate`.

| Injected fault     | Injection                                                                                      | Verdict                                                                                |
| ------------------ | ---------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------- |
| changed value      | the fake L1a driver returns `[3, 1, 2]` where `-1` is expected                                 | `failing` at `cps.value`                                                               |
| changed exception  | the driver throws `MissingMethodException` where `CpsCallableInvocation` is expected           | `failing` at `cps.exception`, reported before any value                                |
| missing lane       | L1a is dropped from the run, or dies before writing                                            | `unexecuted`; `suite.toml` requires the key, so the expectation cannot vanish silently |
| mismatched profile | the `current` observation is produced with the `legacy` lane lock, or only `legacy` keys exist | `stale` (toolchain identity), or `unexecuted` for every `current` key                  |
| hand-edited file   | `oracle.json` edited to match its expectation, or left behind by a deleted case                | passes the offline gate, fails the reproducibility diff                                |

The only ways back to green are fixing the cause or a reviewed `case.toml` change.

## CI job

### Placement and applicability

- **Where.** Job `jenkins-cps-oracle` ("Jenkins CPS oracle lanes") in `.github/workflows/ci.yml`, named apart from the
  Declarative oracle's `tools/ci/jenkins-oracle.test.mts`. It has `needs: [check-paths, license]`, runs on
  `${{ vars.CI_FAST_RUNNER || 'ubuntu-24.04' }}`, and joins Validation Check's `needs`. `tools/ci/ci-applicability.mts`
  gains a `run_jenkins_cps_oracle_ci` output, and `tools/ci/check-readiness.mts` accepts a skip only when it is false,
  as for Zed and JetBrains.
- **Applicable paths:** `tests/corpus/**`, `tools/jenkins_cps_oracle/**`, `tools/jenkins-extractor/oracle/locks/**`,
  `.reuse/**` (the Python toolchain lock), `.github/workflows/ci.yml`, `tools/ci/ci-applicability.mts`,
  `tools/ci/check-readiness.mts`, and an empty change list (manual runs).
- **Steps:**
  1. checkout (`persist-credentials: false`); the lock's exact JDK; Python 3.11 with the pinned `.reuse` bootstrap;
  2. format, lint, type-check and unit-test the tool; then `gate` offline (no network, no Java);
  3. restore the jar cache keyed by the lane-lock digests (only `main` pushes save it), then `fetch --connected`;
  4. `run --all --out "$RUNNER_TEMP/observed"`, the bidirectional reproducibility diff, and the job summary of
     `case.toml` outcome changes against the base;
  5. on failure, upload the regenerated tree and gate report, so authors can commit generated files without local Java.

### Cost budget

| Item           | Budget                                                                                                                                  |
| -------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| runner         | one job; no OS matrix (lane semantics are JVM-level and the identity records the exact JDK)                                             |
| job timeout    | `timeout-minutes: 10`; target at most 3 minutes including setup                                                                         |
| lane compute   | about 10 s per profile at the probe's size (20 L0 and 48 L1 cases; the test strategy's estimate); at most 60 s per profile at 500 cases |
| heap           | `-Xmx512m` per lane JVM; one lane JVM at a time                                                                                         |
| per-case limit | 10 s wall clock; a timeout gives `invalid: timeout` for that key                                                                        |
| network        | about 11 MiB per profile on a cache miss, none on a hit                                                                                 |
| Gradle         | none                                                                                                                                    |

### Never shipped, and the trust boundary

`tools/jenkins_cps_oracle/` is not a Gradle, Bazel or Buck target, the jars exist only in runner or maintainer caches,
and gvy's own tests read only `case.toml`, in test scope. O1a adds a check that no release artifact contains the tool or
a `groovy-cps` class.

L1 **executes** corpus code, unlike the Declarative oracle. On pull requests this is the trust level of the Gradle tests
a PR already runs: read-only token, no secrets, a restored cache re-verified byte for byte, Grape disabled, and a
private temporary home per JVM that is removed afterwards. The job claims no network or process sandbox. The repository
has no CODEOWNERS file; the outcome-change summary is the review aid for `case.toml` changes. Adding CODEOWNERS is a
separate decision if outside corpus contributions grow.

## Debt and open questions

The delivery-plan consequences are in the
[PR ledger](JENKINS_CPS_SANDBOX_CHECKS.md#33-oracle-tooling-test-only-never-shipped-in-the-server).

| Item                                                                        | Impact                             | Next action and acceptance                                                                                             | Owner        |
| --------------------------------------------------------------------------- | ---------------------------------- | ---------------------------------------------------------------------------------------------------------------------- | ------------ |
| Layout agreement with the #2335/#2349 owners is not recorded                | #2712 stays open                   | Record agreement (or M4.1's alternative) on #2335/#2349; then close #2712                                              | O0 follow-up |
| Two fetchers with different redirect rules (Declarative Node, lanes Python) | the rules can drift                | The lane fetcher loads the conformance subset; consolidate when the Declarative oracle next changes                    | O1a          |
| No Gradle dependency verification repository-wide                           | blocks the Gradle flip only        | File it only if the flip condition occurs                                                                              | none now     |
| Exact JDK build per profile not chosen                                      | reproducibility depends on it      | O1a pins one Temurin build that both profiles' documented Java support allows                                          | O1a          |
| Legacy `groovy-cps` 4165: driver API compatibility not yet run              | legacy keys may need `unsupported` | O2 runs the C6 controls on both profiles; an API gap becomes expected `unsupported` with a reason, never a silent skip | O2           |
| Narrow REUSE glob for `oracle.json` departs from the exact-path rule        | a precedent                        | Maintainer decision in this PR's review; otherwise exact records in O1a                                                | O0 review    |

[#2335]: https://github.com/albertocavalcante/gvy/issues/2335
[#2349]: https://github.com/albertocavalcante/gvy/issues/2349
[#2712]: https://github.com/albertocavalcante/gvy/issues/2712
