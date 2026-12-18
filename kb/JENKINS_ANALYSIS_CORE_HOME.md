<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# Home of the Jenkins analysis core

**Decision D2 ([#2711]) · 17 December 2026 · read at
[`138bf3f8`](https://github.com/albertocavalcante/gvy/tree/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2)**

The [CPS and sandbox checks design](JENKINS_CPS_SANDBOX_CHECKS.md#architecture-in-gvy) needs a pure analysis core: the
`JenkinsAnalysisContext` type, the role and region classifiers and the framework for the `jenkins-lang-*` and
`jenkins-cps-*` rules. Without a home, K1 ([#2728]) would either put that code next to Ktor and the Maven resolver, or
add a package that the [module boundary check](MODULE_BOUNDARIES.md#checks-in-lint) cannot police.

Status: **decided; nothing here is implemented.** Evidence is source reading of the build files cited below at
`138bf3f8`. No Gradle task ran for this decision.

## Decision

Create one new Gradle project, **`:jenkins:analysis`**, in `jenkins/analysis`, with package
`com.github.albertocavalcante.gvy.jenkins.analysis`. The layout follows `common` and `common:concurrent`
([settings.gradle.kts:47-49][settings]).

| Home                    | Owns                                                                                                                                                                                                                                           | Never owns                                                                            |
| ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------- |
| `:jenkins:analysis`     | The `JenkinsAnalysisContext` type, the role classifier (candidate vs confirmed library roots), the region classifier, the rule and finding contracts, and later the rules. Inputs are Groovy ASTs, root-relative paths and already-loaded data | File, network or process IO; LSP types; CodeNarc                                      |
| `:jenkins`              | IO: update centre, plugin download, stubs, metadata loaders, real-path resolution (`WorkspaceRoots`), configuration loading                                                                                                                    | Rule logic or a second file classifier                                                |
| `:gls`                  | Building the context per document (compile, content identity, workspace facts), the one `JenkinsDiagnosticsProvider`, conversion to LSP, `gls jenkins validate`                                                                                | Jenkins rule logic                                                                    |
| `:diagnostics:codenarc` | Running CodeNarc with the compile data gls injects through `AnalysisCompileProfile` ([#2764])                                                                                                                                                  | A main dependency on `:jenkins`. It may use `:jenkins:analysis`; K1 does not add that |

> [!IMPORTANT]
>
> **What flips it.** The new project exists because `:jenkins` carries IO, so purity can only be enforced at a project
> boundary. If `:jenkins` sheds that stack, meaning Ktor, the update-centre and download code, and its `api` export of
> `:build-tool`, it passes the forbidden-path rule below by itself. The core then becomes a package in `:jenkins`. No
> consumer would drop a dependency any more, and only navigation would improve. That shedding is the work in
> [module boundaries §5](MODULE_BOUNDARIES.md#5-diagnostics-and-build-import--cut-two-costly-dependencies-separately)
> and the Jenkins catalog SDK in the [SDK plan](SDK_EXTRACTION_DELIVERY_PLAN.md).

## Options against the module boundaries rule

[Module boundaries](MODULE_BOUNDARIES.md) says: create a project only when a consumer can drop a dependency or a
lifecycle needs independent tests. §6 adds a named owner, a stable contract and a standalone test.

| Option                                                    | Consequence for each consumer (main configurations at `138bf3f8`)                                                                                                                                                                                                                                                                                                                                                                                                                            | Verdict                                                                                                                                                        |
| --------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **A. New pure project `:jenkins:analysis`**               | **gls** gains one edge and keeps `:jenkins` for loaders. **`:jenkins`** may depend on the core when the classifier's pure half moves there. **codenarc** keeps no main Jenkins edge and could consume the core without Ktor or Maven. **jenkins-extractor** reaches the core at runtime through `:jenkins`, as in C. **Oracle and corpus tests** (shape decided in O0) and the core's own tests compile against Groovy plus gvy contracts only                                               | **Chosen.** The core's test lifecycle is independent, and the IO ban is checked by the build rather than written in a comment, which is the gap [#2390] closes |
| B. Package in an existing pure module (`:semantics:core`) | **gls**: no change. **`:semantics-native`** gets Jenkins rules it never uses. **codenarc** gets no help, since it does not depend on `:semantics:core`. `:semantics:core` stops being framework-neutral, against the ownership table: Jenkins owns step and library semantics, and a shared contract must not import one framework. The other pure modules are worse: `:source` must not reach Groovy, `:parser:api` is a compile-only parser contract, and `:diagnostics:api` exposes LSP4J | Rejected: wrong owner                                                                                                                                          |
| C. Package inside `:jenkins` (`gvy.jenkins.analysis`)     | **gls**: no change. **codenarc** can never use the classifier or rules directly ([#2764] kept it off `:jenkins`). **Oracle and corpus tests** inherit Ktor, classgraph, flexmark and, through `api(project(":build-tool"))`, the Maven resolver, Gradle tooling API and bsp4j. **jenkins-extractor** gets the core, and in phase 1b `:semantics:core`, as in A. The boundary check sees one project, so "no IO in the core" cannot be enforced                                               | Rejected now; the flip condition above makes it right later                                                                                                    |

Honest limit: today every production consumer of the core lives in `:gls` (the LSP provider and
[`gls jenkins validate`][validate]; MCP is not built). No production consumer drops a dependency yet. The project is
justified by the independent-test clause and by enforceable purity. The codenarc and oracle consumers are planned, not
present.

## Dependency diagram

Arrows point from consumer to dependency. Solid arrows are allowed, dotted arrows marked **forbidden** fail the check,
and the dashed `:semantics:core` edge is allowed but arrives only with phase 1b (D3).

```mermaid
flowchart LR
  gls[":gls<br/>composition root"]
  jen[":jenkins<br/>IO: Ktor, update centre, stubs"]
  core[":jenkins:analysis<br/>NEW, pure"]
  cn[":diagnostics:codenarc"]
  ext[":tools:jenkins-extractor"]
  bt[":build-tool<br/>Maven, Gradle tooling, BSP"]
  sem[":semantics:core"]
  papi[":parser:api"]
  src[":source"]
  gls --> core
  gls --> jen
  gls --> cn
  jen --> core
  jen -->|api| bt
  ext --> jen
  core --> papi
  core --> src
  core -.->|phase 1b| sem
  core -.->|forbidden| jen
  cn -.->|forbidden| jen
  sem -.->|forbidden| core
  classDef new fill:#d8f3dc,stroke:#2d6a4f,color:#081c15
  classDef io fill:#ffe8cc,stroke:#9c4a00,color:#3d1d00
  class core new
  class jen,bt io
  linkStyle 9,10,11 stroke:#b00020,stroke-width:2px
```

Text equivalent: `:gls` depends on `:jenkins:analysis`, `:jenkins` and `:diagnostics:codenarc`. `:jenkins` depends on
the core and exports `:build-tool`. `:tools:jenkins-extractor` depends on `:jenkins` only and reaches the core through
it. The core depends on `:parser:api` and `:source`, and on `:semantics:core` from phase 1b. Three directions are
forbidden: core to `:jenkins`, `:diagnostics:codenarc` to `:jenkins`, and `:semantics:core` (like every shared analysis
module) to the core. The colours repeat the labels: green marks the new pure project, orange the IO projects, red the
forbidden edges.

## Architecture-test rule for #2390

K1 adds these rules to [`gradle/module-boundaries.gradle.kts`][check] (`ModuleGraph.verify`, lines 36-66). The check
follows direct and transitive paths over production configurations (`api`, `implementation`, `compileOnly`,
`runtimeOnly` and `*Main` variants), so test-only edges such as codenarc's `testImplementation(project(":jenkins"))`
stay legal. Each rule holds at `138bf3f8`, where `:jenkins:analysis` does not exist yet.

| ID | From                                                                                                                   | Must not reach                                                                                                                                                                                                                                                                 | Message (permitted direction)                                                                                                               |
| -- | ---------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------- |
| J1 | `:jenkins:analysis`                                                                                                    | `:jenkins`, `:build-tool`, `:dsl:gdsl`, `:gls`, `:diagnostics:codenarc`, `:parser:native`; any coordinate in the groups `io.ktor`, `org.apache.maven`, `org.apache.maven.resolver`, `org.gradle`, `ch.epfl.scala`, `io.github.classgraph`, `org.eclipse.lsp4j`, `org.codenarc` | "Jenkins analysis owners: the core is pure. `:gls` and `:jenkins` depend on `:jenkins:analysis` and pass loaded data and ASTs in."          |
| J2 | every `:parser:*`, `:semantics:*`, `:semantics-native`, `:source`, `:common`, `:common:concurrent`, `:diagnostics:api` | `:jenkins`, `:jenkins:analysis`                                                                                                                                                                                                                                                | "Framework owners: Jenkins depends on the shared analysis modules. They never depend on Jenkins."                                           |
| J3 | `:diagnostics:codenarc`                                                                                                | `:jenkins`                                                                                                                                                                                                                                                                     | "CodeNarc owners: the composition root injects Jenkins compile data (`AnalysisCompileProfile`). Use `:jenkins:analysis`, never `:jenkins`." |

The LSP4J ban in J1 also covers `:diagnostics:api`, which declares LSP4J. When that module sheds LSP4J
([module boundaries §5](MODULE_BOUNDARIES.md#5-diagnostics-and-build-import--cut-two-costly-dependencies-separately)),
the core may use its finding model without changing the rule. J1 extends the existing analysis rule that forbids `:gls`.

**Allowed edges.** `:gls`, `:jenkins` and `:diagnostics:codenarc` may depend on the core. The core may depend on
`:parser:api`, `:source`, `:semantics:core`, `:common`, `:common:concurrent` and `org.apache.groovy:groovy`. The
existing acyclicity rule already rejects a return path between the core and `:jenkins`.

**Check change.** `forbid` matches exact targets today, so J1 needs a group match: `io.ktor:*` must match
`io.ktor:ktor-client-core`. `testModuleBoundaries` gets one rejected case per rule, for example:

- `:jenkins:analysis --implementation--> :jenkins`;
- `:jenkins:analysis --implementation--> io.ktor:ktor-client-core`;
- `:semantics:core --implementation--> :jenkins:analysis`;
- `:diagnostics:codenarc --implementation--> :jenkins`.

It also gets accepted cases for `:gls → :jenkins:analysis`, `:jenkins → :jenkins:analysis` and
`:jenkins:analysis → :semantics:core`. The Gradle check does not read Bazel targets, so K1 keeps `//jenkins/analysis` in
step with the Gradle declarations by hand.

## What K1 creates

[K1][#2728] creates the project. Every item below is K1 scope, not this decision's.

- `include("jenkins:analysis")`, `jenkins/analysis/build.gradle.kts` and `jenkins/analysis/BUILD.bazel`. Phase 1a
  declares only Groovy, `:parser:api` (which holds the shared AST helpers from [#2401]) and `:source` (typed content
  identity from F1, [#2394]). No `:semantics:core` edge lands until phase 1b needs it.
- `JenkinsAnalysisContext`, the region classifier, the role classifier and the rule contracts, with no rules.
- **One file classifier.** The pure pattern matching moves from `JenkinsFileDetector` into the role classifier, anchored
  at the workspace or library root. Real-path resolution (`WorkspaceRoots`, which calls `toRealPath`) stays in
  `:jenkins`, and `:jenkins` then depends on the core. gls publishes the classifier's result to CodeNarc, the builtin
  rules and compilation. A confirmed library root gives `src/**` the Jenkins compile context
  ([#2728 comment](https://github.com/albertocavalcante/gvy/issues/2728)).
- In gls: the context builder and the one `JenkinsDiagnosticsProvider`, registered through the injected lists (F2,
  [#2396]).
- Rules J1 to J3 and their regression cases in the boundary check, plus matching rows in the
  [module boundaries table](MODULE_BOUNDARIES.md#checks-in-lint).

<details>
<summary>Build files read at <code>138bf3f8</code></summary>

| Claim                                                                                | Source                                                   |
| ------------------------------------------------------------------------------------ | -------------------------------------------------------- |
| `:jenkins` declares Ktor and exports `:common`, `:dsl:gdsl` and `:build-tool`        | [jenkins/build.gradle.kts:18-42][jenkins-build]          |
| `:build-tool` declares the Gradle tooling API, bsp4j and the Maven resolver          | [build-tool/build.gradle.kts:24-37][build-tool]          |
| codenarc's main edges contain no Jenkins project; its `:jenkins` edge is test-only   | [diagnostics/codenarc/build.gradle.kts:10-30][codenarc]  |
| gls injects Jenkins imports through a data profile                                   | [AnalysisCompileProfile.kt:14-25][profile]               |
| `:semantics:core` uses arrow, `:common`, `:common:concurrent`, `:parser:api`, Groovy | [semantics/core/build.gradle.kts:12-26][semantics]       |
| `:parser:api` has Groovy at compile time only                                        | [parser/api/build.gradle.kts:12-16][parser-api]          |
| `:source` declares no main dependency                                                | [source/build.gradle.kts:22-27][source]                  |
| `:gls` depends on `:jenkins`, codenarc and `:semantics:core`                         | [gls/build.gradle.kts:141-163][gls]                      |
| The extractor depends on `:jenkins`                                                  | [tools/jenkins-extractor/build.gradle.kts:10][extractor] |
| `WorkspaceRoots` resolves real paths (filesystem IO)                                 | [WorkspaceRoots.kt:66][roots]                            |

</details>

[#2390]: https://github.com/albertocavalcante/gvy/issues/2390
[#2394]: https://github.com/albertocavalcante/gvy/issues/2394
[#2396]: https://github.com/albertocavalcante/gvy/issues/2396
[#2401]: https://github.com/albertocavalcante/gvy/issues/2401
[#2711]: https://github.com/albertocavalcante/gvy/issues/2711
[#2728]: https://github.com/albertocavalcante/gvy/issues/2728
[#2764]: https://github.com/albertocavalcante/gvy/pull/2764
[build-tool]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/build-tool/build.gradle.kts#L24-L37
[check]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/gradle/module-boundaries.gradle.kts#L36-L66
[codenarc]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/diagnostics/codenarc/build.gradle.kts#L10-L30
[extractor]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/tools/jenkins-extractor/build.gradle.kts#L10
[gls]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/gls/build.gradle.kts#L141-L163
[jenkins-build]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/jenkins/build.gradle.kts#L18-L42
[parser-api]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/parser/api/build.gradle.kts#L12-L16
[profile]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/diagnostics/codenarc/src/main/kotlin/com/github/albertocavalcante/gvy/diagnostics/codenarc/AnalysisCompileProfile.kt#L14-L25
[roots]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/WorkspaceRoots.kt#L66
[semantics]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/semantics/core/build.gradle.kts#L12-L26
[settings]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/settings.gradle.kts#L47-L49
[source]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/source/build.gradle.kts#L22-L27
[validate]: https://github.com/albertocavalcante/gvy/blob/138bf3f8dd50f557ad1bc02c7e99bf0e038f8be2/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/jenkins/ValidateCommand.kt
