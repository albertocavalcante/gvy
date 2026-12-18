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
inspected for path filters and type resolution. No Gradle task ran.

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
> `:jenkins` moves the package into its own project. Examples are the main code of `:diagnostics:codenarc`, or an SDK or
> MCP host. An oracle project counts only if its classpath must exclude `:jenkins`, for example because of a Groovy 2.4
> classpath conflict. A test-only project can use `testImplementation(project(":jenkins"))`, as codenarc's tests do. The
> move is mechanical because the purity rule below already keeps the package off `:jenkins`'s other packages,
> `:build-tool` and their IO stacks. The new build file only declares the libraries the package imports. The
> [split plan](#split-plan) below describes the move.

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
2. **A source-level rule** sees what the package's files import and call. Detekt runs in the `lint` gate for every
   module ([build.gradle.kts:139-178][root-build]), from `tools/lint/detekt.yml`, together with gvy's own rule set.

**One gvy rule, `JenkinsAnalysisPurity`.** K1 adds it to [`tools/detekt-rules`][detekt-rules]. It builds on the PSI
approach of the existing `PackageUseRule` base, which reads imports, star imports and qualified names by PSI segment.
That base matches one whole package only, so the new rule extends the approach to class-level names, name patterns and
simple names.

- **Scope.** The rule runs only on files whose `package` directive is
  `com.github.albertocavalcante.gvy.jenkins.analysis` or a sub-package. It is scoped by package, not by path, so it
  moves with the sources at the split unchanged. A file in the analysis directory that declares another package would
  escape it, so the guard also pins detekt's `InvalidPackageDeclaration` for `:jenkins` (active, no suppression, no
  baseline entry). The scope includes the core's tests: they build `Path` values without touching the disk, and must
  avoid IO like the main sources.
- **Banned packages.** `io.ktor`, `org.eclipse.aether`, `org.apache.maven`, `org.gradle.tooling`, `ch.epfl.scala`,
  `io.github.classgraph`, `org.eclipse.lsp4j`, `org.codenarc`, `java.nio.channels` and `kotlin.io.path`. A name matches
  a package `P` when it equals `P` or starts with `P.`.
- **Banned classes.** `java.nio.file.Files`, `java.io.File`, `java.io.FileInputStream`, `java.io.FileOutputStream`,
  `java.io.FileReader`, `java.io.FileWriter` and `java.io.RandomAccessFile`.
- **Banned by pattern.** First-party IO and `java.net` other than `URI`. That covers `:jenkins`'s other packages (such
  as `WorkspaceRoots`, `JenkinsPluginManager`, update centre, plugins, stubs, scanning, extraction), `:build-tool`'s
  `gvy.build` packages (Maven, network, Gradle, BSP; on the compile classpath through `api(project(":build-tool"))`) and
  `:common`'s `gvy.common.home` (`ProcessHome` reads the environment and creates directories). The rule matches the
  import path as written, star included, so `java.net.*` and `com.github.albertocavalcante.gvy.jenkins.*` are caught:

  ```text
  ^(java\.net\.(?!URI$)|com\.github\.albertocavalcante\.gvy\.build(\.|$)|com\.github\.albertocavalcante\.gvy\.jenkins\.(?!analysis(\.|$))|com\.github\.albertocavalcante\.gvy\.common\.home(\.|$))
  ```

- **Qualified uses** of all of the above without an import, such as `java.nio.file.Files.exists(p)` or
  `com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots(roots)`. The rule tests each class-name prefix of a qualified
  chain, not the whole chain, so an allowed `java.net.URI.create("x")` or `val u: java.net.URI` passes.
- **Simple names** that need no import or sit on an allowed type: `ProcessBuilder(...)` and `Runtime.getRuntime().exec`
  from `java.lang`, and calls named `toRealPath` or `toFile`.

**Why one gvy rule rather than detekt's `ForbiddenImport`.** Detekt 1.23.8 can scope `ForbiddenImport` by path
(`includes` and `excludes` in `detekt-api-1.23.8.jar`), and that rule needs no type resolution. But it is one global
block: scoping it to this package would stop every other module from using it. It also cannot see qualified uses or
`java.lang` calls, so a second rule would still be needed. `ForbiddenMethodCall` needs type resolution (#2409) and
[never fires in the gate](MODERNIZATION_AUDIT_2026-11.md). The repository scopes rules only with `excludes` today, for
example [detekt.yml:228-236][detekt-yml]. A single gvy rule keeps the list, its tests and its scope in one place. The
[CI guard](../tools/detekt-rules/README.md#ci-guard) then pins it like `ClassHierarchyCopy`: active, no excludes, no
suppressions and no baseline entries. Wildcard imports are also reported by the active `WildcardImport` rule.

**Limits.** The rule guards against accidental IO. It is not a sandbox, and review still covers what it cannot see:

- `System.getenv` and `System.getProperty`;
- `getResourceAsStream` and other class-loader resources;
- `java.nio.file.FileSystems` and `FileSystemProvider`. `FileSystems` stays allowed for the glob `PathMatcher` the
  classifier uses;
- reflection, such as `Class.forName` and `Method.invoke`;
- IO inside allowed libraries the package calls, such as Groovy's `CompilationUnit` or `GroovyClassLoader`.

`java.net.URISyntaxException` is banned with the rest of `java.net`, so build URIs with `URI.create`, which throws an
unchecked `IllegalArgumentException`.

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
- **J2** gains `:jenkins:analysis` as a target, and **J3** stays as it is. `JenkinsAnalysisPurity` moves with the
  sources unchanged, because it is scoped by package. The Bazel target `//jenkins/analysis` mirrors the Gradle
  declarations.

The allowed edges here and in the diagram are illustrative, not a closed list. In phase 1a the package uses Groovy,
`:parser:api` (the shared AST helpers, [#2401]), `:source`, `:common` (`UriPathConverter`, which the detector's pattern
matching uses today) and kotlin-logging. From phase 1b it adds `:semantics:core`.

## What K1 must do because of this decision

K1's full scope lives in [#2728]. This decision adds:

- The package name above, the `JenkinsAnalysisPurity` rule with its rule tests, and the CI-guard pin.
- **Acceptance gates.** Seeded cases in the package fail detekt:
  - `import io.ktor.client.HttpClient`;
  - `import java.net.URL`;
  - `import com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots`;
  - a `ProcessBuilder` call;
  - a qualified `java.nio.file.Files` use.

  `java.net.URI`, a qualified `java.net.URI.create("x")`, a `val u: java.net.URI` type and an import from
  `jenkins.analysis` itself pass. A file in the analysis directory declaring another package fails
  `InvalidPackageDeclaration`. `testModuleBoundaries` holds with J2 and J3 and their cases.
- **One file classifier.** The pure pattern matching moves from `JenkinsFileDetector` into the package's role
  classifier. Real-path resolution (`WorkspaceRoots`, which calls `toRealPath` at [WorkspaceRoots.kt:66][roots]) stays
  in an IO package of `:jenkins`. The classifier cannot import `JenkinsConfiguration` from the root package, so the
  caller passes the file patterns in, or the default patterns move into the package. Data that IO packages load, such as
  catalogue metadata from `gvy.jenkins.metadata`, reaches the core as core-owned types. If a later rule needs that model
  itself, the model moves to a pure home first.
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
