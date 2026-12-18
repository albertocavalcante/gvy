<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# Jenkins Pipeline CPS and sandbox checks

Jenkins controllers reject or break code that gvy accepts, and accept code that gvy rejects. A Jenkinsfile can parse
cleanly in the editor and still fail on the controller with a compile error, a silently wrong value, a
`NotSerializableException` or a `RejectedAccessException` that needs an administrator. Those failures are visible only
after a build starts.

This note records a **reviewed design** for catching them while the user edits, plus the PR-by-PR plan to build it.

Status: **design v3.2, 2026-12-16. Proposed behavior only; nothing in this note is implemented.** The facts it relies on
are in the [invariant catalog](JENKINS_PIPELINE_INVARIANTS.md). The design went through four rounds of independent
adversarial review and a cross-provider review ([review history](#review-history)).

> [!IMPORTANT]
>
> **Evidence honesty.** Executed results cited here come from maintainer probes that are **not yet in this repository**.
> They become reproducible when planned PRs **O1a/O1b** (oracle tooling and the Groovy 2.4.21 compile oracle) and **O2**
> (`groovy-cps` differential oracle) land. Read each `[exec-*]` tag as "executed by maintainer probes (reproducible
> harness planned in O1a/O1b/O2)". The sandbox and trust explainer is source reading and inference, **except** the
> `finalize` override and NON_CPS multiple-assignment compile results, which were executed by maintainer probes. No
> real-controller run (lane 2) has happened. The tags are defined once, in the
> [catalog's tag table](JENKINS_PIPELINE_INVARIANTS.md#how-to-read-an-invariant) (`[exec-L0]`, `[exec-L1]`,
> `[exec-rev]`, `[src]`, `[known]`, `[probe]`, `[inferred]`, **L2 pending**). This note also uses `[exec]` for any of
> the `[exec-*]` tags and `[doc]` for upstream documentation.

## Contents

- [Problem and outcome](#problem-and-outcome)
- [Ground truth: oracle lanes](#ground-truth-oracle-lanes)
- [Core model](#core-model): profiles, roles and trust, regions and provenance, confidence
- [Architecture in gvy](#architecture-in-gvy)
- [Rule catalog](#rule-catalog)
- [Test strategy](#test-strategy)
- [Sandbox and trust explainer](#sandbox-and-trust-explainer)
- [Configuration, debt and open questions](#configuration-debt-and-open-questions)
- [PR-by-PR delivery plan](#pr-by-pr-delivery-plan)
- [Review history](#review-history)

## Problem and outcome

**Problem.** Jenkins runs Pipeline Groovy under four constraints that ordinary Groovy tooling ignores:

- the Groovy 2.4.21 grammar and GDK;
- the CPS rewrite;
- serialization at blocking steps;
- a script-security sandbox that applies to some files and not others.

Code that works in plain Groovy then fails on the controller in one of these ways (executed by maintainer probes):

| Failure                    | Example                                                                                                                                        |
| -------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------- |
| compile error              | a lambda, `===`, a `synchronized` block in CPS code                                                                                            |
| raw internal exception     | a `switch` with a closure `case` throws a raw `CpsCallableInvocation`                                                                          |
| **silent wrong value**     | `xs.sort { a, b -> a <=> b }` returns `-1`; `"x${obj}y"` with a CPS `toString` returns `T!`; `[[1,2]].each { a, b -> }` binds the wrong values |
| `NotSerializableException` | a `Matcher` still in scope at a blocking step                                                                                                  |
| `RejectedAccessException`  | `currentBuild.rawBuild` in a sandboxed Jenkinsfile; fixing it needs an administrator                                                           |

**gvy today** (statically read at `origin/main` `aa9bcae99`):

- Jenkinsfiles are parsed with Groovy 4.0.33, which accepts at least 20 constructs that Jenkins rejects (L1/L1a in the
  catalog, seeded from the release notes) and rejects 1 that Jenkins accepts (L2).
- Completion offers GDK methods that are missing in 2.4.21.
- CPS checks come only from CodeNarc: 3 of 7 rules are silent on Jenkinsfiles, and all 7 are silent under `vars/`
  ([#2257]).
- `DefaultCpsAnalyzer` is test-only and largely inverted.
- There is no trust model.

**Outcome.** gvy reports these failures while the user is editing. Each finding carries:

- its invariant ID;
- the **context** that triggers it (for example "sandboxed Jenkinsfile", "if loaded untrusted");
- its confidence;
- a fix that is valid **in that context**.

Error severity is reserved for executed, decidable, exact cases.

**Non-goals:** running pipelines inside gvy; connecting to the user's controller (excluded by the
[Jenkins delivery plan](JENKINS_DECLARATIVE_DELIVERY_PLAN.md)); proving the absence of runtime failures.

This design is the CPS, sandbox and language-gate part of the delivery plan's
[item 22](JENKINS_DECLARATIVE_DELIVERY_PLAN.md) (target-language compatibility).

## Ground truth: oracle lanes

A rule is only as good as the evidence that backs it, so the design starts from oracles: executable references that say
what Jenkins actually does.

```mermaid
flowchart LR
  C["corpus case + case.toml<br/>outcome per context"] --> L0["L0: Groovy 2.4.21<br/>full compile + GDK"]
  C --> L1["L1: groovy-cps library<br/>1a base, 1b +IteratorHack, 1c +sandbox compile"]
  C --> L2["L2: real controller<br/>trust matrix, durability, restart, log text"]
  L0 & L1 & L2 --> O[("oracle.json<br/>per profile and context")]
  C --> G["L3: gvy analyzer"]
  O & G --> CMP{"compare:<br/>mismatch or exception first,<br/>value second"}
```

Text equivalent: every corpus case goes to the oracle lanes (L0, L1, L2) and to gvy's analyzer (L3). The oracle outputs
are stored per profile and context, and a comparison step checks the analyzer against them, looking at mismatch
callbacks and exceptions before values.

| Lane | Proves                                                                                                                 | Limits                                                                  | Status                                                                                           |
| ---- | ---------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------ |
| L0   | grammar and GDK surface, at the **phase the product claims**; a full compile catches `===`                             | no CPS                                                                  | runs (maintainer-local; harness in O1a/O1b)                                                      |
| L1a  | CPS transform, dispatch, mismatch, Java-serialization round trip                                                       | no plugin layer, no steps, no sandbox coverage                          | runs, with a self-check gate on the C6 controls (O2)                                             |
| L1b  | L1a plus the `IteratorHack` category built from the **lock-version** sources                                           | not `RiverWriter`, no pickles                                           | demonstrated by reviewers; to land in O3                                                         |
| L1c  | L1a plus the `SandboxCpsTransformer` compile (S5 compile errors)                                                       | no runtime whitelist                                                    | to land in O4                                                                                    |
| L2   | everything plugin-side: sandbox decisions, trust matrix, step synchrony, durability, `IteratorHack`, log line, restart | minutes per batch; needs `matrix-auth`, users and library configuration | exists as a single-admin, sandbox-only harness in a maintainer-local setup; trust matrix not run |

**Oracle rules**

1. A lane counts only after its self-checks pass. A first L1 run that lacked categories produced convincing false
   failures.
2. Outcomes are recorded **per trust context**. Example: C5 `grep` is a silent wrong value in TRUSTED code but a
   rejection in SANDBOXED code.
3. Error rules on invariants marked "L2 pending" require L2 agreement.
4. **Values are first-class.** They use coincidence-proof assertions. Mismatch callbacks confirm a failure when present,
   but composed closures and C10 are silently wrong with **no** callback. A missing callback never proves safety.
5. Source citations are re-pinned to the sources of the exact artifact versions in each profile.
6. **Plain-also-fails** cases are classified as "not a CPS divergence" and never back a CPS rule.
7. **Sandbox sensitivity** is declared per invariant:
   - **INSENSITIVE**: compile-time errors raised identically by `SandboxCpsTransformer` (a `CpsTransformer` subclass),
     and calls whose callees are all own-source declarations (allowed by the loader rule). Proven by L1c compile parity
     plus `[src]`.
   - **SENSITIVE**: anything that calls JDK, GDK or Jenkins members.

   SCM Jenkinsfiles are always SANDBOXED. An Error there needs INSENSITIVE plus L1/L1c, or SENSITIVE plus L2. The
   existing sandbox-only harness suffices for SANDBOXED Jenkinsfiles; no `matrix-auth` is needed for that.

## Core model

### Target profiles

Profiles follow the [delivery plan](JENKINS_DECLARATIVE_DELIVERY_PLAN.md), not new names: **Current** (Jenkins 2.580.2)
and **Legacy** (2.479.3). Each profile pins the following, with provenance:

| Pinned item             | Purpose                                                 |
| ----------------------- | ------------------------------------------------------- |
| Groovy 2.4.21           | grammar and GDK                                         |
| target JDK              | sandbox resolution (for example `CharSequence.isEmpty`) |
| workflow-cps version    | translated overloads, transformer limits                |
| script-security version | whitelist, blacklist, permanent list                    |
| plugin data             | imported via delivery-plan item 13                      |

The lane-2 harness currently runs Jenkins 2.580.1; moving it to the plan's versions is part of the oracle work.

**Data products.** All are generated from pinned artifacts and checked by a CI drift job:

| Product                      | Source                                                                        | Notes                                                                                                        |
| ---------------------------- | ----------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------ |
| `gdk-2.4.21.json`            | reflect the DGM and extension-module classes in `groovy-all-2.4.21.jar`       | keyed by receiver and parameter types                                                                        |
| `cps-translated-<wcps>.json` | reflect `Cps*GroovyMethods` in the `groovy-cps` jar                           | equals the library's `translatable.txt` for public overloads (executed reflection diff); 179 methods in 4395 |
| `sandbox-<ss>.json`          | script-security resources                                                     | plus a hand model of `CpsWhitelist` (about 10 lines)                                                         |
| `whitelisted-<profile>.json` | bytecode scan of plugin jars at **build time**, for the shipped profiles only | user manifests via item 13; missing data yields "reduced" labels, never rejections                           |

### Roles and trust: what gvy can know

**Roles** are detected from layout and references, not only from globs:

- **Jenkinsfile:** existing patterns.
- **Library root.** One of these holds:
  - (a) a directory with `vars/`;
  - (b) a library configured in `jenkins.sharedLibraries`;
  - (c) a `src/<package>/…` tree **without** the Gradle/Maven `src/main` / `src/test` layout.

  Never "any `src/`". Inside a root, `vars/**` and `src/<package>/**` get CPS rules and `resources/**` is data.
  **JenkinsPipelineUnit test trees** (`test/`, `src/test/`) are excluded: they are plain Groovy run on Groovy 2.5–4.
- **Loaded script:** a `load 'literal.groovy'` target referenced from a Jenkins-role file, or listed in configuration.
- **Other `.groovy` files:** plain rules only.

**Trust facts** come in three kinds, never mixed:

| Kind                | Examples                                                                                                                                                                                                   | Effect                                                                                                                                                                  |
| ------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Decided from source | SCM or multibranch Jenkinsfile is SANDBOXED; `library(identifier: …, retriever: …)` makes that library UNTRUSTED; `@Grab` reachable in SANDBOXED code is a compile error                                   | normal severity                                                                                                                                                         |
| Configured intent   | `jenkins.sharedLibraries[].trust` (`trusted`/`untrusted`/`both`, added to the **existing** key); inline-unsandboxed job list; imported approved signatures (read-only from `scriptApproval.xml` or pasted) | normal severity; the message says "assuming … (configured)"                                                                                                             |
| Unknown             | a library opened alone, with no configuration                                                                                                                                                              | **one** per-library notice ("configure trust to enable sandbox checks"), attached to the library's entry file and shown in a proposed `gls doctor` check; sites at Hint |

**Reporting.** Analyse under every reachable context and name the failing one. Severity follows **how certain
reachability is** (decided, then configured, then unknown), not the most restrictive context alone. Sandbox findings are
suppressed for imported approved signatures. The import must:

- parse `scriptApproval.xml` with DTDs and external entities disabled, because it is workspace-controlled input;
- record its source per controller;
- name that source in each suppressed finding's related information.

**Cross-boundary semantics** (`[src]`/`[inferred]`; details in the [explainer](#cross-boundary-calls)):

- Calls to **declarations in script or library source** are allowed. Inherited JDK members are not.
- Closures keep definition-site trust.
- Returned objects are checked by runtime class; that needs cross-file types and is otherwise "reduced".
- `load`/`evaluate` use the build's trust.
- A trusted library's `library`-step handle is checked anyway.

### Regions, closure provenance, call-site resolution

**Regions** come from the AST (C3):

- `CPS`
- `NON_CPS(kind)`, where kind is NonCpsMethod, Constructor, FieldInit, ObjectInit or Synthetic
- `JAVA_CALLBACK`: any CPS method overriding or implementing a method declared by a **binary** type (C4a), plus the
  closure positions in C4b, C5 and C7

Skip `@groovy.transform.Generated` and synthetic methods.

**Closure provenance** is a value-flow fact, not a type:

| Provenance                                                      | Treatment                                                                                             |
| --------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------- |
| literal in a CPS region                                         | positive candidate                                                                                    |
| literal in a NON_CPS region                                     | plain closure: no C5 finding                                                                          |
| local holding a CPS literal; field **assigned in CPS code**     | positive (INFERRED)                                                                                   |
| field initialized in a field initializer (`@Field def c = {…}`) | plain: no C5 finding                                                                                  |
| nested literal                                                  | inherits the outermost defining region                                                                |
| composed or wrapped (`f >> g`, `<<`, `rcurry`, `ncurry`)        | positive, even into translated methods (silent, no callback); `curry` is safe                         |
| `this.&m` where `m` is CPS                                      | positive                                                                                              |
| `this.&m` where `m` is `@NonCPS`                                | safe                                                                                                  |
| a literal **created inside** a `@NonCPS` method and returned    | plain: no C5 finding                                                                                  |
| a `@NonCPS` method returning a closure it received              | keeps the received provenance                                                                         |
| parameter of type Closure                                       | UNKNOWN. In a NON_CPS region, invoking or forwarding it to a non-translated callee is the C5n finding |

Provenance decides only C5: whether **passing** the closure to a callee that runs it outside CPS breaks. It never clears
the closure's **body**. A plain closure's body is a NON_CPS region, so a CPS call inside it is still C4 when the closure
runs: `@NonCPS def make() { return { -> cps() } }` is plain for C5 and a C4 positive for the `cps()` call. This is
`[inferred]` from C3 and C4; no lane has executed it yet; O5 ([#2726]) adds it as a case.

**Call-site resolution is not owned by the Jenkins layer.**

> [!IMPORTANT]
>
> The Jenkins checks must **not** ship a private resolver. Method resolution is being consolidated into one
> implementation by the foundation epic ([#2385]): receiver resolution ([#2406]) and the member model ([#2405]). Jenkins
> contributes a **Groovy 2.4 dispatch profile** to that single resolution, and design PR **D3** decides how. Everything
> below is a **requirement on that consumer**, not a new resolver.

The profile supplies these facts:

- candidate sources that Jenkins adds: Cps category methods, DGM 2.4.21 and the **profile's target JDK** members, each
  with provenance;
- per-overload facts: whether a candidate is translated by `groovy-cps`, its arity condition, and the closure
  composition conditions (C6 (a)-(d)).

The semantic requirements on the consumer:

- **Candidate sets, not a precedence chain.** Groovy merges candidates and picks the most specific. Example: JDK
  `List.sort(Comparator)` beats DGM `sort(…, Comparator)` and returns `null`. A category method replaces DGM only on an
  identical signature. **Names are never enough.**
  - **All translated** (and C6 (b)–(d) hold): safe.
  - **None translated**: positive.
  - **Mixed, or argument types UNKNOWN**: Hint.
- **Open world for UNKNOWN receivers** (hole H1): an unknown declarer is a candidate, so such receivers give Hint at
  most.
- **Distance metric only for all-EXACT argument tuples.** Most Jenkinsfile arguments are `def`, so the metric is rarely
  needed. Its fidelity to Groovy 2.4 is validated by an L0 conformance suite: a generated (receiver, arguments) table
  whose expected answer is the `Method` that 2.4.21 actually selects, captured reflectively.
- **Virtual dispatch for C4** uses the own-source **override set** of the receiver's static type:
  - every override `@NonCPS`: safe;
  - every override CPS: positive;
  - mixed, or the type is non-final and open to unseen subclasses: Warning, never Error.

  It also covers `super.` calls. `static {}` blocks are excluded; static field initializers are not.
- **Questions the resolved candidates must answer:**
  - C6/C5: is the selected overload translated? (`Map.max {}` is not.)
  - C10: does a multi-parameter closure receive single List or array elements?
  - C4: is the selected callee CPS-transformed? This covers property-to-getter, overloads choosing `@NonCPS`, user
    methods shadowing DGM names, and statics.
- **Closure provenance** (above) stays a Jenkins-side value-flow fact that feeds those questions.

### Type and value facts

Confidence ladder:

| Confidence | Sources                                                                                                                                                                     | Max severity        |
| ---------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------- |
| EXACT      | literals, `new T()`, `=~`, declared non-`def` types (EXACT for the **static** type; the override set is INFERRED unless the type is final), step return types from metadata | Error (if executed) |
| INFERRED   | single assignment to a `def` local, same-file declared returns, closure provenance                                                                                          | Warning             |
| UNKNOWN    | parameters, unknown calls, properties, dynamic `library` handles                                                                                                            | Hint or silent      |

**Serialization (phase 3)** uses a taint model rather than variable types:

- Sources: `=~`, `JsonSlurper.parse*`, `XmlSlurper`, `stream()`, `iterator()` on non-shimmed types, `for (e in map)`
  entries (P2).
- Propagation: assignment, collection insertion, nested access, capture, `@Field`, binding.
- Check: any tainted value reachable at a **blocking** step (step execution-kind metadata; durability and
  `disableResume` as context). Blocking includes calls into CPS methods or closures that may block (interprocedural
  summary).

## Architecture in gvy

```mermaid
flowchart TB
  subgraph jenkins [":jenkins (existing project)"]
    subgraph core ["package jenkins.analysis: pure, import-banned; inputs are ASTs and data loaded by the IO packages"]
      RT[RoleTrustResolver] --> RULES
      RG["RegionClassifier + ClosureProvenance"] --> RULES
      DS["Groovy 2.4 dispatch profile<br/>Cps categories, DGM 2.4.21, target-JDK members,<br/>translated/arity/composition facts"]
      VF["Value/taint facts"] --> RULES
      SG["SandboxSignatureModel<br/>most-general-declaration port"] --> RULES
      LG["LanguageLevelPatterns<br/>Groovy 4 AST/token"] --> RULES["Jenkins rules produce findings<br/>id, invariant, context, confidence, fix, oracle cases"]
    end
    subgraph io ["IO packages: loaders, update centre, extraction"]
      PD[profile + data loaders]
    end
  end
  RES[":semantics:core (from phase 1b)<br/>single receiver resolution #2406<br/>+ member model #2405"]
  DS -->|phase 1b| RES -->|phase 1b| RULES
  subgraph gls
    JC["builds JenkinsAnalysisContext (type in the core)<br/>AST + achieved phase + stub flags + content hash<br/>+ role + trust set + profile + workspace index"]
    JC --> PROV[one JenkinsDiagnosticsProvider]
  end
  PD --> core
  JC --> core
  core --> PROV
```

Text equivalent: the IO packages of the existing `:jenkins` project load profile data and feed it to the pure
`jenkins.analysis` package in the same project. Method resolution is not part of the core. From phase 1b, the core's
Groovy 2.4 dispatch profile feeds the single receiver resolution (#2406) and member model (#2405) in `:semantics:core`,
which the core then depends on, and the rules consume their result. The language server builds one
`JenkinsAnalysisContext` per document, passes it to the core, and one `JenkinsDiagnosticsProvider` publishes the
findings.

> [!NOTE]
>
> D2 decided the home: the package `com.github.albertocavalcante.gvy.jenkins.analysis` inside `:jenkins`. A
> package-scoped detekt import ban keeps it pure. It moves to its own project when the first production consumer outside
> `:gls` must not reach `:jenkins`. See [the decision](JENKINS_ANALYSIS_CORE_HOME.md).

- **Pure package in `:jenkins`.** The `:jenkins` project carries Ktor, update-centre and download code. The analysis
  core therefore lives in its own package there, and an import ban keeps that code out of it. The core declares the
  `JenkinsAnalysisContext` type, and gls builds it per document. The core is used by the LSP provider and by
  `gls jenkins validate`, and later by MCP. A consumer outside `:gls` that must not reach `:jenkins` triggers the split
  into its own project.
- **`JenkinsAnalysisContext`.** The current `RuleContext.getAst(): Any?` cannot say whether the AST is a CONVERSION
  fallback or stub-based, which content hash it belongs to, or the file's role and trust, so the new context carries
  them. Rules degrade explicitly:
  - fallback AST: syntax-level rules only;
  - stubbed classes: no EXACT facts about them;
  - content-hash mismatch: drop findings.
- **Jenkins default imports.** Add `com.cloudbees.groovy.cps.*`, `hudson.model.*` and `jenkins.model.*` to the Jenkins
  compile configuration, mirroring `CpsGroovyShellFactory.java:102-105`. That way `@NonCPS` and class literals resolve
  the way Jenkins resolves them.
- **Language gate.**
  - **No runtime Groovy 2.4 parser.** L1 constructs are detected from Groovy 4 AST nodes. try-with-resources, `.5` and
    multi-variable `for` have no distinct node, and gvy keeps no token stream, so those three use **source-text checks
    at node ranges** over the analysed content. `===`/`!==` (L1a) and **position-aware** `var` (L3: local is a runtime
    trap; field or `for` is a compile error) are covered too.
  - L0 runs in CI as a **differential oracle**. Its seed set is **every syntax addition in the Groovy 3.0 and 4.0
    release notes**, plus corpus variants, each compiled fully by 2.4.21. The differential cannot discover constructs
    absent from its inputs, so the release-notes seed is mandatory.
  - Revisit only if the differential disagreement is non-trivial. The candidate then is a relocated antlr2 recognizer,
    with global AST transforms disabled and no Grape.
- **L2 (valid on Jenkins) handling.** Only the known construct gets special treatment: a whole-file Groovy 4 failure
  whose error matches the non-final-`default` signature, for the **same content hash**. That error is downgraded to a
  Warning: "this construct is valid on Jenkins (Groovy 2.4); the rest of the file was not analysed". The message never
  claims whole-file validity: Groovy 4 stops at the first error, so a later lambda in the same file goes unreported. gvy
  never suppresses errors it cannot prove are L2.
- **CodeNarc** ([#2257]):
  - Fix #2257 at its root first. It restores the coverage the native rules will later replace, one rule at a time with
    corpus evidence.
  - Drop `ClassNotSerializable` (the transformer adds `Serializable`) and `PrintlnDebugRule` from the Jenkins context.
  - Retire `CatchException`/`CatchThrowable` for Jenkins files when `jenkins-catch-interrupt` ships.
- **`DefaultCpsAnalyzer`:** deprecate first and remove on the next breaking release.

## Rule catalog

**Severity policy** (the single authority). **Error** needs all four of:

- **executed**: L0, or L1/L1c, or L2 where the invariant is "L2 pending";
- **context-backed**:
  - TRUSTED: L1 suffices;
  - SANDBOXED: the invariant is INSENSITIVE by **compile-time** evidence (L1c parity plus `[src]`), or L2 agrees.
    Runtime INSENSITIVE claims (for example C4 calls to own-source callees in sandboxed NON_CPS bodies) are `[inferred]`
    until L2;
- **decidable**;
- **EXACT** confidence.

Roles inferred only by the bare `src/<package>` heuristic cap findings at Warning until `vars/` or configuration
confirms the role.

**Warning** covers proven outcomes at INFERRED confidence, or plausible ones. **Hint** covers UNKNOWN receivers and
unknown trust.

All rules below are **proposed**. None exists yet. New rules ship **disabled by default** until the false-positive gates
pass (PR E1).

### Rules at a glance

| Rule ID                               | Invariants               | Phase                   | Default                                                     | Backing                        | Fix                                                                                  |
| ------------------------------------- | ------------------------ | ----------------------- | ----------------------------------------------------------- | ------------------------------ | ------------------------------------------------------------------------------------ |
| `jenkins-lang-syntax`                 | L1, L1a                  | 1a                      | Error                                                       | L0 compile, release-notes seed | 2.4 rewrite; quick fixes (lambda to closure, `!in` to `!(a in b)`, `===` to `is()`)  |
| `jenkins-lang-var-call`               | L3                       | 1a                      | Error; Warning while the callable `var` is unresolved       | L0 + L1 runtime                | `def`                                                                                |
| `jenkins-lang-valid-on-jenkins`       | L2                       | 1a                      | Warning (downgrade)                                         | L0                             | n/a                                                                                  |
| `jenkins-lang-gdk-missing`            | L4                       | 2                       | Error (EXACT) / Warning                                     | L0                             | 2.4 equivalent                                                                       |
| `jenkins-cps-unsupported`             | C1                       | 1a                      | Error (INSENSITIVE)                                         | L1 + L1c parity                | `collect { it.m() }`; remove `synchronized`                                          |
| `jenkins-cps-ast-transform`           | L5                       | 1a                      | Error (INSENSITIVE)                                         | L1 + L1c parity                | hand-written `@NonCPS` method                                                        |
| `jenkins-cps-closure-into-java`       | C5, C4b, C10, C6 (c)/(d) | 1b                      | Error only with backing; else Warning                       | L1; L2 for SANDBOXED           | define the closure **inside** a `@NonCPS` method, with no CPS call in its body (C5n) |
| `jenkins-cps-noncps-forwards-closure` | C5n                      | 2                       | Warning                                                     | L1                             | build the closure inside `@NonCPS`, with no CPS call in its body                     |
| `jenkins-cps-noncps-calls-cps`        | C4                       | 1b                      | Error / Warning                                             | L1                             | make the callee `@NonCPS` or restructure                                             |
| `jenkins-cps-noncps-calls-step`       | C4s                      | after L2                | off until L2                                                | L2                             | n/a                                                                                  |
| `jenkins-cps-ctor-calls-cps`          | C4                       | 1b                      | Error / Warning                                             | L1                             | factory method                                                                       |
| `jenkins-cps-java-callback`           | C4a                      | 1b (Warning), 2 (Error) | Warning; Error at a Java use site                           | L1                             | `@NonCPS`                                                                            |
| `jenkins-cps-closure-case`            | C7                       | 2                       | Warning                                                     | L1                             | `if` chain                                                                           |
| `jenkins-cps-closure-default-param`   | C11                      | 1b                      | Error at a proven use site; else Warning                    | L1                             | explicit null check                                                                  |
| `jenkins-ser-in-scope`                | P1-P3                    | 3                       | Warning                                                     | L1 + L2                        | trust-aware (see details)                                                            |
| `jenkins-ser-iteratorhack`            | P5                       | 3                       | Warning                                                     | L1b + L2                       | iterate with an index or collect into a copy                                         |
| `jenkins-catch-interrupt`             | C9                       | 5                       | Warning                                                     | L2                             | rethrow                                                                              |
| `jenkins-sandbox-compile`             | S5                       | 4                       | Error for `finalize`/multiple assignment; Warning otherwise | L1c, L2                        | move to a trusted library                                                            |
| `jenkins-sandbox-signature`           | S2, S7                   | 4                       | Warning (EXACT class literal); Hint otherwise               | L2                             | whitelisted alternative or step                                                      |
| `jenkins-secret-interpolation`        | J5                       | 5                       | Warning                                                     | L2                             | single quotes                                                                        |
| `jenkins-env-boolean`                 | J6                       | 5                       | Warning                                                     | n/a                            | `== 'true'` or `params.X`                                                            |
| `jenkins-shell-injection`             | J8                       | 5                       | Hint                                                        | n/a                            | environment variable                                                                 |

### Rule details

- `jenkins-lang-syntax`: Groovy 4 nodes; source text for try-with-resources, `.5` and multi-variable `for`.
- `jenkins-lang-var-call`: A `var` local declaration (field and `for (var …)` belong to `lang-syntax`). Suppressed when
  an own-source method or `vars/var.groovy` named `var` is in scope. When gvy cannot decide whether a callable named
  `var` is available (inherited methods, plugin globals, missing metadata), the finding is capped at Warning.
- `jenkins-lang-valid-on-jenkins`: The known construct only, for the same content hash.
- `jenkins-lang-gdk-missing`: Receiver-typed GDK lookup.
- `jenkins-cps-unsupported`: **CPS regions only.** `===` is excluded (reported once by `lang-syntax`).
- `jenkins-cps-ast-transform`: **Explicit list**, resolved to `groovy.transform.*` only: `@ToString`, `@Canonical`,
  `@Immutable` (any CPS-compiled class); `@CompileStatic` **only class-level on a class with a CPS-transformed method**.
- `jenkins-cps-closure-into-java`: Closure provenance combined with the resolved candidates; C10 needs the element type;
  arity and composition conditions apply. **Error** needs an EXACT receiver, a literal closure **and** context backing:
  TRUSTED needs L1; SANDBOXED (SENSITIVE) needs a hand-checked target whitelist status
  (`sort`/`toSorted`/`unique`/`Map.max`/`min` listed; `grep`/`dropWhile`/Iterable
  `takeWhile`/`removeIf`/`computeIfAbsent`/`toUnique` not) **plus** L2 runs on the existing sandbox-only harness. In
  SANDBOXED code, the fix also notes the rejection for unlisted targets and suggests whitelisted ones (`findAll` instead
  of `removeIf`).
- `jenkins-cps-noncps-forwards-closure`: A NON_CPS region invokes or forwards a Closure parameter to a non-translated
  callee.
- `jenkins-cps-noncps-calls-cps`: The resolved callee set is CPS-transformed (not a step); includes `super.`. **Error**
  for same-file, EXACT, final or closed-world all-CPS override sets (SANDBOXED per the severity policy); otherwise
  Warning.
- `jenkins-cps-noncps-calls-step`: A step called from NON_CPS. Off until L2 decides synchronous versus asynchronous;
  then by step execution kind.
- `jenkins-cps-ctor-calls-cps`: A constructor or instance/field initializer calls a CPS callee (**not a step**;
  `static {}` blocks excluded; **static field initializers included**; override set as above). **Error** for EXACT,
  final or closed-world all-CPS override sets; in SANDBOXED files only after L2. Otherwise Warning.
- `jenkins-cps-java-callback`: A CPS override of a binary-type method. Warning at the declaration. **Error at a
  same-file Java use site**: GString, `+`, `==`/`!=`, hash collection, `sort()`, `<`, `as boolean`, `join`, `sum`.
- `jenkins-cps-closure-case`: A `switch` closure case, or `in` with a closure.
- `jenkins-cps-closure-default-param`: **Use site**: a direct call omitting the defaulted argument, or a translated
  iteration passing fewer arguments, where the body uses the parameter. Warning at the declaration otherwise.
- `jenkins-ser-in-scope`: Taint at a blocking step. Fix: SANDBOXED, `readJSON`; TRUSTED, `JsonSlurperClassic`, `= null`
  (with the nested-copy caveat), or a `@NonCPS` helper returning a String or List.
- `jenkins-ser-iteratorhack`: `iterator().remove()` on shimmed types in **any** region (thread-wide shims); `setValue`
  on explicit `entrySet()` entries in CPS regions.
- `jenkins-catch-interrupt`: A catch-all around a **blocking** step without a rethrow of the caught variable.
- `jenkins-sandbox-compile`: SANDBOXED reachability is decided or configured. The other S5 bans stay Warning until
  executed.
- `jenkins-sandbox-signature`: Most-general signature over the inferred receiver against `sandbox` + `@Whitelisted` +
  loader rule + imported approvals. Dangerous signatures are labelled; permanent ones are labelled "never approvable".
  The message prints the exact signature for an administrator.
- `jenkins-secret-interpolation`: A GString step argument referencing names bound by `withCredentials`.
- `jenkins-env-boolean`: `env.X` compared to a boolean literal, or a `params`-defaulted boolean name.
- `jenkins-shell-injection`: `params`/`env` in an `sh`/`bat` GString.

### Phases

Phases group the same work by scope; PR IDs are in the [plan](#pr-by-pr-delivery-plan).

| Phase | Scope                                                                                                                                                                                                   | Exit gate                                                                                                               |
| ----- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| 0a    | Re-pin sources to lock versions; corpus layout; L0 (release-notes seed) and L1a/b/c in test-only oracle tooling; import the reviewer cases                                                              | lane self-checks in CI; `oracle.json` committed                                                                         |
| 0b    | Fix [#2257]; drop `ClassNotSerializable` and `PrintlnDebugRule` for Jenkins; deprecate `DefaultCpsAnalyzer`; module skeleton; `JenkinsAnalysisContext`; Jenkins default imports                         | [#2257] test green; no regression in the existing Jenkins e2e                                                           |
| 1a    | `lang-syntax`, position-aware `var-call`, `valid-on-jenkins`, `cps-unsupported`, `ast-transform`                                                                                                        | every pattern has L0 and L1/L1c cases plus negatives; zero Error false positives on held-out and pinned real-world sets |
| 1b    | Call-resolution rules on the single resolver (`closure-into-java`, `noncps-calls-cps`, `ctor-calls-cps`, `java-callback` Warning, use-site `closure-default-param`); SANDBOXED Errors only with L2 runs | every reviewer case is a corpus case with its observed outcome; same false-positive gates; design PR D3 first           |
| 2     | 2.4 GDK in completion and hover; `gdk-missing`; `closure-case`; `noncps-forwards-closure`; `java-callback` Error at use sites                                                                           | same gates; designed in D3 together with 1b (GDK 2.4.21 becomes a member provenance in #2405)                           |
| 3     | Value/taint model, `ser-in-scope`, `ser-iteratorhack`; step execution-kind metadata                                                                                                                     | L2 restart and durability cases agree                                                                                   |
| 4     | Trust model and sandbox products; `sandbox-compile`/`signature`; approvals import                                                                                                                       | L2 trust matrix (needs the harness change decided in D4)                                                                |
| 5     | J rules; `catch-interrupt`; Declarative structure (J3)                                                                                                                                                  | L2 evidence                                                                                                             |

## Test strategy

- **Oracle tooling**, corpus layout, `case.toml` schema, pinned artifacts and the CI job are decided in
  [Jenkins oracle tooling and corpus layout](JENKINS_ORACLE_TOOLING.md) (O0).
- **Corpus** layout shared with the existing corpus work ([#2335], [#2349]):
  - `case.toml` records the **reviewed expected outcome per context**. Lane runs write **observations** to a separate
    file, keyed by lane, profile and context, with the source, fixture and toolchain identity. A run never rewrites an
    expectation: a changed observation fails the gate until a reviewed change to `case.toml` lands. Invalid,
    unsupported, unexecuted and passing runs are distinct states.
  - Gate on mismatch callbacks and exceptions first, values second.
- **Variants.** A generator applies transforms: rename, wrap in method/class/closure/`node {}`, move to `vars/`/`src/`,
  add `@NonCPS`. The generator **never declares equivalence**; variants are **observation-only**: they carry no
  expectations, are never `passing`, and gate only on `invalid` and the lane controls; a variant that should back a rule
  becomes a reviewed case with its own `case.toml`. Transforms known to change CPS semantics (constructor or closure
  wrappers) remain, because they are informative.
- **Held-out set.** A separate author writes it from the invariant catalog alone, without access to rules or corpus. It
  measures **conformance to the spec**, not real-world precision. Once one of its findings drives a fix, it is tuning
  data: rotate the set each release and record which release burned it.
- **Real-world frozen corpus.** Public Jenkinsfiles and shared libraries, licence-reviewed per repository and pinned by
  SHA, **at least 50 kLOC**. Gate: **at most 0.1 Error/kLOC and at most 1 Warning/kLOC**, and zero unexplained Error
  false positives. Triage outcomes are labelled `[judged]` and never count as executed evidence.
- **Gates:**

| Gate             | Fails when                                                                                                                  |
| ---------------- | --------------------------------------------------------------------------------------------------------------------------- |
| Lane self-checks | a control case deviates (L1: C6 controls; L1b: shim controls; L2: known-allowed signature)                                  |
| Oracle freshness | a case changed without regenerating `oracle.json`                                                                           |
| Lane agreement   | L1 and L2 disagree outside the documented limits                                                                            |
| Conformance      | any Error false positive on corpus, held-out or real-world sets; any negative control fires; per-rule recall below baseline |
| Data drift       | generated products differ from the pinned extraction                                                                        |
| Performance      | Jenkins analysis is over budget on the large fixture                                                                        |

- **Placement.**
  - L0 and L1a/b/c run in CI: cached checksummed jars, `-Xmx512m`, lane compute about 10 s per profile at the probe's
    size, and at most 3 minutes for the whole job ([budget](JENKINS_ORACLE_TOOLING.md#cost-budget)).
  - L2 runs on a schedule or manually on a maintainer machine, with a committed `report.json` per profile. Its final
    placement is decided in PR D4.

## Sandbox and trust explainer

This section explains how a Jenkins controller decides whether Pipeline code is checked. It is condensed from a
source-reading study; **nothing here was executed on a controller**. Tags: `[src]` read at the pinned revisions below,
`[doc]` upstream documentation, `[inferred]` reasoning from code that was read.

### The short version

A non-admin who writes a Jenkinsfile gets **sandboxed** execution, always. A trusted global library runs **unchecked**,
and a sandboxed caller can use it. A folder library is **sandboxed** like the Jenkinsfile.

| Code                                         | Compiled as        | Checked at runtime?                         | Who controls it                                                                              |
| -------------------------------------------- | ------------------ | ------------------------------------------- | -------------------------------------------------------------------------------------------- |
| Jenkinsfile from SCM or multibranch          | sandboxed (always) | **yes**, every untrusted call site          | the repository author; nothing in job configuration can switch the sandbox off `[src]`       |
| Inline Pipeline script, sandbox on           | sandboxed          | yes                                         | whoever configures the job                                                                   |
| Inline Pipeline script, sandbox off          | unsandboxed        | **no** (the whole build, libraries too)     | needs an administrator to approve the script's hash; a non-admin's save goes pending `[src]` |
| Global **trusted** library (`src/`, `vars/`) | trusted shell      | **no**                                      | administrators                                                                               |
| Global **untrusted** library, folder library | main shell         | yes, **if the build is sandboxed**          | `MANAGE` permission (global untrusted); folder configuration (folder library)                |
| `load`ed script, `evaluate(String)`          | main shell         | per the **build's** trust, not the caller's | the build                                                                                    |

Two compilers, one tag: each build has a _trusted_ `GroovyShell` for plain CPS code and a _main_ `GroovyShell` that
compiles CPS plus sandbox code when the build is sandboxed. CPS call sites are tagged `Trusted` or `Untrusted`, and at
runtime only `Untrusted` call sites go through the sandbox check. `[src]`

```mermaid
flowchart LR
  subgraph Sources["Where code comes from"]
    JF_SCM["Jenkinsfile from SCM / multibranch<br/>(always sandbox=true)"]
    JF_INLINE_SB["Inline script, sandbox on"]
    JF_INLINE_NOSB["Inline script, sandbox off<br/>(admin approves hash)"]
    LIB_T["Global trusted library"]
    LIB_U["Folder library /<br/>global untrusted library"]
    LOAD["load step / evaluate()"]
  end
  subgraph Exec["One execution per build"]
    TSH["Trusted shell<br/>tag Trusted, @Grab allowed"]
    MSH_SB["Main shell, sandboxed build<br/>tag Untrusted, @Grab banned"]
    MSH_NOSB["Main shell, unsandboxed build<br/>tag Trusted"]
  end
  JF_SCM --> MSH_SB
  JF_INLINE_SB --> MSH_SB
  JF_INLINE_NOSB --> MSH_NOSB
  LIB_T --> TSH
  LIB_U -- "sandboxed build" --> MSH_SB
  LIB_U -- "unsandboxed build" --> MSH_NOSB
  LOAD -- "always the main shell" --> MSH_SB
  MSH_SB -- "whitelist check on every Untrusted call site" --> RT{"Allowed?"}
  RT -- "no" --> RAE["RejectedAccessException<br/>signature queued for admin approval"]
  RT -- "yes, or target is a Pipeline-loader class" --> TSH
  TSH -- "unchecked" --> JVM["Jenkins / JDK APIs"]
  MSH_NOSB -- "unchecked" --> JVM
  classDef sb fill:#fde2e2,stroke:#b00,color:#000;
  classDef tr fill:#e2f5e2,stroke:#060,color:#000;
  class MSH_SB,JF_SCM,JF_INLINE_SB,LIB_U sb;
  class TSH,LIB_T,MSH_NOSB,JF_INLINE_NOSB tr;
```

Legend: red means sandboxed (checked); green means trusted (unchecked). The labels carry the same meaning without color.
Text equivalent: SCM and sandboxed inline code, plus untrusted libraries in a sandboxed build, compile in the sandboxed
main shell; their calls are whitelist-checked. Trusted libraries and unsandboxed builds are unchecked. A checked call
that targets a class from either Pipeline class loader is allowed.

### How a sandboxed Jenkinsfile is gated (non-admin author)

- **Compile.** `SandboxCpsTransformer` is used when the execution is sandboxed. The base configuration rejects `@Grab`
  and similar AST transforms at the CONVERSION phase. `@NonCPS` methods, synthetic and abstract methods, constructors,
  field initializers and object initializers are not CPS-transformed, but are sandbox-rewritten, so they are checked
  too. `[src]`
- **Compile-time bans (decidable from source).** `@Grab` and its family, `@ASTTest`, `@AnnotationCollector`,
  `extensions=` members, non-standard `@Builder` strategies, an `Object.finalize()` override, and multiple assignment in
  NON_CPS code. `[src]`; `finalize` and multiple assignment were also compiled in an executed run.
- **Runtime.** Each call goes through an interceptor that finds the **most general declaration** of the selected member
  from the **runtime** receiver and argument classes, then checks it against the union of: the generic and Jenkins
  whitelists, `@Whitelisted` members of installed plugins, administrator-approved signatures, `CpsWhitelist` special
  cases, and the class-loader rule (below). `[src]`
- **Outcome.** A rejected signature raises `RejectedAccessException` and is queued for an administrator, unless it is
  permanently blacklisted (never queued). Approval is per exact signature and needs `ADMINISTER`. `[src]`
- **Pipeline steps** are not name-checked: a step call resolves to `CpsScript.invokeMethod`, which `CpsWhitelist` always
  permits. Step arguments and return values are ordinary objects and are checked when used. `[src]`
- **Not intercepted:** reads and writes of local variables, `this` and `super`; `&&` and `||`; implicit calls made by
  Java or the Groovy runtime on the script's behalf (for example `toString()` while rendering a GString, `hashCode` in a
  `HashMap`, `compareTo` inside a sort). `[src]`/`[inferred]`

**Trust depends on where code came from, not on who wrote it.** The same script is checked identically whoever wrote it.
Permissions only govern the approval and configuration actions:

| Action                                              | Required                                                                                        |
| --------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| Approve, deny or clear script hashes and signatures | `ADMINISTER` `[src]`                                                                            |
| Toggle force-sandbox                                | `ADMINISTER` `[src]`                                                                            |
| Save an unsandboxed inline script                   | job configure; **blocked for non-admins when force-sandbox is on** `[src]`                      |
| Auto-approve an unsandboxed script on save          | an administrator **and** a system property that is off by default, or security disabled `[src]` |
| Configure global trusted libraries                  | `ADMINISTER` `[inferred]` (core default not read)                                               |
| Configure global untrusted libraries                | `Jenkins.MANAGE` `[src]`                                                                        |
| Configure folder libraries                          | folder configuration `[inferred]`                                                               |
| Replay an unsandboxed build                         | `Run.REPLAY` and `ADMINISTER`; a sandboxed build needs only `REPLAY` `[src]`                    |

An inline script saved unsandboxed by a non-admin is queued; at run time it fails until an administrator approves the
script's SHA-512 hash. Even an administrator's own save is, by default, queued rather than auto-approved. `[src]`

### Trusted global library versus folder library

| Property              | Global trusted library      | Global untrusted library            | Folder library                                                                                                                                 |
| --------------------- | --------------------------- | ----------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------- |
| `isTrusted()`         | `true`                      | `false`                             | `false`                                                                                                                                        |
| Compiled by           | trusted shell               | main shell                          | main shell                                                                                                                                     |
| Checked at runtime    | **no**                      | yes, only if the build is sandboxed | yes, only if the build is sandboxed                                                                                                            |
| `@Grab`               | allowed                     | rejected in a sandboxed build       | rejected in a sandboxed build                                                                                                                  |
| Configured by         | administrators `[inferred]` | `Jenkins.MANAGE`                    | folder configure `[inferred]`                                                                                                                  |
| `@Library` precedence | resolver order 0            | resolver order 1                    | resolver order 100; **the first definition of a name wins** `[src]`; a folder library with the same name takes precedence per an upstream test |

`[src]` for the table, except where marked.

Consequences worth encoding:

- **Trust follows the resolver, not the call.** The trust of `@Library('x')` depends on the job's folder chain: a folder
  library named `x` makes `x` untrusted for jobs in that folder. `[inferred]`
- **An untrusted library is unchecked in an unsandboxed build**, because it shares the main shell. `[inferred]`
- **The `library` step with an explicit `retriever:`** is always untrusted. Step lookup without a retriever may let the
  _last_ matching resolver win, unlike `@Library`; this is unverified (open question 2).
- **The `library` step's handle** (`library('x').com.acme.Foo.new()`) is checked in a sandboxed build even for trusted
  libraries; upstream's own comment calls this a known false positive. `[src]`
- **`@Library` is only processed in the main shell**, so it is not honoured in trusted-library source.
  `[src]`/`[inferred]`
- **`vars/*.groovy`** loads through the main class loader whose parent is the trusted loader, so trusted `vars` compile
  in the trusted shell and untrusted `vars` in the main shell. `[src]`/`[inferred]`
- **`resources/`** is never compiled. `libraryResource` returns text with no trust check. `[src]`

### Cross-boundary calls

| Scenario                                                           | Result                                                                                                                                                         | Level           |
| ------------------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------- |
| Sandboxed Jenkinsfile calls a trusted-library method               | **Permitted** (its declaring class comes from the trusted loader), and the **body runs unchecked**                                                             | `[src]`/`[doc]` |
| …including fields and static fields of trusted classes             | Sandboxed code may **read and write** them. Upstream warns that trusted code must not let untrusted callers make it act on their behalf                        | `[src]`/`[doc]` |
| Sandboxed code passes a closure to a trusted library that calls it | The closure body **stays sandboxed**: its call sites carry the `Untrusted` tag from compile time                                                               | `[inferred]`    |
| A trusted library returns an object and the Jenkinsfile calls it   | **Checked** against the object's runtime class. Library-defined classes pass; JDK or Jenkins objects (for example `hudson.model.Run`) need whitelist entries   | `[inferred]`    |
| Untrusted library calls a trusted library                          | Same as the Jenkinsfile case                                                                                                                                   | `[inferred]`    |
| Trusted library references untrusted library classes statically    | Not resolvable: the trusted loader is the parent                                                                                                               | `[inferred]`    |
| `load 'x.groovy'` / `evaluate(String)`                             | Always the **main** shell: runs with the **build's** trust, not the caller's. A `load` from a trusted library still yields sandboxed code in a sandboxed build | `[src]`         |
| Trusted library uses the `library` step in a sandboxed build       | Access through the handle is checked, which can cause false-positive rejections                                                                                | `[src]`         |

### What gvy can decide statically, and what it can only approximate

| Class                   | Examples                                                                                                                                                                                                                                                                                                                                                                             |
| ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Decidable from source   | the compile-time bans above; an `@Library` value that is not a constant string or list of strings (a compile error); class-literal members where every overload is in one category (`Jenkins.getInstance`, `System.getenv`, `new File(String)`, `Class.forName`, `new JsonSlurperClassic`); members of known globals (`currentBuild` is a `RunWrapper`; `env` is an `EnvActionImpl`) |
| Must **not** be flagged | calls whose target is declared in the analysed sources (script classes, library classes in scope, `vars`): the class-loader rule allows them                                                                                                                                                                                                                                         |
| Approximable only       | instance calls on `def` or inferred receivers (report as "may require approval", quoting the exact signature only for a final or exact type); JDK-version-dependent resolution (pin a target JDK); plugin-contributed whitelists (need a versioned manifest; otherwise "unknown", not "rejected"); instance-local approvals and ACL entries; library shadowing                       |

### Sharp edges: plain Groovy works, the sandbox rejects

"Dangerous" means the signature is in the `blacklist` resource: still approvable, but flagged. "Absent" means no line in
the generic or Jenkins whitelist. `[src]` unless marked; the exact printed signature is `[inferred]` from the
most-general-declaration rule.

| Code                                                                                                        | Sandbox outcome                                                                  |
| ----------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------- |
| `currentBuild.rawBuild`                                                                                     | `RunWrapper.getRawBuild` is not `@Whitelisted` and is **dangerous**              |
| `Jenkins.instance` / `Jenkins.getInstance()`                                                                | **dangerous**. `Jenkins.get()` is absent (approvable, not flagged)               |
| `new File(path)`, `"ls".execute()`, `System.getenv()`, `System.getProperty(..)`, `System.nanoTime()`        | **dangerous**                                                                    |
| `System.exit(0)`                                                                                            | **permanently** rejected and never queued                                        |
| `obj.properties`, `obj['name']` on arbitrary objects                                                        | **dangerous**                                                                    |
| `list.takeWhile {..}`, `list.withIndex()`, `coll.removeIf {..}`, `map.computeIfAbsent(..)`, `coll.stream()` | absent                                                                           |
| `Thread.sleep(n)`                                                                                           | absent. Use the `sleep` step (`CpsScript.sleep(long)` is `@Whitelisted`)         |
| `new groovy.json.JsonSlurperClassic()`                                                                      | absent. `new JsonSlurper` and `parseText` are whitelisted                        |
| `x.metaClass`, `x.invokeMethod(..)`, `Class.getMethod*`                                                     | **dangerous**                                                                    |
| `use(MyCategory) {…}`, `Eval.me`, `new GroovyShell()`, `Class.forName(..)`                                  | absent (approvable)                                                              |
| `def (a, b) = f()` inside `@NonCPS`, a constructor or a field initializer                                   | **compile error** ("The sandbox does not currently support multiple assignment") |
| `void finalize() {}` in a script class                                                                      | **compile error**                                                                |
| `@Grab`, `@Grapes`, `@ASTTest`, `@AnnotationCollector`, `@TypeChecked(extensions=..)`                       | **compile error**                                                                |

**Common beliefs that are wrong.** `toString()`, `getClass()`, `split`/`trim`/`contains`, `tokenize`, String
`takeWhile`, and DGM `each`/`collect`/`sort` are **allowed**. Reports of "common methods rejected" usually trace to the
most-general resolution picking an unlisted interface declaration, a missing overload for the runtime argument type, or
a GDK method outside the list (Iterable `takeWhile`, `grep`, `dropWhile`, `withIndex`).

### Pinned sources

The study read these upstream revisions. Line references in the catalog use them.

| Repository                                                                                                                            | Commit                                     | Note                                                                                                   |
| ------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------ | ------------------------------------------------------------------------------------------------------ |
| [workflow-cps-plugin](https://github.com/jenkinsci/workflow-cps-plugin/tree/05c0cb8fb8271dc462ebb81d497eb77506c83cf5)                 | `05c0cb8fb8271dc462ebb81d497eb77506c83cf5` | version 4407; the executed lane runs 4395                                                              |
| [script-security-plugin](https://github.com/jenkinsci/script-security-plugin/tree/dd9b8bbf717d49e6995629d8067d3b0fd600452b)           | `dd9b8bbf717d49e6995629d8067d3b0fd600452b` | workflow-cps takes this version from the Jenkins BOM, so the pairing is read, not proven to be bundled |
| [pipeline-groovy-lib-plugin](https://github.com/jenkinsci/pipeline-groovy-lib-plugin/tree/c95f70deadb72a2e95c3f530de56d7b35b59a4bf)   | `c95f70deadb72a2e95c3f530de56d7b35b59a4bf` |                                                                                                        |
| [workflow-multibranch-plugin](https://github.com/jenkinsci/workflow-multibranch-plugin/tree/c78701c85937b75415137861f206bc4f692c77d3) | `c78701c85937b75415137861f206bc4f692c77d3` |                                                                                                        |
| [groovy-sandbox](https://github.com/jenkinsci/groovy-sandbox/tree/c3244755ad77f1a6bbaf5e73874d05a92340a072)                           | `c3244755ad77f1a6bbaf5e73874d05a92340a072` | tag `groovy-sandbox-1.34.2`, the version script-security pins                                          |
| [workflow-support-plugin](https://github.com/jenkinsci/workflow-support-plugin/tree/6a23be298a5d3ff80eb0bd41524b14ec8899f736)         | `6a23be298a5d3ff80eb0bd41524b14ec8899f736` | read for `RunWrapper`                                                                                  |

<details>
<summary>Claim-to-source map (37 claims; level and upstream location)</summary>

Paths abbreviate the plugin's Java package directories. `wcps-lib` is `lib/…/com/cloudbees/groovy/cps/` and `wcps` is
`plugin/…/workflow/cps/` in workflow-cps; `ss` is script-security; `lib` is pipeline-groovy-lib; `mb` is
workflow-multibranch; `gsb` is groovy-sandbox.

| #  | Claim                                                                                                 | Level                | Source                                                                                                                  |
| -- | ----------------------------------------------------------------------------------------------------- | -------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| 1  | Sandboxed builds use `SandboxCpsTransformer`; the trusted shell uses `CpsTransformer`                 | `[src]`              | `wcps CpsGroovyShellFactory.java:49-55,78-84`                                                                           |
| 2  | Sandboxed shell config = `RejectASTTransforms` + Grab transform disabled                              | `[src]`              | `wcps CpsGroovyShellFactory.java:87-88`; `ss GroovySandbox.java:283-288`                                                |
| 3  | `CpsTransformer` runs at CANONICALIZATION; `RejectAST` at CONVERSION                                  | `[src]`              | `wcps-lib CpsTransformer.java:115`; `ss RejectASTTransformsCustomizer.java:71-73`                                       |
| 4  | Non-CPS methods, constructors and initializers are sandbox-transformed when sandboxed                 | `[src]`              | `wcps-lib SandboxCpsTransformer.java:29-62`                                                                             |
| 5  | Call sites are tagged Untrusted/Trusted; `contextualize` picks the invoker                            | `[src]`              | `wcps-lib CpsTransformer.java:337-354`; `sandbox/SandboxInvoker.java:62-69`                                             |
| 6  | The interceptor is registered per CPS run step only for sandboxed builds                              | `[src]`              | `wcps CpsThread.java:122`; `SandboxContinuable.java:39-49`                                                              |
| 7  | Whitelist = class-loader whitelist OR `CpsWhitelist` OR all registered whitelists                     | `[src]`              | `wcps SandboxContinuable.java:45-46`; `CpsWhitelist.java:145-164`; `GroovyClassLoaderWhitelist.java:31-84`              |
| 8  | The most-general declaration is selected from runtime types                                           | `[src]`/`[doc]`      | `ss GroovyCallSiteSelector.java:153-171,314-324`; script-security README                                                |
| 9  | Signature matching uses the declaring class and exact parameter types                                 | `[src]`              | `ss EnumeratingWhitelist.java:258-260`                                                                                  |
| 10 | The permanent blacklist is never queued; the `blacklist` resource only flags "dangerous"              | `[src]`              | `ss StaticWhitelist.java:61-73,279-311`; `GroovySandbox.java:131-142`                                                   |
| 11 | Approval is per exact signature string; `ADMINISTER` required                                         | `[src]`              | `ss ScriptApproval.java:1219-1234`                                                                                      |
| 12 | Unsandboxed inline script: SHA-512 whole-script approval; `using()` blocks unapproved                 | `[src]`              | `ss ScriptApproval.java:205-245,644-700`; `wcps CpsFlowDefinition.java:87-140`                                          |
| 13 | Admin auto-approval on save is off by default                                                         | `[src]`              | `ss ScriptApproval.java:100-123,646-653`                                                                                |
| 14 | Force-sandbox blocks non-admins from saving unsandboxed                                               | `[src]`              | `ss ScriptApproval.java:1016-1035,1378-1382`                                                                            |
| 15 | SCM and multibranch Jenkinsfiles are always sandboxed                                                 | `[src]`              | `wcps CpsScmFlowDefinition.java:132,207`; `mb SCMBinder.java:137,146`                                                   |
| 16 | Multibranch reads the Jenkinsfile from the trusted revision (warns); `readTrusted` aborts             | `[src]`              | `mb SCMBinder.java:108-135`; `ReadTrustedStep.java:190-191,234-236`                                                     |
| 17 | Library trust = `LibraryResolver.isTrusted()`: Global true, GlobalUntrusted false, Folder false       | `[src]`              | `lib GlobalLibraries.java:61-64`; `GlobalUntrustedLibraries.java:69-72`; `FolderLibraries.java:67-70`                   |
| 18 | Trusted libraries go to the trusted shell, untrusted to the main shell                                | `[src]`              | `lib ClasspathAdder.java:53-56`; `LibraryStep.java:244-247`                                                             |
| 19 | `@Library`: the first resolver wins; a folder library shadows the global one                          | `[src]`              | `lib LibraryAdder.java:117-141`; `LibraryAdderTest.java:426-431`                                                        |
| 20 | `library` step: the last matching resolver may win                                                    | `[inferred]`         | `lib LibraryStep.java:187-200`                                                                                          |
| 21 | An untrusted library runs unchecked in an unsandboxed build                                           | `[inferred]`         | `lib ClasspathAdder.java:54` + `wcps CpsGroovyShellFactory.java:34,79,87-88`                                            |
| 22 | `load` and `evaluate` always use the build's main shell                                               | `[src]`              | `wcps steps/LoadStepExecution.java:49`; `CpsScript.java:180-206`                                                        |
| 23 | Trusted code may be called and its fields mutated from the sandbox                                    | `[src]`/`[doc]`      | `wcps GroovyClassLoaderWhitelist.java:44-84`; `doc/sandbox.md:30-48`                                                    |
| 24 | Sandboxed closures stay sandboxed inside trusted code                                                 | `[inferred]`         | `wcps-lib CpsTransformer.java:337-344`; `SandboxCpsTransformer.java:73-76`                                              |
| 25 | `@Grab` is rejected in a sandboxed shell; allowed in trusted libraries and unsandboxed inline scripts | `[src]`              | `ss RejectASTTransformsCustomizer.java:66-69,182,198`; `lib GrapeTest.java:205-230`; `FolderLibrariesTest.java:199-202` |
| 26 | `extensions=` and `@Builder` strategy bans                                                            | `[src]`              | `ss RejectASTTransformsCustomizer.java:58-64,204-214`                                                                   |
| 27 | `vars` load through the main loader (parent = trusted loader)                                         | `[src]`/`[inferred]` | `lib cps/global/UserDefinedGlobalVariable.java:52`; `wcps CpsFlowExecution.java:667-668`                                |
| 28 | `@Library` is only processed in the main shell                                                        | `[src]`/`[inferred]` | `wcps GroovyShellDecorator.java:49-51`; `lib LibraryDecorator.java:66-131`                                              |
| 29 | Steps and global variables bypass the whitelist through `CpsWhitelist`                                | `[src]`              | `wcps CpsWhitelist.java:33-79`                                                                                          |
| 30 | `RunWrapper.getRawBuild` is not whitelisted and is dangerous                                          | `[src]`              | workflow-support `RunWrapper.java:78-85`; `ss blacklist:112`                                                            |
| 31 | `Jenkins.getInstance`, `new File(String)`, `execute`, `System.getenv` are dangerous                   | `[src]`              | `ss blacklist:13,22-39,64-72,88-99`                                                                                     |
| 32 | `Object.toString/getClass/equals/hashCode` are whitelisted                                            | `[src]`              | `ss generic-whitelist:221-224`                                                                                          |
| 33 | Multiple-assignment and `finalize` compile errors in sandbox-transformed code                         | `[src]`              | `gsb SandboxTransformer.java:162-192,647-648,756-757`                                                                   |
| 34 | Replay of unsandboxed builds needs `ADMINISTER`                                                       | `[src]`              | `wcps replay/ReplayAction.java:200-238`                                                                                 |
| 35 | The `library` step handle forces checks even for trusted libraries                                    | `[src]`              | `lib LibraryStep.java:338-353`                                                                                          |
| 36 | `RUN_SCRIPTS` is unused; classpath approval is not used by Pipeline                                   | `[src]`              | grep over the four repositories' main sources                                                                           |
| 37 | Trusted class-loader writes should be `ADMINISTER`-only                                               | `[doc]`              | `wcps doc/classloader.md:23-26`                                                                                         |

</details>

### Open questions the study could not settle

All of these need a controller run (lane 2), not more source reading.

1. Does the `library` step let the **last** matching resolver win, unlike `@Library`?
2. Is the "Global Trusted Pipeline Libraries" page gated by `ADMINISTER`? It depends on a core default that was not
   read.
3. Is `@Library` honoured in untrusted-library source? The decorator applies to every main-shell compilation
   `[inferred]`, but this was not tested.
4. What are the **exact** rejected signatures for interface-heavy receivers (for example `env.getEnvironment()`,
   `Jenkins.get()`)? Capture real rejections before encoding fixtures.
5. Which `Whitelist` extensions and `@Whitelisted` members do common plugins add? Needed for the versioned database.
6. Which script-security and groovy-sandbox versions does a given Jenkins release actually bundle?
7. Does a default Pipeline build run as `SYSTEM`, making restricted and ACL-approved entries inert?
8. What makes a revision trusted for multibranch (fork policy)? That lives in each SCM source implementation, which was
   not read.

## Configuration, debt and open questions

**Configuration sketch** (proposed). This extends the existing `jenkins.sharedLibraries` key rather than adding a new
one. Today's parser **requires `jar`** on each entry, so a trust-only entry needs a schema change: make `jar` optional
when `trust` is given. That change belongs to phase 4.

```json
"jenkins": {
  "profile": "current",
  "sharedLibraries": [
    { "name": "pipeline-lib", "jar": "…", "trust": "trusted" },
    { "name": "team-lib", "trust": "untrusted" }
  ],
  "loadedScripts": ["ci/common.groovy"],
  "inlineUnsandboxed": [],
  "approvedSignatures": { "import": "scriptApproval.xml" }
}
```

Configuration is intent. Findings say what they assumed.

**Technical debt in scope** (each item is handled by a PR in the [plan](#5-debt-register)):

| Item                                                               | Impact                                 | Next action / acceptance                            |
| ------------------------------------------------------------------ | -------------------------------------- | --------------------------------------------------- |
| `DefaultCpsAnalyzer` dead and inverted                             | misleads SDK users                     | deprecate first; acceptance: no non-test references |
| [#2257] CodeNarc CPS rules silent on `vars/` and 3 on Jenkinsfiles | false confidence                       | root-cause fix first                                |
| `ClassNotSerializable`, `PrintlnDebugRule` in Jenkins context      | noise                                  | drop                                                |
| [#1477] opt-in rejected                                            | docs mislead                           | fix the opt-in or the docs                          |
| No target-language gate (delivery-plan item 22)                    | accepts invalid and rejects valid code | phase 1a rules                                      |
| Evidence pinned to 4407 while the lane runs 4395                   | citation drift                         | re-pin in the oracle PRs                            |
| Lane-0 GDK probe output not committed                              | unverifiable claim                     | commit in O1b                                       |

**Open questions** (decide or retire each before the phase that needs it):

1. Do synchronous steps really work from `@NonCPS` and constructors on a controller? (decides `noncps-calls-step`)
2. `library`-step shadowing without `retriever:`: does the last match win?
3. Does `for (e in map)` fail on a real controller, as the L1 plus `IteratorHack` emulation says?
4. Durability defaults in practice (performance-optimized or maximum-survivability), which decide how often P1 bites.
5. Will the maintainers approve the lane-2 harness change (`matrix-auth`, a non-admin user, libraries, profile
   versions)?
6. Is C2 ("Method code too large") predictable cheaply enough to warn about?

**Phase 1b and phase 2 design holes** to close before their issues are filed (PR D3):

| ID | Hole                                                                                                               | Direction                                                                                                                                                    |
| -- | ------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| H1 | Candidate sets for UNKNOWN **receivers** (open world: a user, library or plugin class may declare `sort(Closure)`) | add an "unknown declarer" candidate; UNKNOWN receiver gives Hint at most                                                                                     |
| H2 | The override-set Error/Warning boundary contradicts itself; "closed world" is undefined                            | define closed world (classes in a Jenkinsfile, `load`ed script or `vars/` cannot be subclassed elsewhere); Error only for final or closed-world all-CPS sets |
| H3 | No derivation for the C6 (c) wrapper list                                                                          | scan translated bodies in the `groovy-cps` jar for Closure-wrapping constructions; a versioned data product; one L1 case per entry                           |
| H4 | The provenance table lacks a default row                                                                           | default UNKNOWN; a literal returned from a same-file CPS method is an INFERRED positive; flow-insensitive locals                                             |
| H5 | Target-JDK member data has no source; the C4 sandbox-INSENSITIVE claim is runtime-`[inferred]`                     | generate JDK member data per profile JDK; C4 Errors in SANDBOXED files need L2 runs on the existing harness                                                  |

## PR-by-PR delivery plan

**What this plan covers.** Filing the phase-1a work, landing this design as a `kb/` note (this PR, **D1**), and deciding
the placement of the lane-2 trust-matrix oracle in **D4** (the oracle itself is built only after that decision).

Constraints:

- plan PR by PR;
- avoid scope creep and stay iterative;
- make each later phase a design follow-up;
- finish prework before building, and do not build on a pile of tech debt;
- address every known item.

Sources: this design and the [invariant catalog](JENKINS_PIPELINE_INVARIANTS.md); gvy
[CONTRIBUTING](../CONTRIBUTING.md#open-a-pull-request) ("a new feature program names the foundation issues it depends on
… and does not start on a concept those issues are still consolidating"); foundation epic [#2385] as of 2026-12-16.

> [!NOTE]
>
> PR IDs below (D1, P1, O1a, K1, R1, E1, and so on) name **planned pull requests**. `R1`–`R5` are rule PRs, not review
> findings. A PR ID is a plan label, not an issue number. Phases (0a, 0b, 1a, 1b, 2–5) are defined in the
> [phase table](#phases). **The ledger below is authoritative** where the dependency map and the ledger differ.

### 1. Sequencing principles

1. **Foundation before features.** The phase-1b and phase-2 rules need call-receiver types and member facts. [#2385] is
   consolidating exactly those concepts into one implementation: [#2406] (receiver resolution) and [#2405] (member
   model). Phases 1b and 2 therefore **build on #2405 and #2406**. It must not ship a tenth receiver resolver. Phase 1a
   needs only syntax and regions, so it can proceed on primitives that have already landed ([#2391] coordinates, [#2401]
   hierarchy helpers, [#2403] class names), plus F1 ([#2394]) and F2 ([#2396]), which are open foundation issues
   scheduled as prework before K1.
2. **Debt PRs come before the PRs that build on them**, and each debt PR stays its own PR. No debt rides along inside a
   feature PR.
3. **One concept per PR.** Each PR gets an independent review of its final diff, applicable CI, and a squash merge.
4. **Every later phase starts with a design PR** in `kb/`, reviewed adversarially. Implementation issues for that phase
   are filed only after its design merges.
5. **New rules ship disabled by default.** A separate PR enables them only after the false-positive gates (O6) pass.
6. **No private material in public gvy.** That excludes local paths, private repositories and host names. Lane-2
   placement is decided in its own design PR (D4).

### 2. Dependency map

```mermaid
flowchart TB
  D1["D1 docs(kb): invariants + design + this plan"]
  subgraph prework["Prework: debt and foundation (no new features)"]
    P1a["P1a #2257 spike"]
    P1b["P1b fix or retire<br/>CodeNarc CPS rules"]
    P2["P2 drop ClassNotSerializable<br/>(Jenkins CodeNarc profile)"]
    P3["P3 drop PrintlnDebugRule<br/>(Jenkins builtin context)"]
    P4["P4 deprecate DefaultCpsAnalyzer"]
    P5["P5 #1477 Jenkins profile opt-in"]
    F1["F1 #2394 typed document versions"]
    F2["F2 #2396 injected strategy lists"]
    P6["P6 Jenkins default imports"]
  end
  subgraph design0["Design PRs"]
    D2["D2 home of the Jenkins analysis core"]
    O0["O0 oracle tooling + corpus layout"]
  end
  subgraph oracle["Oracle tooling (test-only, not shipped)"]
    O1a["O1a oracle tooling, gate + CI job (controls only)"]
    O1b["O1b lane 0 + release-notes seed"]
    O2["O2 lane 1a + C6 self-check"]
    O3["O3 lane 1b IteratorHack"]
    O4["O4 lane 1c sandbox-compile parity"]
    O5["O5 corpus import (review cases)"]
    O6["O6 held-out + real-world gates"]
  end
  K1["K1 JenkinsAnalysisContext + provider + region classifier (rules off)"]
  subgraph r1a["Phase 1a rules (default off)"]
    R1["R1 lang-syntax"]
    R2["R2 lang-var-call"]
    R3["R3 lang-valid-on-jenkins"]
    R4["R4 cps-unsupported"]
    R5["R5 cps-ast-transform"]
  end
  E1["E1 enable phase-1a by default"]
  subgraph later["Design follow-ups (each opens its phase)"]
    D3["D3 phase-1b and phase-2 design on #2405/#2406 (H1-H5)"]
    D4["D4 lane-2 placement + trust matrix"]
    D5["D5 phase 3 taint/persistence"]
    D6["D6 phase 4 trust + sandbox data"]
    D7["D7 phase 5 DSL rules + Declarative"]
  end
  D1 --> P1a & P3 & P4 & P5 & D2 & O0 & D4
  P1a --> P1b & P2
  O0 --> O1a
  O1a --> O1b & O2 & O6
  O2 --> O3 & O4
  O1b & O3 & O4 --> O5
  F1 & F2 & D2 & P6 --> K1
  K1 --> R1 & R3 & R4 & R5
  R1 --> R2
  O1b --> R1 & R2 & R3
  O2 --> R2
  O2 & O4 --> R4 & R5
  O5 & O6 & R1 & R2 & R3 & R4 & R5 --> E1
  F2405["#2405 member model"] & F2406["#2406 receiver resolution"] --> D3
  D4 --> D3
```

Text equivalent:

- **D1** comes first.
- **Prework and the design PRs** (P1a, P3 to P6, D2, O0, D4) run in parallel. P1b and P2 follow P1a, because they change
  the baseline that P1a records.
- **The oracle lanes** build on O0: O1a first, because it lands the shared tooling, gate and CI job; then O1b, O2 and
  O6; O3 and O4 after O2; O5 after O1b–O4.
- **K1** (the analysis skeleton) needs F1, F2, D2 and P6.
- **Phase-1a rules** need K1 plus their oracle lanes.
- **E1** enables them after the O6 gates pass and the imported review cases (O5) pass for every enabled rule.
- **Phases 1b and 2** wait for foundation issues #2405 and #2406 and for their design PR, D3 (which also needs D4).
- **Where the map and the ledger differ, the ledger is authoritative.**

### 3. PR ledger

Size uses gvy's labels. "Issue" means an existing issue, or a new one to file.

#### 3.1 Design and documentation

| ID | PR title                                                                                             | Scope                                                                                                                                                                                                                                                                                                                                             | Depends on                      | Acceptance                                                                                                       | Out of scope             |
| -- | ---------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------- | ---------------------------------------------------------------------------------------------------------------- | ------------------------ |
| D1 | `docs(kb): record Jenkins CPS and sandbox invariants and the checks design`                          | `kb/JENKINS_PIPELINE_INVARIANTS.md`, `kb/JENKINS_CPS_SANDBOX_CHECKS.md` (design plus this plan), a `kb/README.md` link, and a cross-reference from delivery-plan item 22. Public-safe                                                                                                                                                             | none                            | dprint and link checks pass; REUSE passes; independent review; executed vs `[src]` vs `[inferred]` stays visible | code; oracle tooling     |
| D2 | `docs(kb): decide the home of the Jenkins analysis core`                                             | Apply [module boundaries](MODULE_BOUNDARIES.md) ("create a project only when a consumer can drop a dependency…"). Options: a new pure project vs a package in an existing pure module, or a package in `:jenkins` (chosen). Record the dependency rule for [#2390]'s architecture tests                                                           | D1                              | decision recorded with the dependency rule; architecture-test rule specified                                     | creating the module (K1) |
| O0 | `docs(kb): design the Jenkins oracle tooling and corpus layout`                                      | Lane 0/1 shape: a Gradle test-only project vs scripts. Fetching pinned jars through the existing dependency verification and the network-policy contract. CI placement. `case.toml` schema with per-context outcomes. Agree the layout with the [#2335]/[#2349] corpus                                                                            | D1                              | the design names repositories, checksums, CI job and schema; it is reviewed                                      | implementation           |
| D3 | `docs(kb): design phase-1b and phase-2 call and type checks on the single resolver and member model` | Closes H1–H5 and covers the phase-1b call-resolution rules plus the phase-2 rules (`gdk-missing` with GDK 2.4.21 in completion and hover, `closure-case`, `noncps-forwards-closure`, `java-callback` Error). Uses #2406's sealed receiver result and #2405's member model (GDK 2.4.21 becomes a member provenance) instead of a private simulator | #2405, #2406 merged; D4 decided | adversarial review: no blockers                                                                                  | implementation           |
| D4 | `docs(kb): decide lane-2 placement and the trust-matrix oracle`                                      | Decision 1 below. Covers the trust matrix (sandboxed Jenkinsfile, admin-approved inline, trusted global library, untrusted folder library), non-admin user, durability, restart, real log text, profile versions (Current 2.580.2, Legacy 2.479.3)                                                                                                | D1                              | decision and runner contract recorded                                                                            | implementation           |
| D5 | `docs(kb): design the persistence (taint) checks`                                                    | P1–P5, blocking-step metadata, durability context                                                                                                                                                                                                                                                                                                 | D3                              | reviewed                                                                                                         | implementation           |
| D6 | `docs(kb): design the trust model and sandbox signature checks`                                      | S1–S7, configuration (`jenkins.sharedLibraries[].trust`, `jar` optional), approvals import, data products                                                                                                                                                                                                                                         | D3, D4                          | reviewed                                                                                                         | implementation           |
| D7 | `docs(kb): design the Jenkins DSL rules and Declarative structure checks`                            | J1–J8, C9                                                                                                                                                                                                                                                                                                                                         | D6                              | reviewed                                                                                                         | implementation           |

#### 3.2 Prework: debt and foundation

| ID  | PR title                                                                 | Scope                                                                                                                                               | Depends on | Acceptance                                                                                         | Issue                       |
| --- | ------------------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------- | ---------- | -------------------------------------------------------------------------------------------------- | --------------------------- |
| P1a | `test(codenarc): find why the Jenkins CPS rules stay silent`             | Spike plus findings comment on [#2257]. Determine type-info needs, the `vars/` path, and the resolver. Decide between fixing and retiring each rule | none       | written root cause per rule; decision recorded on #2257                                            | [#2257]                     |
| P1b | `fix(codenarc): …` or `refactor(codenarc): retire …`                     | One PR per decided outcome, flipping the FIXMEs in `JenkinsCpsRulesFireTest`                                                                        | P1a        | the test asserts the decided behavior on Jenkinsfiles and `vars/`                                  | [#2257]                     |
| P2  | `fix(codenarc): drop ClassNotSerializable from the Jenkins profile`      | CPS adds `Serializable` itself (`CpsTransformer` :154)                                                                                              | P1a        | rule explicitly excluded from the imported ruleset; a test asserts it is absent; rationale cited   | new                         |
| P3  | `fix(diagnostics): stop reporting println in Jenkins files`              | Remove `PrintlnDebugRule` from the JENKINS context (`BuiltinRules.kt`)                                                                              | none       | test: no finding in a Jenkinsfile; still reported elsewhere                                        | new                         |
| P4  | `refactor(parser): deprecate DefaultCpsAnalyzer`                         | `parser/core` is published, so deprecate with a pointer to this design; removal waits for the next breaking release                                 | none       | `@Deprecated` with a replacement note; README updated                                              | new (removal under [#2397]) |
| P5  | `fix(codenarc): accept the documented Jenkins profile opt-in`            | Existing bug: docs promise an opt-in that the interpreter rejects. Fix the opt-in, or correct the docs                                              | none       | test of the documented snippet                                                                     | [#1477]                     |
| F1  | `refactor(compilation): type document versions and generations`          | Foundation; K1 needs typed content identity                                                                                                         | none       | per [#2394]                                                                                        | [#2394]                     |
| F2  | `refactor(lsp): inject immutable strategy lists`                         | Foundation; K1 registers through the injected lists, not ad-hoc wiring                                                                              | none       | per [#2396]                                                                                        | [#2396]                     |
| P6  | `feat(jenkins): compile Jenkins files with the Pipeline default imports` | Add `com.cloudbees.groovy.cps.*`, `hudson.model.*`, `jenkins.model.*` to the Jenkins compile configuration and the request fingerprint              | none       | test: `@NonCPS` and `Result` resolve the way Jenkins resolves them; cache keys include the imports | new                         |

#### 3.3 Oracle tooling (test-only, never shipped in the server)

| ID  | PR title                                                                                           | Scope                                                                                                                                                                                                                                                            | Depends on | Acceptance                                                                                                                                                                                                                                                                                                                                |
| --- | -------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| O1a | `test(jenkins-oracle): add the oracle tooling, corpus gate and CI job`                             | The shared [oracle tooling](JENKINS_ORACLE_TOOLING.md): `tools/jenkins_cps_oracle`, lane locks and fetch, the `tests/corpus` layout, the `case.toml`/`suite.toml` validator, the gate, the `jenkins-cps-oracle` CI job, and the L0 driver with its controls only | O0         | CI job green on controls; the injected faults (value, exception, missing lane, mismatched profile, hand-edited file) fail the gate without editing `case.toml` or `suite.toml`; regenerated observations are byte-identical; the L0 misconfiguration regression (a Groovy 4 jar gives `invalid`) proves the first controls in CI can fail |
| O1b | `test(jenkins-oracle): add the Groovy 2.4.21 compile oracle seeded from the 3.0/4.0 release notes` | One case per syntax addition, plus negatives, on `groovy-all` 2.4.21                                                                                                                                                                                             | O1a        | `oracle.json` generated, never hand-written                                                                                                                                                                                                                                                                                               |
| O2  | `test(jenkins-oracle): add the groovy-cps differential oracle with its self-check`                 | The lane-1a driver inside `Continuable.categories`; its self-check is the C6 controls; values first-class. Runs each profile's `groovy-cps` from the lane lock (4403 current, 4165 legacy) and records the self-check (control) result in every observation      | O1a        | the gate fails when categories are removed (a regression test of the harness itself)                                                                                                                                                                                                                                                      |
| O3  | `test(jenkins-oracle): emulate the IteratorHack category`                                          | From lock-version sources with correct REUSE/MIT attribution                                                                                                                                                                                                     | O2         | shim controls pass; `TreeSet` and `for (e in map)` recorded as unshimmed                                                                                                                                                                                                                                                                  |
| O4  | `test(jenkins-oracle): check sandbox-transformer compile parity`                                   | Compile every C1 and L5 case with `SandboxCpsTransformer` as well                                                                                                                                                                                                | O2         | per-case parity table in `oracle.json`                                                                                                                                                                                                                                                                                                    |
| O5  | `test(jenkins-oracle): import the review cases into the corpus`                                    | The about 190 reviewer-run cases, with observed outcomes. Expectations are imported once from the reviewers' records, never from this repository's lane output                                                                                                   | O1b–O4     | the import supplies reviewed expectations; the lanes write observations; plain-also-fails marked                                                                                                                                                                                                                                          |
| O6  | `test(jenkins): add held-out and pinned real-world corpora with error budgets`                     | A held-out set written blind (`tests/corpus/jenkins-heldout/`); at least 50 kLOC, licence-reviewed and SHA-pinned (`tests/corpus/jenkins-realworld/`); at most 0.1 Error/kLOC, at most 1 Warning/kLOC                                                            | O1a        | the gate fails on an injected false positive; licence ledger committed                                                                                                                                                                                                                                                                    |

#### 3.4 Analysis skeleton and phase-1a rules

| ID | PR title                                                                       | Scope                                                                                                                                                                                                                                                                                                                      | Depends on            | Acceptance                                                                                                                                                                                        |
| -- | ------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| K1 | `feat(jenkins): add the Jenkins diagnostics provider and analysis context`     | Package `jenkins.analysis` in `:jenkins` per D2, with its package-scoped import ban and boundary rules J2 and J3. `JenkinsAnalysisContext` carries AST phase, stub flags, typed content identity (F1), role (library-root rules, JenkinsPipelineUnit exclusion) and the region classifier. Registered via F2. **No rules** | F1, F2, D2, P6        | findings are dropped on content mismatch; the region classifier passes the C3 cases; the package-scoped import ban rejects a seeded forbidden import; `testModuleBoundaries` holds with J2 and J3 |
| R1 | `feat(jenkins): report Groovy 3+ syntax that Jenkins Groovy 2.4 rejects`       | `jenkins-lang-syntax`, including source-text checks for try-with-resources, `.5` and multi-variable `for`; `===`/`!==`; quick fixes                                                                                                                                                                                        | K1, O1b               | every L1/L1a construct has a positive case; look-alikes stay silent                                                                                                                               |
| R2 | `feat(jenkins): flag var locals that Jenkins parses as a method call`          | Position-aware; suppressed when a callable named `var` is in scope. Unresolved callable availability is capped at Warning                                                                                                                                                                                                  | R1, O1b, O2           | L0 plus L1-runtime cases                                                                                                                                                                          |
| R3 | `feat(jenkins): downgrade the non-final switch default error in Jenkins files` | Content-hash join; never claims whole-file validity                                                                                                                                                                                                                                                                        | K1, O1b               | cases for a non-final `default` alone and with a later lambda                                                                                                                                     |
| R4 | `feat(jenkins): report CPS compile errors in CPS regions`                      | `synchronized`, spread call, the map and list limits                                                                                                                                                                                                                                                                       | K1, O2, O4            | L1 plus L1c-parity cases; NON_CPS negatives                                                                                                                                                       |
| R5 | `feat(jenkins): report AST transforms that break CPS compilation`              | `@ToString`, `@Canonical`, `@Immutable`, and class-level `@CompileStatic` on a class with CPS methods                                                                                                                                                                                                                      | K1, O2, O4            | positives and the working forms as negatives                                                                                                                                                      |
| E1 | `feat(jenkins): enable the phase-1a checks by default`                         | Flip the defaults                                                                                                                                                                                                                                                                                                          | O5; O6 green on R1–R5 | budgets met; zero unexplained Error false positives; an evidence manifest per rule                                                                                                                |

### 4. Decisions

1. **Lane-2 placement** (D4).
   - **Recommendation:** a small public runner in gvy's oracle tooling. It reuses the proven design of an existing
     maintainer-local Jenkins harness: a checksummed WAR and plugin lock, loopback only, authentication required. That
     way every lane-2 result is reproducible by contributors.
   - **What flips it:** if maintaining a Jenkins runner in public gvy is unwanted, keep the runner external and commit
     only its evidence with provenance. Contributors then cannot reproduce lane 2.
2. **New rules default off until O6** (E1).
   - **Recommendation:** yes.
   - **What flips it:** nothing for Error rules; a Warning-only rule could ship on earlier.
3. **`DefaultCpsAnalyzer`: deprecate, not delete** (P4).
   - **Recommendation:** deprecate, because `parser/core` has `maven-publish`.
   - **What flips it:** if `parser/core` has never been published to a public repository, delete it in P4 instead.

### 5. Debt register

Every known item, its disposition, and where it is handled:

| Debt                                                    | Disposition                                                                                                                                                               |
| ------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| CodeNarc CPS rules silent ([#2257])                     | P1a, then P1b                                                                                                                                                             |
| `ClassNotSerializable` noise                            | P2                                                                                                                                                                        |
| `PrintlnDebugRule` in Jenkins                           | P3                                                                                                                                                                        |
| `DefaultCpsAnalyzer` dead and inverted                  | P4 now; removal under [#2397]                                                                                                                                             |
| Documented opt-in rejected ([#1477])                    | P5                                                                                                                                                                        |
| Untyped document versions ([#2394])                     | F1, before K1                                                                                                                                                             |
| Ad-hoc strategy wiring ([#2396])                        | F2, before K1                                                                                                                                                             |
| Jenkins default imports missing                         | P6                                                                                                                                                                        |
| No target-language gate (delivery-plan item 22)         | R1–R3                                                                                                                                                                     |
| Evidence pinned to 4407 while the lane runs 4395        | O1b/O2 provenance (lock-version sources)                                                                                                                                  |
| Lane-0 GDK probe output not committed                   | O1b                                                                                                                                                                       |
| Receiver and member duplication                         | **not ours to fork**: [#2406] and [#2405] (foundation) gate D3                                                                                                            |
| AST helper extensions ([#2407], [#2386]/[#2387] guards) | new code adds no foreign-type extensions; Jenkins AST logic lives as members of the analysis types. Residual: until #2407 lands, K1 uses the existing helper home (#2401) |
| `UserMetadataLoader` unused ([#1491])                   | adjacent, not touched; already tracked                                                                                                                                    |
| Framework ruleset mappings ([#2331])                    | adjacent, not touched; already tracked                                                                                                                                    |

### 6. Critical path and parallelism

| Wave | PRs                                                                 |
| ---- | ------------------------------------------------------------------- |
| 1    | D1                                                                  |
| 2    | P1a, P3, P4, P5, F1, F2, P6, D2, O0, D4 (independent of each other) |
| 3    | O1a, P1b, P2                                                        |
| 4    | K1, O1b, O2, O6                                                     |
| 5    | R1, R3, O3, O4                                                      |
| 6    | R2, R4, R5, O5                                                      |
| 7    | E1                                                                  |

- **Phases 1b and 2** start when #2405 and #2406 land (D3).
- **Critical path:** D1, then (F1, F2, D2, P6 in parallel), then K1, R1, R2, E1, with O0, O1a, O2, O4, then R4, R5 and
  O5 in parallel. Both chains now fill all 7 waves with **no slack**: a slip in any PR on either chain delays E1.
- **No duration forecast** until wave 2 shows the observed review and CI cycle time.

## Review history

The invariant catalog and this design went through **four rounds of independent adversarial review**: an evidence audit
of the catalog's claims and an attack on the design, repeated until no open findings remained. All blockers and major
findings were resolved. Round by round, the findings were generic classes of error rather than isolated slips:

- claims stated more broadly than their evidence (for example a rule keyed on a name where behavior is per overload, or
  per annotation);
- missing negative controls and context (trusted versus sandboxed) for outcomes that differ between them;
- a language gate that assumed a Groovy 2.4 parser could be embedded, replaced by a differential oracle;
- severity rules that could contradict each other, collapsed into the single policy above;
- citation drift between the executed library version and the source revision read.

The final round found no blockers or majors; its remaining minor wording and severity-label items were fixed in place.
Phase 1a is cleared to plan. Phase 1b still needs its own design pass (H1–H5) and review. The reviewers' own test cases
are not in this repository; the oracle PR O5 imports them as corpus cases with observed outcomes.

A fifth review, by a reviewer from a different model provider, then read this design, the catalog and gvy's existing
Jenkins code. Its accepted design findings are fixed in place here: the oracle no longer overwrites expectations,
closure provenance no longer implies a safe body, the C11 example shows the body that fails, and the P2, R2 and E1
dependencies are tightened. Its findings on later phases are recorded on their design issues (D3 [#2714], D5 [#2715], D6
[#2716], D7 [#2717]), and its confirmed code defects are filed as issues under [#2735].

[#1477]: https://github.com/albertocavalcante/gvy/issues/1477
[#1491]: https://github.com/albertocavalcante/gvy/issues/1491
[#2257]: https://github.com/albertocavalcante/gvy/issues/2257
[#2331]: https://github.com/albertocavalcante/gvy/issues/2331
[#2335]: https://github.com/albertocavalcante/gvy/issues/2335
[#2349]: https://github.com/albertocavalcante/gvy/issues/2349
[#2385]: https://github.com/albertocavalcante/gvy/issues/2385
[#2386]: https://github.com/albertocavalcante/gvy/issues/2386
[#2387]: https://github.com/albertocavalcante/gvy/issues/2387
[#2390]: https://github.com/albertocavalcante/gvy/issues/2390
[#2391]: https://github.com/albertocavalcante/gvy/issues/2391
[#2394]: https://github.com/albertocavalcante/gvy/issues/2394
[#2396]: https://github.com/albertocavalcante/gvy/issues/2396
[#2397]: https://github.com/albertocavalcante/gvy/issues/2397
[#2401]: https://github.com/albertocavalcante/gvy/issues/2401
[#2403]: https://github.com/albertocavalcante/gvy/issues/2403
[#2405]: https://github.com/albertocavalcante/gvy/issues/2405
[#2406]: https://github.com/albertocavalcante/gvy/issues/2406
[#2407]: https://github.com/albertocavalcante/gvy/issues/2407
[#2714]: https://github.com/albertocavalcante/gvy/issues/2714
[#2715]: https://github.com/albertocavalcante/gvy/issues/2715
[#2716]: https://github.com/albertocavalcante/gvy/issues/2716
[#2717]: https://github.com/albertocavalcante/gvy/issues/2717
[#2726]: https://github.com/albertocavalcante/gvy/issues/2726
[#2735]: https://github.com/albertocavalcante/gvy/issues/2735
