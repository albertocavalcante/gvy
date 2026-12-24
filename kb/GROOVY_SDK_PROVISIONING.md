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

gvy analyses every file with the Groovy 4.0.33 compiler bundled in the server. Real workspaces use other versions:

- Groovy 2.4 for Jenkins;
- 2.5 for Gradle 5 and 6;
- 3.0 for Gradle 7 and 8;
- 4.0 for Gradle 9;
- 5.0 and 6.0 for applications.

Semantic analysis in a target's own version (#2887) needs that version's compiler. Nothing defines:

- where gvy gets it;
- how gvy knows the bytes are what they claim to be;
- where gvy keeps it;
- what happens offline, behind a company mirror, or in a workspace the user has not trusted.

### Scope

This document is about **compilers for semantics**: type resolution, transforms and the semantic port.

**The parser does not use these compilers.** Syntax stays compiler-free:

- Each file is checked against a language profile for its target version (#3154, #3146). That profile is verified
  against real compilers only at development time, through the oracle (#3147).
- Later, the independent frontend (milestone M4 in `kb/INCREMENTAL_REPARSE_DELIVERY_PLAN.md`) takes over syntax.

A missing compiler never costs syntax features. It only limits semantics, and gvy says so.

## What users expect

Two routes:

- **Build projects:** use the compiler the build already declares, with nothing to configure.
- **Everything else:** point at a Groovy installation, or let gvy download one.

gvy is editor-agnostic, so it offers these as settings, a status report and commands. Every download follows gvy's
network policy (`kb/network-policy-contract.md`). Workspace trust (#2634, `docs/lsp/trust-protocol.md`) limits what a
workspace can influence.

## Principles

1. **Trust follows the digest, not the location.**
   - A jar whose SHA-256 is in the pinned table, or that the user trusted explicitly, may load from any source.
   - Any other jar is not loaded until the user trusts its exact digest at user scope.
2. **One place to load from.**
   - Every compiler, including one from an explicit path or from build evidence, is first copied into a
     content-addressed cache. It is verified there, published by atomic rename, and loaded only from that copy.
   - Changing the original file after verification therefore has no effect.
3. **Authority comes from the user, never the workspace.**
   - Settings that choose where compilers come from, or that skip verification, are read like network policy: the client
     sends only inspected user or organisation values, as a new member of the trust protocol's authority object. The
     implementation adds that member to `docs/lsp/trust-protocol.md`.
   - Without `--trust-from-client` the server receives no authority object, so these settings are empty and only pinned
     digests load.
   - Standalone tools take an explicit absolute file.
   - A workspace can say which _version_ it targets. It cannot add sources, repositories, JDKs or trusted digests.
4. **The pinned table is the authority on bytes.**
   - A checksum file next to a jar proves only that the transfer worked, not where the bytes came from.
   - For a pinned version, the jar's SHA-256 must equal the table's, whatever the repository publishes.

## Resolution order

A **target** is identified by the workspace root, the build and the compile task or source set, such as `root-a` /
Gradle / `:app:compileGroovy`. The key includes the root because task names repeat across roots. A Jenkins library or a
build-less workspace is also a target.

For each target, gvy tries the sources below in order. A source whose compiler fails verification is skipped, and the
next one is tried. The status always names the source that won.

```mermaid
flowchart TD
  A[Target needs Groovy X.Y] --> B{Per-target override<br/>in user settings?}
  B -- yes --> V1[Copy into cache, verify]
  B -- no --> C
  V1 -- fails or unknown digest --> C{Build evidence #2073<br/>from a trusted import?}
  C -- yes --> V2[Copy into cache, verify]
  C -- no --> D
  V2 -- fails or unknown digest --> D{Global groovy.sdk.home<br/>in user settings?}
  D -- yes --> V3[Copy into cache, verify]
  D -- no --> E
  V3 -- fails or unknown digest --> E{Cache entry with the<br/>expected digest?}
  E -- yes --> L[Load from cache]
  E -- no --> F{Connected mode, origin approved,<br/>version pinned?}
  F -- yes --> G[Download, verify against pinned table]
  F -- no --> H[Bundled 4.0.33 + notice #2348]
  G -- matches --> L
  G -- mismatch --> H
  V1 -- pinned or user-trusted --> L
  V2 -- pinned or user-trusted --> L
  V3 -- pinned or user-trusted --> L
```

**Text equivalent of the diagram.**

- A per-target override, then build evidence, then a global home each lead to "copy into the cache and verify".
  - A pinned or user-trusted digest loads.
  - A source whose digest is unknown, or that fails verification, is reported in the status, and the next source is
    tried.
- With none of those, a cache entry with the expected digest loads.
- Otherwise, in connected mode, a pinned version on an approved origin is downloaded and verified against the table.
- Every other case uses the bundled 4.0.33 with the mismatch notice from #2348.

### Sources

| # | Source                                                  | Applies when                                     |
| - | ------------------------------------------------------- | ------------------------------------------------ |
| 1 | Per-target override `groovy.sdk.targets[<target>].home` | The user named a compiler for this target        |
| 2 | Build evidence (#2073)                                  | A trusted import reported the compiler classpath |
| 3 | Global `groovy.sdk.home`                                | No build evidence for this target                |
| 4 | Cache                                                   | An entry exists whose digest is the expected one |
| 5 | Managed download                                        | Connected mode, approved origin, pinned version  |
| 6 | Bundled 4.0.33                                          | Everything else                                  |

### How exact each source is

- **Overrides and global home:** the exact jars the user named.
- **Build evidence:** the exact compiler artifact. Compiler configuration and plugins remain approximate. One Groovy
  flag cannot reproduce every historical compiler and plugin setup.
- **Cache and download:** the exact version, identified by digest.
- **Bundled:** approximate, and reported as such.

### Build evidence by build tool

- **Gradle:** `GroovyCompile.groovyClasspath`, through #2073.
  - It can include non-core modules, which must be pinned too (see Pinned table).
  - Gradle-repackaged Groovy jars do not match the table and are treated as unknown digests.
- **Maven:** no evidence yet; tracked in #3162.
  - groovy-eclipse uses `groovy-eclipse-batch`, which is not Apache bytes. It is always an unknown digest.

### Version alone never picks a jar

A target's version, whether from `groovy.language.version`, a dependency, or Jenkins, never selects a jar from the
application runtime classpath. The application may carry a Groovy that the build does not compile with (#2073).

## Pinned table

The pinned table ships with gvy. It lists, per supported release, the SHA-256 of every artifact a realm may load:

- the core jar;
- `groovy-all` and `-indy` variants where they exist;
- any module the realm protocol can request, such as `groovy-json`.

The table is generated at development time by the oracle tooling (#3147), which downloads each artifact, compares it
with Maven Central's checksums, and commits a lock. Changes are reviewed like dependency updates. PR #3161's oracle lock
pins the six core jars today; rollout step 1 extends it to `groovy-all`, the `-indy` jars and the requested modules, and
adds the signature check.

- **Version in the table:** the SHA-256 must match the table exactly.
- **Version newer than the table:** treated as an unknown digest until a gvy update adds it.
- **Unknown digest:** not loaded unless the user trusts that digest explicitly.
  - Before asking, gvy checks the artifact's `.asc` signature against a copy of the Apache Groovy `KEYS` file that ships
    with gvy. Fetching `KEYS` at run time would need another approved origin.
  - The prompt says whether the signature verified.

Maven Central publishes no SHA-256 or SHA-512 for `groovy-2.4.21.jar` and `groovy-all-2.4.21.jar`, only `.md5`, `.sha1`
and `.asc`. Repository checksums therefore cannot verify 2.4.21; only the pinned table can. Later lines publish SHA-256
and SHA-512.

## Managed download

### What it needs that does not exist yet

gvy has no binary-artifact fetcher. `MavenSourceArtifactResolver` only binds a _sources_ jar to a binary digest that the
caller already knows, and nothing calls it in production yet. The embedded Aether session ignores `settings.xml`
mirrors, credentials and proxies; `MavenBuildTool` falls back to the `mvn` command line for those.

A new fetcher reuses:

- `GroovyLspHome`;
- `withSourceCacheLock`;
- the bounded-transfer and cancellation pieces of the source resolver.

Before it ships, it must meet the network-policy adapter rules (`kb/network-policy-contract.md`):

- **Redirects:** each one is authorised before its request.
- **Credentials** are bound to a pair: a user-configured repository and its exact origin.
  - They are never bound to a repository id from a workspace file. A workspace `pom.xml` can declare a repository with
    the same id as the user's company server, pointing anywhere.
- **`settings.xml`:** mirror and server support, including `mirrorOf`, is new work.

### Coordinates

| Groovy          | Coordinates                                                                                                      |
| --------------- | ---------------------------------------------------------------------------------------------------------------- |
| 2.x and 3.x     | `org.codehaus.groovy:groovy:<version>`                                                                           |
| 4.0 and later   | `org.apache.groovy:groovy:<version>`                                                                             |
| Jenkins targets | `org.codehaus.groovy:groovy-all:<version>`, version from the Jenkins profile lock (today 2.4.21), not a constant |

Jenkins bundles `groovy-all`, so Jenkins targets use it (`kb/JENKINS_ORACLE_TOOLING.md`).

### Repositories, in order

Each repository is used only if its origin is approved by network policy. Maven Central gets no implicit approval.

1. **User-configured repositories**, from the user and global Maven `settings.xml` (mirrors and servers, never a
   workspace `.mvn/` file or `-s` argument) and the inspected `groovy.sdk.repositories` user setting.
   - A CDN or a plain URL template is allowed (`https://cdn.example/groovy/{version}/groovy-{version}.jar`).
   - A template has no checksum file, so only pinned versions can come from it.
2. **Repositories from a trusted build import.** Only once execution is granted, and only on approved origins.
3. **Maven Central**, if its origin is approved.

### When downloads happen

- **Cache-only mode (the default):** never. The notice names the version and the command that would fetch it.
- **Connected mode:**
  - Pinned versions download automatically when a target needs them.
  - Other versions download only through an explicit command, because `groovy.language.version` can be set by the
    workspace.
- **Air-gapped machines:** `gls sdk import <jar>` verifies a jar against the pinned table and copies it into the cache.

URLs in `provenance.json`, notices and logs never include credentials or query strings.

## Running the compiler safely

### Analysis policy, per Groovy line

The bundled compiler is kept from running project code by four pieces, all compiled against Groovy 4 internals:

| Piece                          | What it does                                                        |
| ------------------------------ | ------------------------------------------------------------------- |
| `AnalysisCompilerPolicy`       | Disables the Spock and `@Grab` global transforms; strips `@ASTTest` |
| `SdkFallbackGroovyClassLoader` | Hides the global-transform service file from project jars           |
| `AnalysisClassNodeResolver`    | Reads precompiled classes without loading them                      |
| `AnalysisTransformPolicy`      | Controls local transforms                                           |

None of these applies to a compiler loaded in another realm, and some types do not exist in 2.4. For example,
`AnnotationCollectorMode` is absent there, and permitted-subclass reading is 4.0+.

**Gate.** Each supported Groovy line needs a realm-side port of this policy, compiled against that line. It is qualified
by adversarial tests run on that pinned version:

- `@ASTTest`;
- a `META-INF/services` global transform in a dependency jar;
- a local transform from a dependency;
- `@Grab`;
- an annotation collector with a processor.

Realms for a line stay disabled until its tests pass.

### Isolation

Neither isolation choice is a security sandbox (M5.2, M5.4). They contain mistakes and version conflicts, not malicious
code. That is why the policy gate and digest trust come first.

- **In-process realm:** a child-first class loader whose parent is the platform loader.
  - Allowed only where the server's JDK can run that line (see JDK limits).
  - Allowed only where unloading is proven clean. Groovy 2.x metaclass and `ClassValue` state is known to leak.
  - Until that proof exists for 2.x, Jenkins 2.4 targets in a workspace with execution denied get the bundled compiler
    and the #2348 notice, because a child JVM cannot start there either.
- **Child JVM:** speaks the data-only worker protocol (M5.1). No `ClassNode` crosses a realm boundary.
  - The worker bootstrap must load on the oldest worker JDK (M5.1).
  - Sharing one process between classpaths requires the reset proof in M5.3. Otherwise there is one process per compiler
    environment, bounded by the realm budget (M5.4).

### Workspace trust

- **When execution is denied:**
  - No child JVM starts, because the trust protocol allows no process start then.
  - In-process realms may load only pinned or user-trusted digests, with no project classpath.
  - The implementation PR updates `docs/lsp/trust-protocol.md` to say this.
- **Build evidence** counts only from an import that ran with execution granted. The build chooses the classpath and can
  write into `~/.gradle/caches`, so its jars still go through digest trust like any other source.
- **Without `--trust-from-client`**, builds import automatically, as they do today. Build evidence then counts as coming
  from a granted import, and its jars still go through digest trust.

## JDK limits

Measured by the oracle in PR #3161 (not yet on `main`) on Homebrew OpenJDK builds on one Mac. Each cell is either
"identical" (the corpus's parse and in-memory compile verdicts match the JDK 21 run) or "cannot start" (the probe itself
failed to compile on that JDK, a harness limit). The compile verdict runs an in-memory `CompilationUnit` to
`CLASS_GENERATION` with transforms on and no extra class path.

| JDK | 2.4.21       | 2.5.23          | 3.0.25          | 4.0.33       | 5.0.8        | 6.0.2           |
| --- | ------------ | --------------- | --------------- | ------------ | ------------ | --------------- |
| 11  | ✅ identical | ✅ identical    | ✅ identical    | ✅ identical | ✅ identical | ❌ cannot start |
| 17  | ✅ identical | ✅ identical    | ✅ identical    | ✅ identical | ✅ identical | ✅ identical    |
| 21  | ✅ baseline  | ✅ baseline     | ✅ baseline     | ✅ baseline  | ✅ baseline  | ✅ baseline     |
| 25  | ✅ identical | ❌ cannot start | ✅ identical    | ✅ identical | ✅ identical | ✅ identical    |
| 27  | ✅ identical | ❌ cannot start | ❌ cannot start | ✅ identical | ✅ identical | ✅ identical    |

What the table shows:

- **6.0 on JDK 11** cannot start because 6.0 needs JDK 17. That is a lower limit.
- **2.5 on JDK 25 and 27, and 3.0 on JDK 27,** cannot start because the bundled ASM rejects newer class files
  ("Unsupported class file major version 69/71"). Those are upper limits.
- **Semantic analysis of real targets was not measured.** It uses dependency class paths and reads many more JDK
  classes. Treat every cell, including the passing ones, as unknown for it.

The design does not rely on this table at run time:

- **Capability probe.** Each realm reports what it can run through a probe in the M5.1 handshake. The table documents
  results; it does not decide.
- **JDK choice.** A realm that cannot run on the server's JDK uses a child JVM on a JDK named in user authority settings
  (`groovy.sdk.targets[...].javaHome`).
- **No workspace JDK discovery.** JDK discovery never reads workspace files. The deprecated `groovy.java.home` is the
  server and build JDK, not a compiler JDK.

## Cache

```text
<GroovyLspHome cache>/groovy-sdks/v1/sha256/<digest>/<artifact>.jar
<GroovyLspHome cache>/groovy-sdks/v1/sha256/<digest>/provenance.json
<GroovyLspHome cache>/groovy-sdks/v1/index/<group>/<artifact>/<version>  -> digests
```

The index lists entries for display only. The expected digest always comes from the pinned table, the build evidence or
a user setting.

- **Content-addressed:** entries are keyed by digest, so a patched build trusted for one workspace is never served to
  another under a version name.
- **Checked directory:** checked with `GroovyLspHome.ensureTrustedFor` before anything is executed from it. Unlike
  source jars, these are executed.
- **Atomic publish:** copy into a temporary directory, verify, then rename. A jar that fails verification is never
  published.
- **Re-check on load:** the jar is hashed again before the class loader opens it. A mismatch moves the entry to a
  quarantine directory and reports it.
- **Lock:** `withSourceCacheLock`, shared with garbage collection.
- **Budget:** a disk budget (default 1 GiB) through the same admission logic as source jars.
- **Garbage collection:** removes entries no target used for 90 days. Never removes entries in use.
- **Windows:** open jars cannot be deleted, so collection skips them. Only "is a real directory" is checked there; the
  cache relies on the user profile's default permissions.

`provenance.json` records the source, the origin without credentials, the digests, the signature result and the time.

## User experience

**Status line**, one per target in `groovy/status` and in the editor's status view:

- "Groovy 3.0.21 (`root-a`, Gradle `:compileGroovy`)"
- "Groovy 2.4.21 (Jenkins; pinned, from cache)"
- "Groovy 6.0.2 wanted; using bundled 4.0.33 (downloads are off)"

**Commands:**

| Command                     | Effect                                        |
| --------------------------- | --------------------------------------------- |
| `gvy: Download Groovy SDK…` | Downloads a version, following network policy |
| `gvy: Use Groovy SDK at…`   | Writes the user-scope setting                 |
| `gvy: Show Groovy SDKs`     | Lists cached SDKs and where each came from    |

**CLI:** `gls sdk list | fetch <version> | import <jar> | verify | gc`. `fetch` requires the explicit `--network-policy`
file. `gls check --groovy-sdk <path>` covers CI.

**Settings** (user or organisation authority only): `groovy.sdk.home`, `groovy.sdk.targets`, `groovy.sdk.repositories`,
`groovy.sdk.trustedDigests`.

- The client ignores workspace values for these and says so.
- `groovy.language.version` stays a workspace setting. It chooses a version, never a source.

## Failure modes

| Failure                                              | Behaviour                                                                                                   |
| ---------------------------------------------------- | ----------------------------------------------------------------------------------------------------------- |
| Configured path missing or not a Groovy installation | Notice naming the setting; next source                                                                      |
| Digest not pinned and not trusted                    | Not loaded; notice with the signature result and a trust action at user scope                               |
| Download checksum or table mismatch                  | Not published; notice names the origin                                                                      |
| Cache entry changed on disk                          | Quarantined; reloaded from the next source                                                                  |
| Downloads off or origin not approved                 | Bundled compiler and the #2348 notice; no repeated prompts                                                  |
| Realm crash or timeout                               | Semantic features for that target report "compiler unavailable"; syntax keeps working; restart with backoff |
| Policy port missing for a line                       | Realm disabled for that line; bundled compiler with notice                                                  |

## Testing

- **Resolution tests** (pure): the source order, setting scope enforcement, workspace values ignored, network-policy
  denial, trust denied.
- **Verification tests:** a tampered jar, a table mismatch, an unknown digest, the signature check, a re-hash on load,
  and a swap between copy and load.
- **Download tests:** use the existing loopback HTTP fixtures (`VerifiedSourceArtifactResolverTest`,
  `SourceHttpCancellationTest`) to cover redirects, origins and credentials. A file repository does not exercise those
  paths. No network in CI.
- **Policy-port tests:** the adversarial set above, per pinned line.
- **Oracle smoke tests:** for every pinned line, a realm parses the corpus to the oracle's verdicts. They run outside
  `./gradlew test`, using jars the oracle already cached. CI caches them as a separate step. They cover only core jars
  until the lock is extended in rollout step 1.
- **Known gap:** CI has no JDK 11, 25 or 27 runner today. The measured JDK cells stay manual until one exists.

## Rollout

The steps map onto the delivery plan's packets. None changes syntax behaviour.

1. **Pinned table, cache layout and binary fetcher**, with no loading. Includes the network-policy adapter rules: a
   policy change cancels in-flight downloads, and a download that finishes after a policy change is never published.
2. **Policy port for one line**, the bundled 4.x first, then 2.4 for Jenkins, behind the adversarial tests. This is the
   gate for any realm.
3. **Worker protocol and a child JVM realm for one query** from pinned or explicit sources (M5.1, M5.2).
4. **Two incompatible compiler environments in one session** (M5.3). Realm limits and lifecycle (M5.4).
5. **In-process realms**, only for lines whose unloading is proven clean. Until then they are deferred.
6. **Managed download in connected mode.**
7. **On by default**, only for the qualified lines (M8.1), after the packaged egress-denied Linux matrix that network
   policy requires before a default cutover.
