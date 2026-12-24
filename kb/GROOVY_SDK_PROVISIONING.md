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

## Terms

- **Target.** What one compiler serves. It is identified by the workspace root, the build, and the compile task or
  source set, for example `root-a` / Gradle / `:app:compileGroovy`. The root is part of the key because task names
  repeat across roots. A Jenkins library or a build-less workspace is also a target.
- **Environment.** The complete, closed set of compiler jars one realm may load. It is described by a manifest listing:
  - the Groovy release and variant (core, `-indy`, `groovy-all`);
  - the ordered module list, each with its role and SHA-256;
  - the policy adapter that runs with it (see Running the compiler safely).
- **Environment identity.** The target key, the manifest digest, the JDK identity, the adapter version and the classpath
  generation. Semantic facts belong to an environment identity. When any part changes, facts from the old identity are
  retired.
- **Realm.** A running compiler environment, either in-process or in a child JVM.
- **Qualified pair.** An exact compiler digest set plus an adapter version that passed the adversarial policy tests.

## Principles

1. **Trust follows the digest, not the location.**
   - A jar whose SHA-256 is in the pinned table, or that the user trusted explicitly, may come from any source.
   - Any other jar is not loaded until the user trusts its exact digest at user scope.
2. **Trusting bytes is not the same as qualifying them.**
   - Digest trust says the bytes are the ones the user meant.
   - Only a qualified pair is known not to run workspace code during analysis.
   - An unqualified environment never runs while execution is denied. When execution is granted it may run only in a
     child JVM, labelled "unqualified", because the user already allowed the workspace's build to run code.
3. **Load only verified bytes, never a path that can change.**
   - Every jar, including one from an explicit path or from build evidence, is copied into a protected cache, hashed,
     and published by atomic rename.
   - The realm reads each jar into memory, hashes the in-memory bytes, and defines classes from those bytes. It never
     reopens a path after the hash.
   - A child JVM worker repeats the hash on the bytes it reads and refuses any mismatch.
4. **Authority comes from the user, never the workspace.**
   - Settings that choose where compilers come from, which repositories to use, which JDK to run, or which digests to
     trust are read like network policy. The client sends only inspected user or organisation values, as a new member of
     the trust protocol's authority object. The implementation adds that member to `docs/lsp/trust-protocol.md`.
   - Without `--trust-from-client` the server receives no authority object. These settings are then empty, and only
     pinned digests in qualified pairs load.
   - A workspace can say which _version_ it targets. It cannot add sources, repositories, JDKs or trusted digests.
5. **The pinned table is the authority on official bytes.**
   - A checksum file next to a jar proves only that the transfer worked, not where the bytes came from.
   - A managed download of a pinned version must match the table's SHA-256 exactly. A mismatch is never overridable.
6. **Fail closed.** When a guarantee in this document cannot be established, the realm does not start. The target gets
   the bundled compiler and a notice that names the reason.

## Choosing the release

The exact release is decided before any jar is chosen. gvy always reports both the requested and the actual version
("Groovy 3.0 requested; using 3.0.25").

