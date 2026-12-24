<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# Groovy SDK provisioning for per-version compilers

**Status:** Proposed. Nothing in this document is implemented.

**Issue:** [#3156](https://github.com/albertocavalcante/gvy/issues/3156), part of
[#2887](https://github.com/albertocavalcante/gvy/issues/2887).

**Baseline:** `cfa8db36`.

## Problem

gvy analyses every file with the Groovy 4.0.33 compiler bundled in the server. Real workspaces use Groovy 2.4 (Jenkins),
2.5 and 3.0 (Gradle 7 and 8), 4.0, 5.0 and 6.0. Semantic analysis in a target's own version (#2887) needs that version's
compiler.

Nothing defines how gvy gets that compiler:

- where it comes from;
- how its bytes are verified;
- where it is cached;
- what happens offline, behind a company mirror or in an untrusted workspace.

### Scope

This document is about **compilers for semantics**: type resolution, transforms and the semantic port.

**The parser does not use these compilers.** Syntax stays compiler-free:

- Each file is checked against a language profile for its target version (#3154, #3146). That profile is verified
  against real compilers only at development time, through the oracle in #3147.
- Later, the independent frontend (milestone M4 in `kb/INCREMENTAL_REPARSE_DELIVERY_PLAN.md`) takes over syntax.

A missing SDK therefore never costs syntax features. It only limits semantics, and gvy says so.

## What users expect

IntelliJ, for example, offers two routes for a Groovy SDK:

- **Gradle or Maven projects:** it uses the Groovy compiler from the project's dependencies, with nothing to configure.
- **Projects without a build:** the user points at a Groovy installation or lets the IDE download one.

gvy needs the same two routes, adapted to an editor-agnostic server:

- settings instead of IDE dialogs;
- a status report instead of a project-structure page;
- downloads that follow gvy's network policy (`kb/network-policy-contract.md`) and workspace trust
  (`docs/lsp/trust-protocol.md`).

## Resolution order

For each **target**, the first source that yields a verified compiler wins. A target is a build source set or compile
task, a Jenkins library, or the workspace when there is no build. The status always names the source used.

```mermaid
flowchart TD
  A[Target needs Groovy X.Y] --> B{groovy.sdk.home set<br/>for this target?}
  B -- yes --> V1[Verify location] --> R[Compiler realm]
  B -- no --> C{Build evidence #2073:<br/>compiler classpath known?}
  C -- yes --> V2[Verify jars] --> R
  C -- no --> D{Cached SDK for X.Y?}
  D -- yes --> V3[Re-verify digest] --> R
  D -- no --> E{Network policy connected<br/>and origin approved?}
  E -- yes --> F[Download by coordinates<br/>project repos → configured mirror → Maven Central] --> V4[Verify checksum + pinned digest] --> R
  E -- no --> G[Bundled 4.0.33 + mismatch notice #2348]
  V1 -- fails --> G
  V2 -- fails --> G
  V3 -- fails --> G
  V4 -- fails --> G
```

| # | Source                                                                           | When it applies                                                                                                                      | Exactness                                 |
| - | -------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------- |
| 1 | **Explicit location**: `groovy.sdk.home`, or `groovy.sdk.targets[<target>].home` | The user points at a Groovy installation folder (`lib/groovy-*.jar`) or at a single core jar                                         | Exact, as configured                      |
| 2 | **Build evidence** (#2073)                                                       | Gradle reports `GroovyCompile.groovyClasspath`; Maven reports the gmavenplus or groovy-eclipse compiler dependencies                 | Exact: the compiler the build itself uses |
| 3 | **Cache**                                                                        | An SDK for the same version and digest was already verified                                                                          | Exact                                     |
| 4 | **Managed download**                                                             | The target's version is known (build evidence, a dependency, `groovy.language.version`, or Jenkins = 2.4.21) but no jar is available | Exact version from a repository           |
| 5 | **Bundled 4.0.33**                                                               | Every other case                                                                                                                     | Approximate; reported by the #2348 notice |

A target's version alone never selects a compiler from the application runtime classpath. The application may bring a
Groovy that the build does not compile with (#2073).

## Managed download

### Coordinates

- 2.x and 3.x: `org.codehaus.groovy:groovy:<version>`.
- 4.0 and later: `org.apache.groovy:groovy:<version>`.

Only the core jar is needed for parsing and conversion. Semantic analysis may need more modules, such as `groovy-json`
for type checking with extensions. The realm protocol requests those explicitly; they are never added implicitly.

### Repositories, in order

1. **The repositories the project's build already uses**, including mirrors and credentials. Use the Maven settings
   (`settings.xml` mirrors, servers and credentials) and the repositories gvy learns from the Gradle model. Company
   users get their Artifactory or Nexus with no extra setup.
2. **`groovy.sdk.repositories`**: an ordered list of repository URLs.
   - A CDN or a plain URL template is allowed (`https://cdn.example/groovy/{version}/groovy-{version}.jar`) for
     organisations that publish compilers outside a Maven layout.
   - This list is user or organisation configuration. Like network policy, workspace settings cannot add to it.
3. **Maven Central**, unless the organisation's settings remove it.

### Reuse what gvy already has

Downloads reuse the Aether-based resolver behind source jars:

- `MavenSourceArtifactResolver` and `VerifiedSourceArtifactResolver` in `:build-tool`;
- the cache home `GroovyLspHome.cacheDirectory(...)` and the `SourceCacheLock` locking.

These already bind an artifact to repository checksums before use. Nothing new is needed for repository access or
credentials.

### Network policy

`kb/network-policy-contract.md` governs every download.

- In **cache-only** mode (the default), gvy never downloads. It reports "Groovy 3.0 SDK not cached; downloads are off"
  with the exact command or setting that would fetch it.
- In **connected** mode, the repository origin must be on the approved list. Workspace settings can never widen it.

## Verification

A compiler is code that gvy runs, so its bytes must be known before gvy loads it.

| Check               | Applies to                   | Rule                                                                                                                               |
| ------------------- | ---------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| Repository checksum | Downloads                    | SHA-256 or SHA-512 published next to the jar must match. SHA-1 or MD5 alone are not enough.                                        |
| Pinned digest table | Downloads and build evidence | gvy ships SHA-256 for known Apache Groovy core jars of every supported line. A match means "known Apache release".                 |
| Unknown digest      | Any source                   | Not loaded unless the user explicitly trusts that exact digest (an allowlist in user settings). Covers patched internal builds.    |
| Re-check on load    | Cache                        | Every load re-hashes the jar, so a cache someone tampered with is refused, as `RuntimeGroovySdk` already does for the bundled SDK. |

The pinned table is generated at development time from Maven Central by the oracle tooling (#3147), which already keeps
a SHA-256 lock. It is reviewed like any other dependency change.

## Trust and isolation

- **Workspace trust.** An SDK from a project-local path, meaning a jar inside the workspace and not in a repository
  cache, counts as workspace code. It loads only when execution is granted (`docs/lsp/trust-protocol.md`). Explicit user
  settings, build evidence from a trusted import, and verified downloads do not depend on the workspace.
- **No project code runs.** Compilers run under `AnalysisCompilerPolicy`: project global transforms are disabled,
  `@Grab` is off, and `@ASTTest` is stripped. The rules match the bundled compiler's today.
- **Isolation.** Each realm uses one of two isolation levels:
  - a child-first `URLClassLoader` with the platform loader as parent, when the compiler runs on the server's JDK;
  - a supervised child JVM speaking the data-only worker protocol, when the compiler needs a different JDK or must be
    isolated from the server heap.

  Realm results are detached data. No `ClassNode` crosses a realm boundary.
- **JDK floor.**
  - Measured by the oracle (#3147) on 2026-12-24 with the pinned core jars, through parsing and AST conversion:

    | JDK | 2.4.21 | 2.5.23 | 3.0.25 | 4.0.33 | 5.0.8 | 6.0.2           |
    | --- | ------ | ------ | ------ | ------ | ----- | --------------- |
    | 11  | ✅     | ✅     | ✅     | ✅     | ✅    | ❌ cannot start |
    | 17  | ✅     | ✅     | ✅     | ✅     | ✅    | ✅              |
    | 21  | ✅     | ✅     | ✅     | ✅     | ✅    | ✅              |
    | 25  | ✅     | ❌     | ✅     | ✅     | ✅    | ✅              |
    | 27  | ✅     | ❌     | ❌     | ✅     | ✅    | ✅              |

    The ❌ cells on JDK 25 and 27 are the bundled ASM refusing newer class files ("Unsupported class file major version
    69/71"). Semantic analysis reads JDK classes the same way, so it fails there too.
  - The server's JDK therefore cannot host every realm. A realm runs in-process only when its version passes on the
    server's JDK, according to this table, which an oracle smoke test keeps current. Otherwise it runs in a child JVM on
    a configured `groovy.sdk.targets[...].javaHome`, or on a toolchain JDK found through the existing `groovy.java.home`
    lookup.
  - These results cover only parsing and conversion. Semantic phases must be measured again before step 4 of the
    rollout.

## Cache layout

```text
<GroovyLspHome cache>/groovy-sdks/v1/<group>/<version>/<sha256>/groovy-<version>.jar
<GroovyLspHome cache>/groovy-sdks/v1/<group>/<version>/<sha256>/provenance.json
```

- `provenance.json` records the source (setting, build, repository URL), the digests, the verification result and the
  time.
- The cache is shared by every workspace and kept until removed. A garbage-collection command removes versions that no
  workspace used for N days.

## User experience

**Status.** Each target shows one line, in `groovy/status` and in the editor's status view:

- "Groovy 3.0.21 (Gradle `:compileGroovy`)"
- "Groovy 2.4.21 (Jenkins; downloaded from Maven Central)"
- "Groovy 6.0.2 wanted; using bundled 4.0.33 (downloads are off)"

**Commands.**

| Command                     | Effect                                                     |
| --------------------------- | ---------------------------------------------------------- |
| `gvy: Download Groovy SDK…` | Picks a version and downloads it, following network policy |
| `gvy: Use Groovy SDK at…`   | Writes `groovy.sdk.home` to user settings                  |
| `gvy: Show Groovy SDKs`     | Lists cached SDKs with provenance                          |

**CLI.** `gls sdk list | fetch <version> | verify | gc`. `gls check --groovy-sdk <path>` covers CI.

**Settings.** `groovy.sdk.home`, `groovy.sdk.targets`, `groovy.sdk.repositories` and `groovy.sdk.trustedDigests`. All
are user or organisation scope. Workspace scope may select among SDKs already allowed by user settings, but it cannot
add sources.

## Failure modes

| Failure                                              | Behaviour                                                                                                             |
| ---------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------- |
| Configured home missing or not a Groovy installation | Error notice naming the setting; falls back to the next source                                                        |
| Checksum mismatch                                    | Refused; the cached copy is quarantined; the notice names the repository                                              |
| Unknown digest                                       | Not loaded; the notice offers to trust it, at user scope                                                              |
| Downloads off or origin not approved                 | Bundled compiler plus the #2348 notice; no repeated prompts                                                           |
| Realm crash or timeout                               | Semantic features for the target report "compiler unavailable"; syntax keeps working; the realm restarts with backoff |
| Two targets need different JDKs                      | One child JVM per JDK, bounded by the realm budget in #2887                                                           |

## Testing

- **Pure resolution tests.** Each source in the order, settings precedence, the workspace-scope restrictions, and
  network-policy denial.
- **Verification tests.** Tampered jar, wrong checksum, unknown digest, cache re-hash.
- **A repository fixture** (a local file repository) for download, mirror and credentials paths, with no network in CI.
- **Oracle-backed smoke tests.** For every pinned version, the realm loads it and parses a small case set to the same
  verdicts as the oracle's `oracle.json`.

## Rollout

1. Pinned digest table and cache layout, with no loading yet.
2. Realm for build evidence and explicit locations, behind a setting that is off by default.
3. Managed download, following network policy.
4. Child JVM realms for JDK floors.
5. Default on, once the semantic port (#2886) serves real queries from realms.

Each step ships with its tests and an updated status line. None changes syntax behaviour.
