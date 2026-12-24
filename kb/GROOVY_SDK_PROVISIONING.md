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
- **Manifest.** The complete, ordered list of compiler jars one realm may load. Each entry has a role (core, a module
  name, or a variant such as `-indy` or `groovy-all`), the release and the SHA-256.
- **Manifest digest.** The SHA-256 of the canonical encoding of the manifest: the ordered entries plus the identity of
  the policy adapter that runs with them. The adapter and the worker bootstrap always come from the gvy distribution
  itself, never from a workspace or a download.
- **Qualified manifest.** A manifest digest that passed the adversarial policy tests (see Running the compiler safely).
  gvy ships the list of qualified manifest digests.
- **Environment identity.** The target key, the manifest digest, the JDK identity and the classpath generation. Semantic
  facts belong to an environment identity. When any part changes, facts from the old identity are retired.
- **Realm.** A running compiler environment, either in-process or in a child JVM.
- **SDK-authority revision.** A number that increases whenever the user's SDK settings change: trust entries, their
  scope, JDKs, sources or repositories. It is used together with the execution authority generation.

## Principles

1. **Trust follows the digest, not the location.**
   - A jar whose SHA-256 is in the pinned table, or that the user trusted explicitly, may come from any source.
   - Any other jar is not loaded until the user trusts its exact digest at user scope.
2. **Only qualified manifests analyse code.**
   - Digest trust says the bytes are the ones the user meant. Qualification says the adapter keeps those exact bytes
     from running workspace code or reaching the network, as `AnalysisCompilerPolicy` requires of every analysis.
   - Automatic semantic analysis runs only on a qualified manifest. A trusted but unqualified manifest is reported and
     not used, whatever the workspace's trust state. Running one would need its own, separately authorised mode, and a
     revision of the analysis and network contracts first.
3. **Load only verified bytes, never a path that can change.**
   - Every jar, including one from an explicit path or from build evidence, is copied into a protected cache, hashed,
     and published by atomic rename.
   - The realm reads each jar into memory, hashes the in-memory bytes, and defines classes from those bytes. It never
     reopens a path after the hash.
   - A child JVM worker repeats the hash on the bytes it reads and refuses any mismatch.
4. **Authority comes from the user, never the workspace.**
   - Settings that choose where compilers come from, which repositories to use, which JDK to run, or which digests to
     trust are read like network policy:
     - **In editors:** the client sends only inspected user or organisation values, as a new member of the trust
       protocol's authority object. The implementation adds that member to `docs/lsp/trust-protocol.md`.
     - **Standalone tools:** they take an explicit absolute `--sdk-authority` file, the same way they take
       `--network-policy`.
   - Without `--trust-from-client` the server receives no authority object. These settings are then empty, and only
     pinned digests in qualified manifests load.
   - A workspace can say which _version_ it targets. It cannot add sources, repositories, JDKs or trusted digests.
5. **The pinned table is the authority on official bytes.**
   - A checksum file next to a jar proves only that the transfer worked, not where the bytes came from.
   - A managed download of a pinned release must match the table's SHA-256 exactly. A mismatch is never overridable.
6. **Fail closed.** When a guarantee in this document cannot be established, no realm starts. The target takes the
   bundled path with a notice that names the reason.

## Choosing the release

The exact release and variant are decided before any jar is chosen. gvy always reports both the requested and the actual
version ("Groovy 3.0 requested; using 3.0.25").