| Input                                                        | Exact release                                          |
| ------------------------------------------------------------ | ------------------------------------------------------ |
| Build evidence (#2073, #3162)                                | The release in the evidence                            |
| Per-target override in user settings                         | The release of the named jars                          |
| Jenkins target                                               | The version in the Jenkins profile lock (today 2.4.21) |
| `groovy.language.version` or a dependency, giving only `X.Y` | The newest pinned release of that line in gvy's table  |

When inputs disagree, the order is:

1. a per-target override;
2. build evidence;
3. the Jenkins profile;
4. the language version.

The status shows the disagreement.

A file that belongs to two targets, such as a shared file in a Jenkins library and a Gradle source set, is analysed once
per environment identity. Each result is labelled with its target.

A target's version never selects a jar from the application runtime classpath. The application may carry a Groovy that
the build does not compile with (#2073).

## Resolution order

For each target, gvy looks for candidate environments in this order:

| # | Candidate                                               | Considered when                                                                         |
| - | ------------------------------------------------------- | --------------------------------------------------------------------------------------- |
| 1 | Per-target override `groovy.sdk.targets[<target>].home` | The user named jars for this target                                                     |
| 2 | Build evidence (#2073, #3162)                           | An import reported the compiler classpath (see Workspace trust for which imports count) |
| 3 | Global `groovy.sdk.home`                                | No earlier candidate was accepted                                                       |
| 4 | Cache                                                   | An entry exists for the exact release whose digests are pinned or user-trusted          |
| 5 | Managed download                                        | Connected mode, approved origin, pinned release                                         |
| 6 | Bundled 4.0.33                                          | No candidate passed admission                                                           |

A candidate is **accepted** when every jar in its environment is verified and trusted (pinned, or user-trusted at user
scope). A candidate that fails is reported in the status, and the next one is tried.

An accepted environment then goes through **realm admission**. Admission requires all of these:

- **a qualified pair**, or an unqualified environment in a granted workspace, which runs only in a child JVM;
- **a compatible JDK:** the capability probe passes on the server's JDK, or on a JDK named in user authority settings;
- **execution authority** for the isolation the realm needs: a child JVM needs execution granted;
- **isolation the line allows:** in-process only where unloading is proven clean.

If admission fails, the target gets the bundled compiler and a notice that names the failed condition. Admission never
moves on to the next candidate: the accepted environment is the right compiler for the target, and running a different
one silently would give wrong answers.

```mermaid
flowchart TD
  A[Target: exact release chosen] --> B{Next candidate<br/>in resolution order}
  B -- candidate --> V[Copy into protected cache,<br/>hash, check trust]
  V -- verified and trusted --> R{Realm admission:<br/>qualified pair, JDK probe,<br/>authority, isolation}
  V -- fails or unknown digest --> B
  B -- none left --> H[Bundled 4.0.33 + notice #2348]
  R -- admitted --> L[Load verified bytes from memory]
  R -- refused --> H
```

**Text equivalent of the diagram.**

- Candidates are tried in the resolution order. Each is copied into the protected cache, hashed and checked for trust.
- A candidate that fails verification, or has an unknown digest, is reported, and the next candidate is tried.
- The first accepted environment goes to realm admission: qualified pair, JDK probe, execution authority and allowed
  isolation.
- If admitted, the realm loads the verified bytes from memory.
- If refused, or if no candidate is accepted, the target uses the bundled 4.0.33 with the #2348 notice. The notice says
  which condition failed.

## Build evidence

- **Gradle:** `GroovyCompile.groovyClasspath`, through #2073.
  - It can include non-core modules, which must be pinned too (see Pinned table).
  - Gradle-repackaged Groovy jars do not match the table, so they count as unknown digests.
- **Maven:** no evidence yet; tracked in #3162.
  - groovy-eclipse compiles with `groovy-eclipse-batch`, which is not Apache Groovy bytes. It is always an unknown
    digest.

Build evidence supplies **artifacts already on disk**, never repositories. The jars it names go through the same copy,
hash and trust checks as any other candidate.

## Pinned table

The pinned table ships with gvy. For each supported release it lists the SHA-256 of every artifact an environment may
contain:

- the core jar;
- `groovy-all` and `-indy` variants where they exist;
- any module the realm protocol can request, such as `groovy-json`.

The oracle tooling (#3147) generates it at development time. It downloads each artifact, compares it with Maven
Central's checksums, and commits a lock. Changes are reviewed like dependency updates. PR #3161's oracle lock pins the
six core jars today. Rollout step 1 extends it to `groovy-all`, the `-indy` jars and the requested modules, and adds
signature checks.

Maven Central publishes no SHA-256 or SHA-512 for `groovy-2.4.21.jar` and `groovy-all-2.4.21.jar`, only `.md5`, `.sha1`
and `.asc`. Repository checksums therefore cannot verify 2.4.21; only the pinned table can.

### Official, private and unlisted bytes

The same coordinates can carry different bytes. Each case has one outcome:

| Case                                                                              | Outcome                                             |
| --------------------------------------------------------------------------------- | --------------------------------------------------- |
| Managed download of a pinned release, digest matches                              | Accepted as official                                |
| Managed download of a pinned release, digest differs                              | Refused; never overridable; notice names the origin |
| Explicit path or build evidence, pinned release, digest differs (a private build) | Unknown digest; needs a user trust entry            |
| Release not in the table (newer or private)                                       | Unknown digest; needs a user trust entry            |

A **trust entry** (`groovy.sdk.trustedDigests`) is user-scoped. It names:

- the exact SHA-256;
- the artifact role (core, module name, or variant);
- optionally, the target keys it applies to. Without target keys it applies to every target.

Removing the entry revokes it. Every environment identity that used it is retired, and its targets resolve again.

Cache entries are keyed by digest. A private build is therefore never served under an official release name to a target
that did not trust it.

### Signature check before asking for trust

Before gvy asks the user to trust an unknown digest, it checks the artifact's detached `.asc` signature. It checks
against a copy of the Apache Groovy `KEYS` file that ships with gvy; fetching `KEYS` at run time would need another
approved origin.

| Signature state | Meaning                                             | Trust allowed       |
| --------------- | --------------------------------------------------- | ------------------- |
| Verified        | Signed by an Apache Groovy release key              | Yes                 |
| Invalid         | Signature present and wrong                         | No                  |
| Missing         | No `.asc` available (private builds)                | Yes, with a warning |
| Unavailable     | Not fetched: cache-only mode or origin not approved | Yes, with a warning |

- Fetching a `.asc` is a network request under the same policy as the jar.
- The prompt shows the exact digest and the signature state.
- Unknown bytes wait in a non-executable staging directory until the user decides. When trust is granted, the same
  staged bytes are hashed again before they are published to the cache.

## Managed download

### What it needs that does not exist yet

gvy has no binary-artifact fetcher today.

- `MavenSourceArtifactResolver.resolveVerifiedSourceArtifact` binds a _sources_ jar to a binary digest the caller
  already knows. It has no production caller at the baseline.
- `MavenSourceArtifactResolver.resolveSourceJar` is used in production (source navigation, Jenkins plugins), but it uses
  an ordinary cache lookup with no digest binding. It must not be used for compilers.
- The embedded Aether session ignores `settings.xml` mirrors, credentials and proxies. `MavenBuildTool` falls back to
  the `mvn` command line for those.

A new fetcher reuses `GroovyLspHome`, `withSourceCacheLock`, and the bounded-transfer and cancellation pieces of the
verified source path. Before it ships, it must meet the network-policy adapter rules (`kb/network-policy-contract.md`):

- **Redirects:** each hop is authorised before its request. HTTPS never downgrades to HTTP.
- **Credentials** are bound to a pair: a user-configured repository and its exact origin. They are never attached
  because a workspace file uses the same repository id or path.
- **Policy changes:** a policy change cancels in-flight downloads, and a download that finishes after a policy change is
  never published.

### Coordinates

| Groovy          | Coordinates                                                                       |
| --------------- | --------------------------------------------------------------------------------- |
| 2.x and 3.x     | `org.codehaus.groovy:groovy:<version>`                                            |
| 4.0 and later   | `org.apache.groovy:groovy:<version>`                                              |
| Jenkins targets | `org.codehaus.groovy:groovy-all:<version>`, version from the Jenkins profile lock |

Jenkins bundles `groovy-all`, so Jenkins targets use it (`kb/JENKINS_ORACLE_TOOLING.md`).

### Repositories

Repositories come **only** from user or organisation configuration:

- the user and global Maven `settings.xml`, including mirrors and servers. Never a workspace `.mvn/` file, and never a
  `-s` argument;
- the inspected `groovy.sdk.repositories` user setting. A CDN or URL template is allowed there
  (`https://cdn.example/groovy/{version}/groovy-{version}.jar`). A template has no checksum file, so only pinned
  releases can come from it;
- Maven Central, if the user's configuration lists it or no repository is configured.

gvy first applies mirror rules: a mirror _replaces_ the repositories it matches (`mirrorOf`). The result is the
effective repository list, which is then tried in order.

| Outcome for a repository                               | Next step                                                 |
| ------------------------------------------------------ | --------------------------------------------------------- |
| Artifact not found (404)                               | Try the next repository                                   |
| Transient failure (timeout, 5xx) after bounded retries | Try the next repository                                   |
| Origin not approved by policy                          | **Stop.** Report the policy code; try no other repository |
| Invalid URL, stale policy, or HTTPS-to-HTTP redirect   | **Stop.** Report the policy code                          |
| Checksum or table mismatch                             | **Stop.** Report it as a possible attack                  |

Stopping on a policy denial matters. Falling through to Maven Central would send the coordinate outside the company
network and bypass the mirror the user chose.

### When downloads happen

- **Cache-only mode (the default):** never. The notice names the release and the command that would fetch it.
- **Connected mode:**
  - Pinned releases download automatically when a target needs them.
  - Other releases download only through an explicit command, because `groovy.language.version` can be set by the
    workspace. Their bytes wait in staging until the user trusts their digest.
- **Air-gapped machines:** `gls sdk import <jar> [--asc <file>]` copies a jar into staging and checks it against the
  pinned table. A private jar with no signature can be trusted with the "missing" state. No network request is made.

URLs in `provenance.json`, notices and logs never include credentials or query strings.

## Running the compiler safely

### Analysis policy, per Groovy line

Four pieces keep the bundled compiler from running project code. All of them are compiled against Groovy 4 internals:

| Piece                          | What it does                                                        |
| ------------------------------ | ------------------------------------------------------------------- |
| `AnalysisCompilerPolicy`       | Disables the Spock and `@Grab` global transforms; strips `@ASTTest` |
| `SdkFallbackGroovyClassLoader` | Hides the global-transform service file from project jars           |
| `AnalysisClassNodeResolver`    | Reads precompiled classes without loading them                      |
| `AnalysisTransformPolicy`      | Controls local transforms                                           |

None of these applies to a compiler loaded in another realm, and some types do not exist in 2.4. For example,
`AnnotationCollectorMode` is absent there, and permitted-subclass reading is 4.0+.

Each supported line therefore needs a realm-side **policy adapter**, compiled against that line. An adapter version and
an exact compiler digest set become a **qualified pair** only after these adversarial tests pass on those bytes:

- `@ASTTest`;
- a `META-INF/services` global transform in a dependency jar;
- a local transform from a dependency;
- `@Grab`;
- an annotation collector with a processor.

The qualification table ships with gvy next to the pinned table. A private build or a new patch release is not qualified
until it is tested, even if its digest is trusted.

### Closed environments

A realm loads exactly the jars in its environment manifest, from the verified in-memory bytes.

- **No classpath expansion.** `Class-Path` manifest entries, installation `lib/` discovery and service-file additions
  outside the manifest are ignored.
- **One release.** Modules from different releases, duplicate classes across jars, or extra jars are refused.
- **No project bytecode.** Project classes are never loaded into the compiler's class loader. They are read as data
  through the class-file metadata path (`AnalysisClassNodeResolver` today; the semantic port in #2886).
- **Checked origins.** Every class and resource a realm loads must come from a manifest entry, which a test asserts. The
  bundled SDK already follows the same rule (`RuntimeGroovySdk`).

### Isolation

Neither isolation choice is a security sandbox (M5.2, M5.4). They contain mistakes and version conflicts, not malicious
code. That is why digest trust, qualification and closed environments come first.

- **In-process realm:** a class loader built from the in-memory bytes, whose parent is the platform loader.
  - Allowed only where the capability probe passes on the server's JDK.
  - Allowed only where unloading is proven clean. Groovy 2.x metaclass and `ClassValue` state is known to leak.
  - Until that proof exists for 2.x, Jenkins 2.4 targets in a workspace with execution denied get the bundled compiler
    and the #2348 notice, because a child JVM cannot start there either.
- **Child JVM:** speaks the data-only worker protocol (M5.1). No `ClassNode` crosses a realm boundary.
  - The worker bootstrap must load on the oldest worker JDK (M5.1).
  - Sharing one process between classpaths requires the reset proof in M5.3. Otherwise there is one process per
    environment identity, bounded by the realm budget (M5.4).

### Workspace trust

- **While execution is denied:**
  - No child JVM starts, because the trust protocol allows no process start then.
  - In-process realms may run only qualified pairs, with no project classpath.
- **Build evidence** counts only from an import that ran with execution granted. Without `--trust-from-client`, builds
  import automatically, as they do today, so build evidence from those imports counts too. Either way, its jars go
  through digest trust; build evidence never adds repositories.
- **Revocation** (granted, then denied):
  - Every realm admission and every result carries the authority generation it was made under.
  - On revocation gvy stops dispatching to realms and cancels or stops child JVMs. It discards replies from the old
    generation, drops imported build evidence, and invalidates semantic results that depended on them.
  - Only qualified in-process realms without a project classpath stay available. Syntax keeps working, and
    `WORKSPACE_NOT_TRUSTED` is reported as today.
  - A later grant starts a new generation and resolves targets again.
- The implementation updates `docs/lsp/trust-protocol.md` with the in-process exception and these revocation rules.

## JDK compatibility

Measured by the oracle in PR #3161 (not yet on `main`) on Homebrew OpenJDK builds on one Mac. The oracle runs a Groovy
script per case. The JDK 21 run is the baseline. Each other cell is either:

- **identical:** the corpus's parse and in-memory compile verdicts match the baseline;
- **probe failed:** the oracle's probe script did not run on that JDK.

| JDK | 2.4.21       | 2.5.23          | 3.0.25          | 4.0.33       | 5.0.8        | 6.0.2           |
| --- | ------------ | --------------- | --------------- | ------------ | ------------ | --------------- |
| 11  | ✅ identical | ✅ identical    | ✅ identical    | ✅ identical | ✅ identical | ❌ probe failed |
| 17  | ✅ identical | ✅ identical    | ✅ identical    | ✅ identical | ✅ identical | ✅ identical    |
| 21  | baseline     | baseline        | baseline        | baseline     | baseline     | baseline        |
| 25  | ✅ identical | ❌ probe failed | ✅ identical    | ✅ identical | ✅ identical | ✅ identical    |
| 27  | ✅ identical | ❌ probe failed | ❌ probe failed | ✅ identical | ✅ identical | ✅ identical    |

What the measurement does not establish:

- **Why each probe failed.** The logs report "Unsupported class file major version 69/71" from the bundled ASM while the
  probe script compiled, and 6.0's documented JDK 17 floor. These are likely causes, not verified ones. A precompiled
  worker, which needs no script compilation, may behave differently.
- **Semantic analysis of real targets.** It uses dependency class paths and reads many more JDK classes, and it was not
  measured. Treat every cell, including the passing ones, as unknown for it.

So the table only documents results; it decides nothing.

- **Capability probe.** Each realm runs a probe in the M5.1 handshake. The probe records separately: JVM start, compiler
  initialisation, and a small analysis. Admission uses that result.
- **JDK choice.** A realm that cannot run on the server's JDK uses a child JVM on a JDK named in user authority settings
  (`groovy.sdk.targets[...].javaHome`). With none configured, or if the probe fails, admission fails and the notice says
  so.
- **No workspace discovery.** JDK discovery never reads workspace files. The deprecated `groovy.java.home` is the server
  and build JDK, not a compiler JDK.

## Cache

```text
<GroovyLspHome cache>/groovy-sdks/v1/sha256/<digest>/<artifact>.jar
<GroovyLspHome cache>/groovy-sdks/v1/sha256/<digest>/provenance.json
<GroovyLspHome cache>/groovy-sdks/v1/staging/<random>/          (non-executable, unknown bytes awaiting trust)
<GroovyLspHome cache>/groovy-sdks/v1/index/<group>/<artifact>/<version>  -> digests
```

The index is for display only. The expected digest always comes from the pinned table, the build evidence, or a user
trust entry.

- **Protected tree.** Every directory from the absolute user home down to each artifact is checked before use:
  - it is owned by the user and not writable by other accounts;
  - it is not a symbolic link or, on Windows, a reparse point.

  `GroovyLspHome.ensureTrustedFor` and `TrustedDirectory` check one directory each today, so the check is extended to
  the whole chain. Where it cannot be established, realms do not start. This includes Windows when the ACL cannot be
  read.
- **Atomic publish.** Copy into staging, hash, then rename into `sha256/<digest>/`. A jar that fails verification is
  never published.
- **In-memory load.** Realms hash the bytes they read and define classes from those bytes. Changing the file afterwards
  has no effect.
- **Re-check.** A cached file whose hash no longer matches its directory name is moved to a quarantine directory and
  reported.
- **Lock.** `withSourceCacheLock`, shared with garbage collection.
- **Budget.** A disk budget (default 1 GiB) through the same admission logic as source jars.
- **Garbage collection.** Removes entries no environment identity used for 90 days, and never removes entries in use. On
  Windows, open jars cannot be deleted, so collection skips them.

`provenance.json` records the source, the origin without credentials, the digests, the signature state and the time.

## User experience

**Status line**, one per target in `groovy/status` and in the editor's status view:

- "Groovy 3.0.21 (`root-a`, Gradle `:compileGroovy`)"
- "Groovy 2.4.21 (Jenkins; pinned, from cache)"
- "Groovy 3.0 requested; using 3.0.25 (pinned)"
- "Groovy 6.0.2 wanted; using bundled 4.0.33 (downloads are off)"
- "Groovy 4.0.33-company (trusted private build; unqualified, child JVM)"

**Commands:**

| Command                     | Effect                                                     |
| --------------------------- | ---------------------------------------------------------- |
| `gvy: Download Groovy SDK…` | Downloads a release, following network policy              |
| `gvy: Use Groovy SDK at…`   | Writes the user-scope setting                              |
| `gvy: Show Groovy SDKs`     | Lists cached SDKs, where each came from, and qualification |

**CLI:** `gls sdk list | fetch <version> | import <jar> [--asc <file>] | verify | gc`. `fetch` requires the explicit
`--network-policy` file. `gls check --groovy-sdk <path>` covers CI.

**Settings** (user or organisation authority only): `groovy.sdk.home`, `groovy.sdk.targets`, `groovy.sdk.repositories`,
`groovy.sdk.trustedDigests`.

- The client ignores workspace values for these and says so.
- `groovy.language.version` stays a workspace setting. It chooses a version, never a source.

## Failure modes

| Failure                                              | Behaviour                                                                                                   |
| ---------------------------------------------------- | ----------------------------------------------------------------------------------------------------------- |
| Configured path missing or not a Groovy installation | Notice naming the setting; next candidate                                                                   |
| Digest not pinned and not trusted                    | Bytes kept in staging; notice with signature state and a trust action at user scope; next candidate         |
| Managed download mismatch                            | Not published; acquisition stops; notice names the origin                                                   |
| Policy denial, invalid URL or downgrade              | Acquisition stops with the policy code; no other repository tried                                           |
| Cache entry changed on disk                          | Quarantined; target resolves again                                                                          |
| Unsafe cache directory                               | Realms disabled; bundled compiler with notice                                                               |
| Accepted environment refused at admission            | Bundled compiler with a notice naming the failed condition                                                  |
| Realm crash or timeout                               | Semantic features for that target report "compiler unavailable"; syntax keeps working; restart with backoff |
| Authority revoked                                    | Realms of the old generation retired; late replies dropped                                                  |

## Testing

- **Resolution and admission** (pure): candidate order, release choice, admission conditions, setting scope, network
  policy denial, trust denied and revoked.
- **Decision table:** identical coordinates with official and private bytes across two roots, with trust granted, scoped
  and revoked, a cache hit, and a managed download mismatch. All must match this document's tables.
- **Verification:** a tampered jar, a table mismatch, an unknown digest, each signature state, and replacement of the
  file after the hash (before the first and before a later class read). No substituted class may run.
- **Cache tree:** unsafe intermediate directories, symbolic links, Windows junctions and permissive ACLs. Realms must
  refuse to start.
- **Closed environments:** an extra installation jar, a `Class-Path` entry, duplicate classes, mixed-release modules,
  and a project-supplied `GroovyObject`. Every loaded class must originate from the manifest.
- **Downloads:** the existing loopback HTTP fixtures (`VerifiedSourceArtifactResolverTest`,
  `SourceHttpCancellationTest`) cover:
  - a denied mirror with approved Central, which must make no follow-up request;
  - a mirror covering every repository;
  - an HTTPS-to-HTTP redirect;
  - credentials offered to a workspace-declared repository id, which must not be attached;
  - a policy change during a download.

  CI has no network for these.
- **Policy adapters:** the adversarial set, per qualified pair. Also check that a trusted but unqualified digest cannot
  start a realm while execution is denied.
- **Oracle smoke tests:** for every pinned release, a realm parses the corpus to the oracle's verdicts. They run outside
  `./gradlew test`, using jars the oracle already cached. They cover only core jars until the lock is extended in
  rollout step 1.
- **Known gap:** CI has no JDK 11, 25 or 27 runner today. The measured JDK cells stay manual until one exists.

## Rollout

The steps map onto the delivery plan's packets. None changes syntax behaviour.

1. **Pinned table, qualification table, protected cache, staging and binary fetcher**, with no loading. Includes the
   network-policy adapter rules.
2. **Policy adapter for one line**, the bundled 4.x first, then 2.4 for Jenkins, qualified by the adversarial tests.
   This is the gate for any realm.
3. **Worker protocol, capability probe and a child JVM realm for one query** from pinned or explicit sources (M5.1,
   M5.2).
4. **Two incompatible compiler environments in one session** (M5.3). Realm limits, lifecycle and revocation (M5.4).
5. **In-process realms**, only for lines whose unloading is proven clean. Until then they are deferred.
6. **Managed download in connected mode.**
7. **On by default**, only for qualified pairs (M8.1), after the packaged egress-denied Linux matrix that network policy
   requires before a default cutover.
