<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# The Jenkins analysis core is a pure package in :jenkins

**Decision D2 ([#2711]) · 17 December 2026 · read at
[`138bf3f8`](https://github.com/albertocavalcante/gvy/tree/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2)**

The [CPS and sandbox checks design](JENKINS_CPS_SANDBOX_CHECKS.md#architecture-in-gvy) needs a pure analysis core: the
`JenkinsAnalysisContext` type, the role and region classifiers and the framework for the `jenkins-lang-*` and
`jenkins-cps-*` rules. This note decides where that code lives and how the build keeps it pure.

Status: **decided; nothing here is implemented.** Evidence is source reading at `138bf3f8`, plus the detekt 1.23.8 jars
inspected for the two facts marked below. No Gradle task ran.

## Decision

The core lives in the package **`com.github.albertocavalcante.gvy.jenkins.analysis` inside the existing `:jenkins`
project**. Purity is enforced at package level by a source-level ban, and at project level by two dependency rules.

| Home                                   | Owns                                                                                                                                                                                                                                   | Never owns                                       |
| -------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------ |
| `:jenkins`, package `jenkins.analysis` | The `JenkinsAnalysisContext` type, the role classifier (candidate vs confirmed library roots), the region classifier, the rule and finding contracts, and later the rules. Inputs are Groovy ASTs, paths, URIs and already-loaded data | File, network or process IO; LSP types; CodeNarc |
| `:jenkins`, other packages             | IO: update centre, plugin download, stubs, metadata loaders, real-path resolution (`WorkspaceRoots`), configuration loading                                                                                                            | Rule logic or a second file classifier           |
| `:gls`                                 | Building the context per document (compile, content identity, workspace facts), the one `JenkinsDiagnosticsProvider`, conversion to LSP, `gls jenkins validate`                                                                        | Jenkins rule logic                               |
| `:diagnostics:codenarc`                | Running CodeNarc with the compile data gls injects through `AnalysisCompileProfile` ([#2764])                                                                                                                                          | A main dependency on `:jenkins`                  |

> [!IMPORTANT]
>
> **Split trigger, the one condition that flips this.** The first production consumer outside `:gls` that must not reach
> `:jenkins` moves the package into its own project. Examples are the main code of `:diagnostics:codenarc`, an SDK or
> MCP host, or an oracle project that runs the rules. The move is mechanical because the package already has no IO
> imports. It follows the [split plan](#split-plan) below.

## Why a package

[Module boundaries](MODULE_BOUNDARIES.md) sets the test in its proposal: "Create a project only when a consumer can drop
a dependency or a lifecycle needs independent tests." Its §6 is stricter:

> A new module needs a named owner, a stable contract, a real consumer that can exclude a dependency and a standalone
> test. A package is sufficient when only navigation improves.

No real consumer exists. At `138bf3f8` every production consumer of the core lives in `:gls`: the LSP provider and
[`gls jenkins validate`][validate]. MCP is not built. `:gls` already depends on `:jenkins` ([gls:150][gls]), so it would
exclude nothing. The ledger row for D2 and [#2711] apply the same consumer test.

| Option                                                    | Cost today (main configurations at `138bf3f8`)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        | Verdict                                                     |
| --------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------- |
| **C. Package `jenkins.analysis` in `:jenkins`**           | **Runtime classpath:** any consumer of the rules gets all of `:jenkins`: Ktor, classgraph, asm and flexmark ([jenkins:18-36][jenkins-build]), `:dsl:gdsl`, and `:build-tool`'s Maven resolver, Gradle tooling API and bsp4j. Those last three are `implementation` dependencies of `:build-tool` ([build-tool:24-37][build-tool]), so they reach the runtime classpath whether or not `:jenkins` exports `:build-tool` with `api`. The only consumer, `:gls`, already pays this. **Test classpath:** the core's tests run in `:jenkins:test` alongside the Ktor mock and MockK ([jenkins:45-56][jenkins-build]). The import ban keeps the code honest | **Chosen.** No consumer pays a cost it does not already pay |
| A. New project `:jenkins:analysis`                        | Removes both costs, but nobody benefits until a consumer outside `:gls` exists. It adds a Gradle project, a Bazel target and a group-match extension to the boundary check now                                                                                                                                                                                                                                                                                                                                                                                                                                                                        | Deferred to the split trigger                               |
| B. Package in an existing pure module (`:semantics:core`) | Wrong owner. The [ownership table](MODULE_BOUNDARIES.md#proposed-direction) gives `:semantics:core` shared identities, member facts and uncertainty. "Jenkins owns step and library semantics", and the table keeps out "A framework contract importing one concrete framework". The other pure modules fit worse: `:source` keeps Groovy out, `:parser:api` is a compile-only parser contract, and `:diagnostics:api` exposes LSP4J                                                                                                                                                                                                                  | Rejected                                                    |

## Keeping the package pure

Two layers check different things.

1. **Edge checks** see dependency stacks: which projects and coordinates a project declares. A package shares its
   project's classpath, so an edge check cannot see what one package imports. That is the declared-edge limit, and it is
   why the package needs layer 2. Rules J2 and J3 below are edge checks.
2. **A source-level ban** sees what the package's files import and call. Detekt runs in the `lint` gate for every module
   ([build.gradle.kts:139-178][root-build]), from `tools/lint/detekt.yml`.

**Mechanism, verified.** Detekt 1.23.8's rule config reads both `includes` and `excludes` path filters (`Config` and
`PathFilters` in `detekt-api-1.23.8.jar`). The repository scopes rules by path today with `excludes` only, for example
[`ForbiddenMethodCall`, detekt.yml:228-236][detekt-yml], so `includes` is new here. `ForbiddenImport` (options `imports`
and `forbiddenPatterns`) has no `@RequiresTypeResolution` annotation, so it fires in the `lint` gate, which runs without
type resolution (#2409). `ForbiddenMethodCall` carries that annotation and
[never fires in the gate](MODERNIZATION_AUDIT_2026-11.md), so it cannot ban calls here.

The ban K1 adds, scoped to the package's main sources. This is a sketch: K1's seeded cases confirm the entry format and
how `forbiddenPatterns` matches.

```yaml
style:
  ForbiddenImport:
    active: true
    includes:
      - '**/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/analysis/**'
    imports:
      - value: 'io.ktor.*'
        reason: 'The Jenkins analysis core is pure: network IO stays in :jenkins IO packages or :gls.'
      # Same reason for each entry; listed once here for brevity.
      - value: 'org.eclipse.aether.*'
      - value: 'org.apache.maven.*'
      - value: 'org.gradle.tooling.*'
      - value: 'ch.epfl.scala.*'
      - value: 'io.github.classgraph.*'
      - value: 'org.eclipse.lsp4j.*'
      - value: 'org.codenarc.*'
      - value: 'java.nio.file.Files'
      - value: 'java.nio.channels.*'
      - value: 'kotlin.io.path.*'
      - value: 'java.io.File'
      - value: 'java.io.FileInputStream'
      - value: 'java.io.FileOutputStream'
      - value: 'java.io.RandomAccessFile'
    # java.net is banned except java.net.URI, a value type the classifier receives (UriPathConverter takes one).
    forbiddenPatterns: '^java\.net\.(?!URI$)'
```

An import ban cannot see three things, so K1 also adds one syntactic rule to [`tools/detekt-rules`][detekt-rules],
scoped to the same path:

- qualified uses without an import, such as `java.nio.file.Files.exists(p)`. The existing `PackageUseRule` base already
  detects these by PSI;
- process APIs, which live in `java.lang` and need no import: `ProcessBuilder` and `Runtime.getRuntime().exec`;
- filesystem calls on an allowed type: `Path.toRealPath`, `Path.toFile` and `File`-returning calls, matched by name.

Wildcard imports are already reported by the active `WildcardImport` rule, so `import java.nio.file.*` cannot hide
`Files`. The [CI guard](../tools/detekt-rules/README.md#ci-guard) reads `excludes` but not `includes`. K1 extends it to
pin the `includes` entry and to reject baseline entries for both rules, so nobody can narrow the ban without review.

## Dependency diagram

Arrows point from consumer to dependency. Unlabelled arrows are allowed today. The arrow labelled **phase 1b** is
allowed and arrives with D3. Arrows labelled **forbidden** fail the boundary check and are drawn in red.

```mermaid
flowchart LR
  gls[":gls<br/>composition root"]
  subgraph jenkins [":jenkins"]
    core["package jenkins.analysis<br/>pure, import-banned"]
    iop["IO packages<br/>Ktor, update centre, stubs"]
  end
  cn[":diagnostics:codenarc"]
  ext[":tools:jenkins-extractor"]
  gdsl[":dsl:gdsl"]
  bt[":build-tool<br/>Maven, Gradle tooling, BSP"]
  sem[":semantics:core"]
  shared[":parser:api, :source, :common"]
  gls --> jenkins
  gls --> cn
  ext --> jenkins
  ext --> gdsl
  jenkins --> gdsl
  jenkins -->|api| bt
  jenkins --> shared
  jenkins -->|phase 1b| sem
  cn -->|forbidden| jenkins
  sem -->|forbidden| jenkins
  classDef pure fill:#d8f3dc,stroke:#2d6a4f,color:#081c15
  classDef io fill:#ffe8cc,stroke:#9c4a00,color:#3d1d00
  class core pure
  class iop,bt io
  linkStyle 8,9 stroke:#b00020,stroke-width:2px
```

Text equivalent: `:gls` depends on `:jenkins` and `:diagnostics:codenarc`. Inside `:jenkins`, the pure
`jenkins.analysis` package sits beside the IO packages. `:jenkins` depends on `:dsl:gdsl`, exports `:build-tool`, uses
the shared `:parser:api` and `:common` modules, and needs `:source` for content identity. From phase 1b it also depends
on `:semantics:core`. `:tools:jenkins-extractor` depends on `:jenkins` and `:dsl:gdsl`. Two directions are forbidden:
`:diagnostics:codenarc` to `:jenkins` (J3) and `:semantics:core`, like every shared module, to `:jenkins` (J2). Green
marks the pure package and orange the IO code. The labels carry the same information as the colours.

## Dependency rules now

The boundary check from [#2390] (closed) lives in [`gradle/module-boundaries.gradle.kts`][check] (`ModuleGraph.verify`,
lines 36-66). It follows direct and transitive paths over production configurations, so a test-only edge such as
codenarc's `testImplementation(project(":jenkins"))` stays legal. K1 adds two rules that hold at `138bf3f8`. They need
no change to the check's exact-target matching.

| ID | From                                                                                                                   | Must not reach | Message (permitted direction)                                                                                          |
| -- | ---------------------------------------------------------------------------------------------------------------------- | -------------- | ---------------------------------------------------------------------------------------------------------------------- |
| J2 | every `:parser:*`, `:semantics:*`, `:semantics-native`, `:source`, `:common`, `:common:concurrent`, `:diagnostics:api` | `:jenkins`     | "Framework owners: Jenkins depends on the shared analysis modules. They never depend on Jenkins."                      |
| J3 | `:diagnostics:codenarc`                                                                                                | `:jenkins`     | "CodeNarc owners: the composition root injects Jenkins compile data (`AnalysisCompileProfile`). Never use `:jenkins`." |

`testModuleBoundaries` gets the rejected cases `:semantics:core --implementation--> :jenkins` and
`:diagnostics:codenarc --implementation--> :jenkins`. It also gets the accepted cases `:gls → :jenkins` and
`:jenkins → :semantics:core`.

## Split plan

Apply this when the split trigger fires, not before. The package moves unchanged to a new project `:jenkins:analysis` in
`jenkins/analysis`, following `common` and `common:concurrent` ([settings.gradle.kts:47-49][settings]). `:jenkins` and
`:gls` then depend on it.

- **J1.** `:jenkins:analysis` must not reach `:jenkins`, `:build-tool`, `:gls`, `:diagnostics:codenarc` or
  `:parser:native`. It also must not reach any coordinate in the groups `io.ktor`, `org.eclipse.aether`,
  `org.apache.maven`, `org.gradle`, `ch.epfl.scala`, `io.github.classgraph`, `org.eclipse.lsp4j` and `org.codenarc`.
  `:dsl:gdsl` stays allowed: it is a bounded parser with no IO stack ([dsl/gdsl:9-20][gdsl]).
- **Group match.** A coordinate `group:name` matches a banned group `G` when `group` equals `G` or starts with `G.`. So
  `org.apache.maven` also covers `org.apache.maven.resolver`. `forbid` matches exact targets today, so the split adds
  this match and a rejected case such as `:jenkins:analysis --implementation--> io.ktor:ktor-client-core`.
- **J2** gains `:jenkins:analysis` as a target, and **J3** stays as it is. The detekt ban's `includes` path moves with
  the sources, and the Bazel target `//jenkins/analysis` mirrors the Gradle declarations.

The allowed edges here and in the diagram are illustrative, not a closed list. In phase 1a the package uses Groovy,
`:parser:api` (the shared AST helpers, [#2401]), `:source`, `:common` (`UriPathConverter`, which the detector's pattern
matching uses today) and kotlin-logging. From phase 1b it adds `:semantics:core`.

## What K1 must do because of this decision

K1's full scope lives in [#2728]. This decision adds:

- The package name above, and the `ForbiddenImport` entry plus the syntactic rule, both scoped to the package, with the
  CI-guard pin.
- **Acceptance gates.** A seeded forbidden import in the package, such as `io.ktor.client.HttpClient` or `java.net.URL`,
  fails detekt, and `java.net.URI` passes. A seeded `ProcessBuilder` use and a qualified `java.nio.file.Files` use fail.
  `testModuleBoundaries` holds with J2 and J3 and their cases.
- **One file classifier.** The pure pattern matching moves from `JenkinsFileDetector` into the package's role
  classifier. Real-path resolution (`WorkspaceRoots`, which calls `toRealPath` at [WorkspaceRoots.kt:66][roots]) stays
  in an IO package of `:jenkins`.
- **A requirement on F1 ([#2394]).** The typed content identity the context carries lives in `:source`, next to the
  existing `DocumentVersion` and `AnalysisGeneration`. That follows the "Text and identity" row of
  [module boundaries](MODULE_BOUNDARIES.md#proposed-direction). In `:gls` the core could not name it. `:jenkins` gains a
  `:source` edge, which J2 permits.
- **Intent for shared-library `src/**`.** A confirmed library root should give `src/**` the Jenkins compile context
  ([#2728 comment](https://github.com/albertocavalcante/gvy/issues/2728#issuecomment-7790060944)). The role-matrix row
  is tracked on #2728.

<details>
<summary>Sources read at <code>138bf3f8</code></summary>

| Claim                                                                                                        | Source                                                      |
| ------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------- |
| `:jenkins` declares Ktor, classgraph, asm and flexmark, and exports `:common`, `:dsl:gdsl` and `:build-tool` | [jenkins/build.gradle.kts:18-42][jenkins-build]             |
| `:build-tool` declares the Gradle tooling API, bsp4j and the Maven resolver as `implementation`              | [build-tool/build.gradle.kts:24-37][build-tool]             |
| `:dsl:gdsl` depends on `:parser:api`, Groovy and kotlin-logging only                                         | [dsl/gdsl/build.gradle.kts:9-20][gdsl]                      |
| codenarc's main edges hold no Jenkins project; its `:jenkins` edge is test-only                              | [diagnostics/codenarc/build.gradle.kts:10-30][codenarc]     |
| gls injects Jenkins imports through a data profile                                                           | [AnalysisCompileProfile.kt:14-25][profile]                  |
| `:gls` depends on `:jenkins`, codenarc and `:semantics:core`                                                 | [gls/build.gradle.kts:141-163][gls]                         |
| The extractor depends on `:jenkins` and `:dsl:gdsl`                                                          | [tools/jenkins-extractor/build.gradle.kts:10-11][extractor] |
| Detekt applies to every module with one config                                                               | [build.gradle.kts:139-178][root-build]                      |
| The repository scopes a detekt rule by path with `excludes`                                                  | [tools/lint/detekt.yml:228-236][detekt-yml]                 |
| `WorkspaceRoots` resolves real paths (filesystem IO)                                                         | [WorkspaceRoots.kt:66][roots]                               |
| `:source` holds `DocumentVersion` and `AnalysisGeneration`                                                   | [source/src/main/kotlin/…/source][source]                   |

</details>

[#2390]: https://github.com/albertocavalcante/gvy/issues/2390
[#2394]: https://github.com/albertocavalcante/gvy/issues/2394
[#2401]: https://github.com/albertocavalcante/gvy/issues/2401
[#2711]: https://github.com/albertocavalcante/gvy/issues/2711
[#2728]: https://github.com/albertocavalcante/gvy/issues/2728
[#2764]: https://github.com/albertocavalcante/gvy/pull/2764
[build-tool]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/build-tool/build.gradle.kts#L24-L37
[check]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/gradle/module-boundaries.gradle.kts#L36-L66
[codenarc]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/diagnostics/codenarc/build.gradle.kts#L10-L30
[detekt-rules]: ../tools/detekt-rules/README.md
[detekt-yml]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/tools/lint/detekt.yml#L228-L236
[extractor]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/tools/jenkins-extractor/build.gradle.kts#L10-L11
[gdsl]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/dsl/gdsl/build.gradle.kts#L9-L20
[gls]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/gls/build.gradle.kts#L141-L163
[jenkins-build]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/jenkins/build.gradle.kts#L18-L56
[profile]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/diagnostics/codenarc/src/main/kotlin/com/github/albertocavalcante/gvy/diagnostics/codenarc/AnalysisCompileProfile.kt#L14-L25
[root-build]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/build.gradle.kts#L139-L178
[roots]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/WorkspaceRoots.kt#L66
[settings]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/settings.gradle.kts#L47-L49
[source]: https://github.com/albertocavalcante/gvy/tree/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/source/src/main/kotlin/com/github/albertocavalcante/gvy/source
[validate]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/jenkins/ValidateCommand.kt