| Input                                                             | Exact release                                                                  |
| ----------------------------------------------------------------- | ------------------------------------------------------------------------------ |
| Build evidence (#2073, #3162)                                     | The release in the evidence                                                    |
| Per-target override in user settings                              | The release in the named manifest                                              |
| Jenkins target                                                    | The version in the Jenkins profile lock (today 2.4.21), variant `groovy-all`   |
| An exact `X.Y.Z` from `groovy.language.version` or a dependency   | That release, if it is pinned or has a trusted manifest; otherwise unsupported |
| Only `X.Y`                                                        | The newest pinned release of that line                                         |
| No version known                                                  | No realm; bundled path without a mismatch notice                               |
| A line gvy does not support (before 2.4, or newer than the table) | No realm; bundled path with a notice naming the line                           |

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

For each target, gvy looks for a manifest in this order:

| # | Candidate                                          | Considered when                                                                                    |
| - | -------------------------------------------------- | -------------------------------------------------------------------------------------------------- |
| 1 | Per-target override `groovy.sdk.targets[<target>]` | The user named a manifest for this target                                                          |
| 2 | Build evidence (#2073, #3162)                      | An import reported the compiler classpath (see Workspace trust for which imports count)            |
| 3 | Global `groovy.sdk.home`                           | No earlier candidate was accepted                                                                  |
| 4 | Cache                                              | A published manifest for the selected release and variant whose digests are pinned or user-trusted |
| 5 | Managed download                                   | Connected mode, approved origin, pinned release                                                    |

A candidate is **accepted** when:

- its manifest matches the selected release and variant;
- any digest constraint from the build evidence holds;
- every jar is verified and trusted: pinned, or user-trusted at user scope for that role, release and target.

A candidate that does not match the release, or fails verification, is reported in the status, and the next candidate is
tried.

Several trusted private builds can exist for the same release. Only a per-target override may select one, by its
manifest digest. The cache candidate selects official pinned bytes, or a private build only if it is the single trusted
manifest for that release and target. Otherwise gvy reports the ambiguity and moves to the next candidate.

**Terminal outcomes stop the search.** These never move on to another candidate:

- a managed download mismatch;
- a policy denial or downgrade;
- an authentication or proxy failure (see Repositories).

Moving on after one of these would hide a possible attack or bypass the user's chosen mirror.

When no candidate is accepted, or the search stops, the target takes the **bundled path**.

### Admission

An accepted manifest becomes a realm in two stages.

**1. Preflight.** Nothing starts until all of these pass:

- **Current authority:** both the execution generation and the SDK-authority revision are still current.
- **Digest trust:** recomputed from the verified bytes.
- **Qualification:** the manifest digest, recomputed from the verified inputs, is in the qualified list.
- **Permitted isolation:** a child JVM needs a child process to be allowed (see Workspace trust). In-process is allowed
  only for lines whose unloading is proven clean.
- **JDK provenance:** the server's JDK, or a JDK named in user authority settings.

**2. Activation.** The realm starts inside the permitted isolation and runs the capability probe there. The probe
records separately: JVM start, compiler initialisation, and a small analysis. The realm serves queries only if the probe
passes and the authority is still current.

If preflight or activation fails, the target takes the bundled path with a notice naming the failed condition. gvy never
tries a different manifest after an admission failure. The accepted manifest is the right compiler for the target, and
silently running another one would give wrong answers.

### The bundled path

The bundled path is not a candidate. It is gvy's existing in-process analysis with the bundled 4.0.33 and its current
protections. It reports the #2348 mismatch notice whenever the target's version differs.

If the bundled path cannot meet its own safety conditions for a target, semantic features for that target report
"unavailable" and syntax keeps working.

```mermaid
flowchart TD
  A[Target: exact release and variant chosen] --> B{Next candidate}
  B -- candidate --> V[Copy into protected cache,<br/>hash, match release, check trust]
  V -- accepted --> P{Preflight:<br/>authority, trust, qualification,<br/>isolation, JDK provenance}
  V -- no match, fails or unknown digest --> B
  V -- terminal: mismatch, policy denial,<br/>auth or proxy failure --> H
  B -- none left --> H[Bundled path + notice #2348]
  P -- passes --> R[Start realm in permitted isolation,<br/>run capability probe]
  P -- fails --> H
  R -- probe passes, authority current --> L[Serve queries from verified bytes]
  R -- probe fails --> H
```

**Text equivalent of the diagram.**

- Candidates are tried in order. Each is copied into the protected cache, hashed, matched against the selected release
  and checked for trust.
- A candidate that does not match, fails verification, or has an unknown digest is reported, and the next candidate is
  tried.
- A terminal failure (managed download mismatch, policy denial, authentication or proxy failure) ends the search.
- The first accepted manifest goes through preflight. Only if preflight passes does a realm start, in the permitted
  isolation, and run the capability probe.
- If the probe passes and authority is still current, the realm serves queries from the verified bytes.
- Every other outcome takes the bundled path, and the notice names the reason.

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

The pinned table ships with gvy. For each supported release it lists the SHA-256 of every artifact a manifest may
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

| Case                                                                              | Outcome                                              |
| --------------------------------------------------------------------------------- | ---------------------------------------------------- |
| Managed download of a pinned release, digest matches                              | Accepted as official                                 |
| Managed download of a pinned release, digest differs                              | Terminal; never overridable; notice names the origin |
| Explicit path or build evidence, pinned release, digest differs (a private build) | Unknown digest; needs a user trust entry             |
| Release not in the table (newer or private)                                       | Unknown digest; needs a user trust entry             |

A **trust entry** (`groovy.sdk.trustedDigests`) is user-scoped. It names:

- the exact SHA-256;
- the role, release and variant it may serve;
- optionally, the target keys it applies to. Without target keys it applies to every target.

Trusting bytes does not qualify them. A private build serves analysis only once its manifest digest is in the qualified
list, which needs a gvy release or a locally run qualification (rollout step 2). Until then the status reports it as
trusted but unqualified.

Removing or changing a trust entry raises the SDK-authority revision (see Workspace trust).

Cache entries are keyed by digest. A private build is therefore never served under an official release name to a target
that did not trust it.

### Signature check before asking for trust

Before gvy asks the user to trust an unknown digest, it checks the artifact's detached `.asc` signature. It checks
against a copy of the Apache Groovy `KEYS` file that ships with gvy; fetching `KEYS` at run time would need another
approved origin.

| Signature state   | Meaning                                                        | Trust prompt offered                              |
| ----------------- | -------------------------------------------------------------- | ------------------------------------------------- |
| Verified          | Signed by an Apache Groovy release key                         | Yes                                               |
| Missing           | Offline import with no `.asc` supplied, or no `.asc` published | Yes, with a warning                               |
| Invalid           | Signature present and wrong                                    | **No.** Refused                                   |
| Refused by policy | The `.asc` request was denied by network policy                | **No.** The acquisition ends with the policy code |

- Fetching a `.asc` is a network request under the same policy and the same terminal-denial rule as the jar.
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

- **Registration:** every acquisition registers with the current policy before any request. Transfer, hashing and lock
  waits happen outside the registration's publish action. Publishing staged bytes, a signature result or a trust prompt
  goes through that registration's short synchronous publish action. A download that finishes after the policy was
  replaced is never published.
- **Redirects:** each hop is authorised before its request. HTTPS never downgrades to HTTP.
- **Credentials** are bound to a pair: a user-configured repository and its exact origin. They are never attached
  because a workspace file uses the same repository id or path. Proxy credentials are separate and bound to the proxy.

### Coordinates

| Groovy          | Coordinates                                                                       |
| --------------- | --------------------------------------------------------------------------------- |
| 2.x and 3.x     | `org.codehaus.groovy:groovy:<version>`                                            |
| 4.0 and later   | `org.apache.groovy:groovy:<version>`                                              |
| Jenkins targets | `org.codehaus.groovy:groovy-all:<version>`, version from the Jenkins profile lock |

Jenkins bundles `groovy-all`, so Jenkins targets use it (`kb/JENKINS_ORACLE_TOOLING.md`).

### Repositories

Repositories come **only** from user or organisation configuration:

- the user and global Maven `settings.xml`. Never a workspace `.mvn/` file, and never a `-s` argument. Supported:
  - mirrors with `mirrorOf`;
  - servers with plain credentials;
  - proxies;
  - encrypted credentials, but only when the master password file is readable at user scope. Otherwise acquisition from
    that repository is refused, with a notice;
- the inspected `groovy.sdk.repositories` user setting. A CDN or URL template is allowed there
  (`https://cdn.example/groovy/{version}/groovy-{version}.jar`). A template has no checksum file, so only pinned
  releases can come from it;
- Maven Central, if the user's configuration lists it or no repository is configured.

gvy first applies mirror rules: a mirror _replaces_ the repositories it matches. The result is the effective repository
list, which is then tried in order.

| Outcome for a repository                                                                            | Next step                                                 |
| --------------------------------------------------------------------------------------------------- | --------------------------------------------------------- |
| Artifact not found (404)                                                                            | Try the next repository                                   |
| Transient failure (timeout, 5xx) after bounded retries                                              | Try the next repository                                   |
| Origin not approved by policy                                                                       | **Stop.** Report the policy code; try no other repository |
| Invalid URL, stale policy, or HTTPS-to-HTTP redirect                                                | **Stop.** Report the policy code                          |
| Authentication failure (401, 403) or proxy challenge that cannot be met                             | **Stop.** Report it with credentials and URLs redacted    |
| Required credential or proxy setting cannot be honoured (for example an unreadable master password) | **Stop** before any request                               |
| Checksum or table mismatch                                                                          | **Stop.** Report it as a possible attack                  |

Stopping matters. Falling through to Maven Central would send the coordinate outside the company network and bypass the
mirror the user chose.

### When downloads happen

- **Cache-only mode (the default):** never. The notice names the release and the command that would fetch it.
- **Connected mode:**
  - Pinned releases download automatically when a target needs them.
  - Other releases download only through an explicit command, because `groovy.language.version` can be set by the
    workspace. Their bytes wait in staging until the user trusts their digest.

URLs in `provenance.json`, notices and logs never include credentials or query strings.

### Air-gapped machines

- `gls sdk import <jar>... [--asc <file>]` copies local jars into staging, checks them against the pinned table, and
  writes a proposed manifest next to them. It makes no network request.
- Trust in unknown digests is recorded in the user's `--sdk-authority` file (editors write the same entries to user
  settings). The file is user-controlled; cache provenance never grants trust.
- `gls check --sdk-authority <file>` consumes approved digests and target scopes from that file. Removing an entry
  revokes it at the next run.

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

Each supported line therefore needs a realm-side **policy adapter**, compiled against that line and shipped in the gvy
distribution. A manifest becomes **qualified** only after these adversarial tests pass on its exact bytes with that
adapter:

- `@ASTTest`;
- a `META-INF/services` global transform in a dependency jar;
- a local transform from a dependency;
- `@Grab` (no network access);
- an annotation collector with a processor.

The qualified list ships with gvy next to the pinned table.

### Closed environments

A realm loads exactly the jars in its manifest, from the verified in-memory bytes, through a dedicated closed loader.

- **No classpath expansion.** `Class-Path` manifest entries, installation `lib/` discovery and service-file additions
  outside the manifest are ignored.
- **One release.** Modules from different releases, duplicate classes across jars, or extra jars are refused.
- **No project bytecode.** Project classes are never loaded into the compiler's class loader. They are read as data
  through the class-file metadata path (`AnalysisClassNodeResolver` today; the semantic port in #2886).
- **Permitted origins.** A class or resource may come only from:
  - a manifest entry;
  - the JDK platform and bootstrap loaders;
  - the gvy adapter and worker bootstrap.

  A test asserts the origin of everything a realm loads. `RuntimeGroovySdk` is a precedent only for verifying bundled
  core classes against an index. It does not close a whole environment, and `SdkFallbackGroovyClassLoader` looks up
  project classes first, so the realm needs its own loader.

### Isolation

Neither isolation choice is a security sandbox (M5.2, M5.4). They contain mistakes and version conflicts, not malicious
code. That is why digest trust, qualification and closed environments come first.

- **In-process realm:** the closed loader, whose parent is the platform loader.
  - Allowed only where unloading is proven clean. Groovy 2.x metaclass and `ClassValue` state is known to leak.
  - Until that proof exists for 2.x, Jenkins 2.4 targets in a workspace with execution denied take the bundled path,
    because a child JVM cannot start there either.
- **Child JVM:** speaks the data-only worker protocol (M5.1). No `ClassNode` crosses a realm boundary.
  - The worker bootstrap must load on the oldest worker JDK (M5.1).
  - Sharing one process between manifests requires the reset proof in M5.3. Otherwise there is one process per
    environment identity, bounded by the realm budget (M5.4).

### Workspace trust

The execution authority from the trust protocol decides whether a child JVM may start.

| Execution authority                       | Child JVM realms                                                                 | In-process realms                                     | Build evidence                 |
| ----------------------------------------- | -------------------------------------------------------------------------------- | ----------------------------------------------------- | ------------------------------ |
| `GRANTED`                                 | Allowed                                                                          | Allowed where proven clean                            | Counts                         |
| `DENIED`                                  | **Not allowed:** the protocol allows no process start                            | Allowed where proven clean, with no project classpath | Not available (no import runs) |
| `UNCONFIGURED` (no `--trust-from-client`) | Allowed, matching today's automatic build import, which already starts processes | Allowed where proven clean                            | Counts                         |

In every row, only qualified manifests run, and build evidence never adds repositories.

**Revocation and setting changes.** Every preflight, dispatch, published result and reused result carries the execution
generation and the SDK-authority revision it was made under.

- **When either changes:**
  - gvy stops dispatching to affected realms, and cancels or stops their child JVMs;
  - it discards replies and results from the old values, and retires the client-visible facts they produced;
  - on revocation of execution, it also drops imported build evidence.
- **After execution is revoked,** only in-process realms without a project classpath stay available. Syntax keeps
  working, and `WORKSPACE_NOT_TRUSTED` is reported as today.
- **A later grant or setting change** starts a new generation or revision, and targets resolve again.

The implementation updates `docs/lsp/trust-protocol.md` with the SDK authority member, the in-process exception and
these rules.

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

So the table only documents results; the capability probe during activation decides.

- **JDK choice.** A realm that cannot run on the server's JDK uses a child JVM on a JDK named in user authority settings
  (`groovy.sdk.targets[...].javaHome`). With none configured, or if the probe fails, the target takes the bundled path
  and the notice says why.
- **No workspace discovery.** JDK discovery never reads workspace files. The deprecated `groovy.java.home` is the server
  and build JDK, not a compiler JDK.

## Cache

```text
<GroovyLspHome cache>/groovy-sdks/v1/sha256/<digest>/<artifact>.jar
<GroovyLspHome cache>/groovy-sdks/v1/sha256/<digest>/provenance.json
<GroovyLspHome cache>/groovy-sdks/v1/manifests/<manifest-digest>.json
<GroovyLspHome cache>/groovy-sdks/v1/staging/<random>/          (non-executable, unknown bytes awaiting trust)
<GroovyLspHome cache>/groovy-sdks/v1/index/<group>/<artifact>/<version>  -> digests
```

The index is for display only. The expected digests always come from the pinned table, the build evidence, or a user
trust entry.

- **Protected tree.** Every directory from the absolute user home down to each artifact is checked before use:
  - it is owned by the user and not writable by other accounts;
  - it is not a symbolic link or, on Windows, a reparse point.

  `GroovyLspHome.ensureTrustedFor` and `TrustedDirectory` check one directory each today, so the check is extended to
  the whole chain. Where it cannot be established, no realm starts. This includes Windows when the ACL cannot be read.
- **Atomic publish.** Copy into staging, hash, then rename into `sha256/<digest>/` through the registration's publish
  action. A jar that fails verification is never published.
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
- "Groovy 4.0.33-company trusted but not qualified; using bundled 4.0.33"

**Commands:**

| Command                     | Effect                                                           |
| --------------------------- | ---------------------------------------------------------------- |
| `gvy: Download Groovy SDK…` | Downloads a release, following network policy                    |
| `gvy: Use Groovy SDK at…`   | Writes the user-scope setting                                    |
| `gvy: Show Groovy SDKs`     | Lists cached SDKs, where each came from, trust and qualification |

**CLI:**

- `gls sdk list | fetch <version> | import <jar>... [--asc <file>] | verify | gc`.
- `fetch` requires the explicit `--network-policy` file.
- `gls check --groovy-sdk <path> --sdk-authority <file>` covers CI.

**Settings** (user or organisation authority only): `groovy.sdk.home`, `groovy.sdk.targets`, `groovy.sdk.repositories`,
`groovy.sdk.trustedDigests`.

- The client ignores workspace values for these and says so.
- `groovy.language.version` stays a workspace setting. It chooses a version, never a source.

## Failure modes

| Failure                                                                | Behaviour                                                                                                            |
| ---------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------- |
| Configured path missing or not a Groovy installation                   | Notice naming the setting; next candidate                                                                            |
| Manifest does not match the selected release or variant                | Notice; next candidate                                                                                               |
| Digest not pinned and not trusted                                      | Bytes kept in staging; notice with the signature state and, if allowed, a trust action at user scope; next candidate |
| Invalid signature                                                      | Refused; no trust action; next candidate                                                                             |
| Trusted but unqualified manifest                                       | Not used; notice; next candidate                                                                                     |
| Ambiguous private builds for one release                               | Notice asking for a per-target override; next candidate                                                              |
| Managed download mismatch                                              | **Terminal.** Not published; notice names the origin; bundled path                                                   |
| Policy denial, invalid URL, downgrade, authentication or proxy failure | **Terminal.** Policy or redacted error code; bundled path                                                            |
| Cache entry changed on disk                                            | Quarantined; target resolves again                                                                                   |
| Unsafe cache directory                                                 | No realm; bundled path with notice                                                                                   |
| Preflight or activation fails                                          | Bundled path; notice names the failed condition                                                                      |
| Realm crash or timeout                                                 | Semantic features for that target report "compiler unavailable"; syntax keeps working; restart with backoff          |
| Authority or SDK setting changed                                       | Affected realms retired; late replies dropped; targets resolve again                                                 |

## Testing

- **Resolution, preflight and activation** (pure where possible): candidate order, release and variant matching,
  terminal outcomes, preflight before any process start, setting scope, the three execution states, and revocation.
- **Decision table:** identical coordinates with official and private bytes across two roots. It covers trust granted,
  scoped and revoked, two trusted private builds for one release, a cache hit, and a managed download mismatch. All must
  match this document's tables.
- **Verification:** a tampered jar, a table mismatch, an unknown digest, each signature state, and replacement of the
  file after the hash (before the first and before a later class read). No substituted class may run.
- **Cache tree:** unsafe intermediate directories, symbolic links, Windows junctions and permissive ACLs. No realm may
  start.
- **Closed environments:** an extra installation jar, a `Class-Path` entry, duplicate classes, mixed-release modules, a
  reordered manifest with the same jars, and a project-supplied `GroovyObject`. Every loaded class must come from a
  permitted origin, and a reordered manifest must have a different manifest digest.
- **Downloads:** the existing loopback HTTP fixtures (`VerifiedSourceArtifactResolverTest`,
  `SourceHttpCancellationTest`) cover:
  - a denied mirror with approved Central, which must make no follow-up request;
  - a mirror covering every repository;
  - an HTTPS-to-HTTP redirect;
  - a 401 and a proxy challenge;
  - credentials offered to a workspace-declared repository id, which must not be attached;
  - a policy replacement before, during and after a transfer, including a signature fetch;
  - a download that finishes just before the policy is replaced and publishes after.

  CI has no network for these.
- **Policy adapters:** the adversarial set, per qualified manifest. A trusted but unqualified manifest must never start
  a realm.
- **Oracle smoke tests:** for every pinned release, a realm parses the corpus to the oracle's verdicts. They run outside
  `./gradlew test`, using jars the oracle already cached. They cover only core jars until the lock is extended in
  rollout step 1.
- **Known gap:** CI has no JDK 11, 25 or 27 runner today. The measured JDK cells stay manual until one exists.

## Rollout

The steps map onto the delivery plan's packets. None changes syntax behaviour.

1. **Pinned table, qualified list, protected cache, staging and binary fetcher**, with no loading. Includes the
   network-policy adapter rules and the `--sdk-authority` file format.
2. **Policy adapter for one line**, the bundled 4.x first, then 2.4 for Jenkins, qualified by the adversarial tests.
   This is the gate for any realm.
3. **Worker protocol, preflight, capability probe and a child JVM realm for one query** from pinned or explicit sources
   (M5.1, M5.2). This step includes the authority generation, the SDK-authority revision and the retirement rules. No
   executable realm ships without them.
4. **Two incompatible compiler environments in one session** (M5.3). Realm limits and lifecycle (M5.4).
5. **In-process realms**, only for lines whose unloading is proven clean. Until then they are deferred.
6. **Managed download in connected mode.**
7. **On by default**, only for qualified manifests (M8.1), after the packaged egress-denied Linux matrix that network
   policy requires before a default cutover.
