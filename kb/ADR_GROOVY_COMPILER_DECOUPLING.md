<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# ADR: Decoupling gvy from the Bundled Groovy Compiler AST (Groovy 2.4–6)

**Status:** Accepted · **Date:** 2026-12-19 · **Tracking Epic:**
[#2880](https://github.com/albertocavalcante/gvy/issues/2880) · **Baseline Commit:** `b48421cb9`

## Context and Problem

gvy currently bundles a single Groovy compiler (`org.apache.groovy:groovy:4.0.33`) inside the language-server JAR and
imports compiler AST, phase, and lexer classes directly throughout the server and core analysis libraries.

Measured at `b48421cb9` across all 982 main Kotlin/Java source files in 44 Gradle modules:

- **247 main files** import `org.codehaus.groovy.*` (**1,566 import statements**); **12 main files** import
  `org.apache.groovy.*` (**26 imports**); **16 main files** import `groovy.lang.*` (**20 imports**); and **2 main
  files** import `groovy.transform.*` (**4 imports**)—**1,616 Groovy-related main imports** in total across 257 files.
- Outside the two compiler adapter modules (`:parser:native` and `:semantics-native`), **182 main files** carry
  **1,086** `org.codehaus.groovy.*` imports and **20** `org.apache.groovy.*` imports—led by `:gls` (130 files / 666
  imports), `:semantics:core` (14 files / 138 imports), and `:parser:core`'s six converter files (6 of 154 files / 100
  imports).
- By concern: AST traversal accounts for 962 main imports (60%), type/symbol inspection 452 (28%), compilation phases
  and control 75 (5%), parsing/lexing 39 (2%), diagnostics/errors 39 (2%), and transforms/classloading/other 49 (3%).

Real Groovy workspaces span **Groovy 2.4 through Groovy 6**—frequently within the same developer workstation or
multi-root workspace (e.g., a Jenkins Pipeline / shared library on Groovy 2.4 alongside a Gradle 9 / Grails 7 app on
Groovy 4 or a modern app on Groovy 5/6). Hard-coding one bundled Groovy 4 compiler in the LSP JAR fails across four
dimensions:

1. **Syntax & grammar divergence:** Groovy 4 rejects Groovy 5/6 syntax (`instanceof` pattern variables, `val`, `*rest`
   destructuring, `async`/`await`, `import module`) and accepts syntax invalid on Groovy 2.4/3 (records, sealed types,
   switch expressions).
2. **Same-package binary collision:** Core AST and compiler classes (`org.codehaus.groovy.ast.*`,
   `org.codehaus.groovy.control.*`, `groovy.lang.*`) kept their `org.codehaus.groovy` package names across Groovy 2.4–6
   for binary/transform compatibility, even after Maven coordinates moved to `org.apache.groovy` in Groovy 4. Multiple
   Groovy major versions cannot coexist on one flat classpath.
3. **Incompatible JDK floors:** Groovy 2.4 targets JDK 6–8, Groovy 3–4 target JDK 8+, Groovy 5 requires JDK 11+ runtime
   (JDK 17+ build), and Groovy 6 requires JDK 17+ runtime.
4. **Cold broken-buffer recovery:** Groovy 2.4–5 compilers abort without a `ModuleNode` on routine mid-typing syntax
   errors (such as `OrderStatus.`). While Groovy 6 adds optional Parrot error-recovery mode (`GROOVY-9192`), relying on
   a single host compiler still couples syntax availability to compiler version and classpath health.

### Verified Groovy 2.4–6 Factual Matrix

| Version | Maven `groupId`       | Parser Engine                                                             | Package & Ecosystem Changes                                                                                                                                                                                                        | Min Runtime JDK (Build JDK)    | License                 | Notable Grammar / AST Deltas                                                                                                                                                                                                                                              |
| ------- | --------------------- | ------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------ | ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **2.4** | `org.codehaus.groovy` | ANTLR2 only                                                               | Classic `groovy.util.*`, `org.codehaus.groovy.*`. Still bundled by Jenkins core (`groovy-all:2.4.21`).                                                                                                                             | JDK 6–8                        | Apache-2.0 (2.4.4+ ASF) | Traits, closures; no lambdas, method refs, `do-while`, try-with-resources, or `var`.                                                                                                                                                                                      |
| **3.0** | `org.codehaus.groovy` | Parrot (ANTLR4) default; ANTLR2 optional fallback                         | Transitional JPMS duplicates added (`groovy.xml.*`, `groovy.ant.*`, `groovy.test.*`) alongside `groovy.util.*`. New parser in `org.apache.groovy.parser.antlr4`. Used by Gradle 7 & 8.                                             | JDK 8 (JDK 9+)                 | Apache-2.0              | Java-style lambdas, method refs, `do-while`, try-with-resources, `var`, `?[]`, `!in`/`!instanceof`, `{1,2,3}` array init.                                                                                                                                                 |
| **4.0** | `org.apache.groovy`   | Parrot (ANTLR4) only; **ANTLR2 removed**                                  | Maven `groupId` moved to `org.apache.groovy`. Legacy JPMS split-package duplicates removed; core AST stayed in `org.codehaus.groovy.ast.*`; new tools under `org.apache.groovy.ast.tools.*`. Invokedynamic-only. Used by Gradle 9. | JDK 8 (JDK 16+)                | Apache-2.0              | `switch` expressions, `record`, `sealed`/`permits`, GINQ, TOML, POJO; JavaBeans `is`-getter for boxed `Boolean` removed.                                                                                                                                                  |
| **5.0** | `org.apache.groovy`   | Parrot (ANTLR4)                                                           | Same `org.apache.groovy` coords & `org.codehaus.groovy.ast.*` core AST; 350+ GDK methods; `File`/`Path` falsy when missing; `Iterator.findIndexValues` returns `Iterator`.                                                         | JDK 11 (JDK 17+); tested 11–25 | Apache-2.0              | Pattern matching `instanceof`, JEP-512 compact source files & instance `main`, native interface `default`/`private`/`static` methods, `@OperatorRename`, property annotations copied to backing field.                                                                    |
| **6.0** | `org.apache.groovy`   | Parrot (ANTLR4 4.13.x) + optional **error-recovery mode** (`GROOVY-9192`) | Same `org.apache.groovy` coords & `org.codehaus.groovy.ast.*` core AST; GraalVM hidden classes & indy AOT link mode; tolerance-aware STC visitor errors.                                                                           | JDK 17; tested 17–27           | Apache-2.0              | `val` contextual keyword (GEP-16), `*rest` & map-key multi-assignment destructuring (GEP-20), compound assignment overloading (GEP-15), `async`/`await`/`for await`/`yield return`/`AsyncScope`, `import module`, negated `!instanceof` flow scoping, intersection casts. |

### How Other Ecosystem Tools Handle Multi-Version Groovy/Java

| Tool                                  | Model                                                                                                                                                                                | Strength                                                                                                   | Limit Relevant to gvy                                                                                                                   |
| ------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ---------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| **IntelliJ Groovy Plugin**            | Handwritten compiler-independent lexer, parser & PSI; module SDK/libraries supply classpath metadata; GDSL for dynamic DSLs.                                                         | Full broken-buffer recovery and version-aware editor UX independent of `groovyc`.                          | Heavy platform coupling; PSI does not execute every historical compiler transform identically.                                          |
| **Prominic `groovy-language-server`** | Directly embeds one Groovy compiler (`CompilationUnit`/`Phases`) and walks `org.codehaus.groovy.ast.*`.                                                                              | Small code footprint.                                                                                      | Same single-version coupling and broken-buffer collapse gvy is solving.                                                                 |
| **Eclipse `groovy-eclipse`**          | Patched Eclipse JDT (`ecj`) bridged via `GroovyCompilationUnitDeclaration`, paired with per-version `groovy-eclipse-batch` compiler bundles.                                         | Deep joint Java/Groovy compilation across Groovy 2.4–5.                                                    | Maintaining forked JDT patches and per-version compiler builds is high overhead and tied to Eclipse/Equinox.                            |
| **Gradle Groovy/Kotlin DSL Tooling**  | Embeds one Groovy per Gradle major (Gradle 7/8 = Groovy 3, Gradle 9 = Groovy 4); isolates build-script compilation from target project toolchains (`GroovyCompile.groovyClasspath`). | Cleanly separates tool runtime from project compiler classpath.                                            | Tooling API inspects configured models; it does not provide an error-tolerant IDE syntax tree.                                          |
| **JavaParser**                        | Own grammar + strongly typed AST + pluggable `TypeSolver` chain independent of `javac`.                                                                                              | Clean library API usable without a compiler on the classpath; direct inspiration for gvy's `:parser:core`. | Pure AST/type-solver model needs an explicit syntax frontend (not a wrapper around the host compiler) to achieve compiler independence. |
| **Metals (Scala)**                    | One LSP host routes multiple workspace roots and per-target presentation compilers by build target/version.                                                                          | Proves one LSP session can coordinate incompatible compiler versions concurrently.                         | Shared-file ranking picks one target; in-process classloading still assumes compatible JVM floors.                                      |

## Evaluation of `:parser:core` (Decision for #2421)

**Decision: Keep, decouple, and strengthen `:parser:core`. Do not delete it.**

Source inspection at `b48421cb9` refutes the claim that `:parser:core` is dead or inseparably tied to the compiler:

- **148 of 154 main Kotlin files (96.1%)** in `:parser:core` have **zero** `org.codehaus.groovy` imports.
- Its `TypeSolver` / `CombinedTypeSolver` / `ReflectionTypeSolver` / `JarTypeSolver` / `LeastUpperBoundLogic` and
  Groovydoc/AST visualization code are already consumed in production by `:gls`, `:semantics-native`, `:indexer:core`,
  `:viz:ast-model`, and `:viz:desktop`.
- Its compiler coupling is confined to **6 files** (`GroovyParser.kt` and five `internal/*Converter.kt` files), yet
  `parser/core/build.gradle.kts` currently declares `api(libs.groovy.core)` and exposes
  `GroovyParser.convertFromNative(ModuleNode)` publicly.

What `:parser:core` needs next (tracked in [#2884](https://github.com/albertocavalcante/gvy/issues/2884), resolving
[#2421](https://github.com/albertocavalcante/gvy/issues/2421)):

1. **Extract the 6 compiler-bridge files** into a dedicated bridge module (or `:parser:native`) so `:parser:core` drops
   `api(libs.groovy.core)` completely and becomes genuinely compiler-free at compile and runtime.
2. **Harden the tree contract (audit H18–H20):** seal `Node`/`Expression`/`Statement`, replace mutable child lists and
   `.toList()` copies with immutable constructor-backed children, align positions with `:source`'s UTF-16 `Span`, add
   explicit `ErrorNode` and `UnsupportedNode` types so lossy conversion/recovery is visible, and add
   `GroovyLanguageLevel.GROOVY_6_0`.
3. **Back it with a real compiler-free, error-tolerant parser frontend** (governed by the M4.1–M4.4 corpus evaluation in
   [INCREMENTAL_REPARSE_DELIVERY_PLAN.md](INCREMENTAL_REPARSE_DELIVERY_PLAN.md), comparing `groovy-parser-go` vs a
   bounded Kotlin-native frontend on the same corpus before choosing one production grammar).
4. **Decouple binary type solving from host classloading:** migrate `ReflectionTypeSolver` usages to ASM-backed
   `:jvm-metadata:facts` so project classes are never loaded or initialized in the LSP JVM (#2532, #2598).

## Strategy Options Considered

| Option                                                                                 | Summary                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | Effort                   | Risk                                                                                                                                                                                                  | Verdict                                                                                                                                         |
| -------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------- |
| **(a) Full own CST/AST in `:parser:core` + per-version isolated classloader adapters** | `:parser:core` is the sole LSP model; native adapters load project Groovy in an isolated `URLClassLoader` and convert everything into core AST.                                                                                                                                                                                                                                                                                                                                                     | Very High                | High: full AST-to-core conversion for STC/closure delegation is heavy; in-process `URLClassLoader` alone cannot bridge incompatible JDK floors (Groovy 2.4 vs 6) or static `MetaClassRegistry` leaks. | **Not chosen as a monolith** — right long-term syntax foundation, but in-process classloading alone is insufficient for JDK 8 vs 17+ isolation. |
| **(b) Stable internal port/facade over native AST + per-version adapter modules**      | Define a neutral facade in `:parser:api` and compile version-specific adapter modules (`g24`, `g3`, `g4`, `g5`, `g6`).                                                                                                                                                                                                                                                                                                                                                                              | Medium                   | Medium–High: keeps semantic fidelity, but leaves cold broken-buffer recovery broken on Groovy 2.4–5, duplicates adapter maintenance across 5 versions, and abandons the compiler-free library goal.   | **Not chosen alone** — good semantic adapter pattern, insufficient for tolerant syntax features.                                                |
| **(c) Hybrid Strangler (Recommended)**                                                 | **Tier 1 (Syntax):** compiler-free `:parser:api` port + hardened `:parser:core` tolerant CST/AST for folding, selection, outline, syntactic tokens, comments, and incremental reparse. **Tier 2 (Semantics):** detached fact contracts in `:parser:api` / `:semantics:core` backed by **isolated per-version compiler realms** (child-first classloader when JDK-compatible and proven clean; supervised child JVM worker processes over `WorkerProtocol` when JDK floors or isolation require it). | Incremental (staged PRs) | Low–Medium: every PR ships behind a build-enforced boundary ratchet without a rewrite branch; syntax recovery and multi-version compiler isolation progress independently.                            | **Chosen**                                                                                                                                      |

## Decision

Adopt **Option (c) — Hybrid Strangler** with immediate build-time enforcement:

```mermaid
flowchart TD
    LSP["gls LSP Handlers & Providers (zero org.codehaus / org.apache.groovy)"] --> SYN_PORT[":parser:api Syntax Ports (DocumentFoldingFacts, Outline, Tokens)"]
    LSP --> SEM_PORT[":semantics:core Detached Semantic Facts & Queries"]
    SYN_PORT --> CORE[":parser:core Owned Compiler-Free CST/AST + Tolerant Frontend"]
    SYN_PORT -. "transitional parity" .-> NATIVE_ADAPTER[":parser:native Compiler Adapter"]
    SEM_PORT --> REALM["Per-Target Compiler Realm Router (M1/M2/M5)"]
    REALM --> CL["Isolated ClassLoader Realm (same-JDK compatible)"]
    REALM --> PROC["Supervised Worker JVM (Groovy 2.4/3/5/6 + target JDK)"]
    REALM --> FACTS[":jvm-metadata:facts (ASM bytecode, zero host classloading)"]
    CL --> NATIVE_ADAPTER
    PROC --> NATIVE_ADAPTER
```

_Note: Diagram shows the target architecture. At `b48421cb9`, `:parser:native` supplies both syntax and semantic facts
while `:parser:core` supplies `TypeSolver`, Groovydoc, and AST visualization; the first compiler-free folding port slice
is tracked in [#2882](https://github.com/albertocavalcante/gvy/issues/2882) and multi-version worker realms in
[#2887](https://github.com/albertocavalcante/gvy/issues/2887)._

### Mandatory Rules (Planned in #2881, implemented in #2893)

1. **No new compiler imports outside adapters:** Once [#2881](https://github.com/albertocavalcante/gvy/issues/2881)
   ([#2893](https://github.com/albertocavalcante/gvy/pull/2893)) lands, custom detekt rule `GroovyCompilerImport`
   (`tools/detekt-rules`) forbids `org.codehaus.groovy.*` and `org.apache.groovy.*` imports and qualified references
   everywhere outside `:parser:native`, `:semantics-native`, and test/benchmark sources. `groovy.lang.*`,
   `groovy.transform.*`, and shaded `groovyjarjar*` imports are intentionally outside `#2881`'s first syntactic pass;
   once each compiler-free module drops its Groovy dependency (`#2884`, `#2886`), `gradle/module-boundaries.gradle.kts`
   forbids Groovy compiler coordinates at compile and runtime, preventing all compiler-facing types (including
   `groovy.lang.GroovyClassLoader`) from crossing the boundary.
2. **Baselines only ratchet down:** Under [#2881](https://github.com/albertocavalcante/gvy/issues/2881)
   ([#2893](https://github.com/albertocavalcante/gvy/pull/2893)), existing non-adapter violations are recorded in
   per-module `detekt-baseline.xml` files (projected baseline counts below), and `tools/ci/detekt-gvy-guard.test.mjs`
   pins the rule active, pins its excludes, forbids unsanctioned `@Suppress`, and enforces per-module baseline ceilings
   so counts can only decrease.
3. **New features go through compiler-free ports:** Any new LSP feature or refactor in `:gls` must consume `:parser:api`
   or `:semantics:core` value contracts rather than raw `ModuleNode` / `ClassNode` / `Phases`.
4. **Honest version reporting:** Until per-target compiler realms land (#2887), mismatches between a target's declared
   Groovy version and the loaded analysis compiler remain explicitly surfaced (#2348) rather than hidden behind a silent
   `>=1.0.0` fallback.

## Migration Roadmap (Ship Iteratively)

| Phase                                                              | Tracking Issue                                                | Concrete Deliverable                                                                                                                                                                                        | Ratchet Effect                                                                                                                                    |
| ------------------------------------------------------------------ | ------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------- |
| **1. Enforce boundary**                                            | [#2881](https://github.com/albertocavalcante/gvy/issues/2881) | `GroovyCompilerImport` detekt rule + per-module baselines + CI ratchet guard                                                                                                                                | Blocks all new `org.codehaus.groovy` / `org.apache.groovy` imports outside adapters                                                               |
| **2. First vertical slice**                                        | [#2882](https://github.com/albertocavalcante/gvy/issues/2882) | `DocumentFoldingFacts` in `:parser:api`, implemented by `:parser:native` and `:parser:core`; `gls/providers/folding` decoupled                                                                              | `providers/folding` drops to 0 compiler imports (-10 baseline entries in `:gls`)                                                                  |
| **3. Record ADR**                                                  | [#2883](https://github.com/albertocavalcante/gvy/issues/2883) | This ADR; resolves direction question in [#2421](https://github.com/albertocavalcante/gvy/issues/2421)                                                                                                      | Aligns #2385, #2324, and M0–M8 contracts                                                                                                          |
| **4. Decouple `:parser:core`**                                     | [#2884](https://github.com/albertocavalcante/gvy/issues/2884) | Extract 6 converter files, drop `api(libs.groovy.core)`, seal AST + `ErrorNode` + Groovy 6 level                                                                                                            | `:parser:core` drops to 0 compiler uses (-108 baseline entries: 100 imports + 8 qualified refs); guarded in `module-boundaries.gradle.kts`        |
| **5. Remaining syntax tier**                                       | [#2885](https://github.com/albertocavalcante/gvy/issues/2885) | Migrate selection ranges, document symbols/outline (M4.5), and base syntactic tokens (M4.6) to `:parser:api`                                                                                                | Eliminates compiler imports across all syntax-only providers in `:gls`                                                                            |
| **6. Detach `:parser:api`, `:semantics:core`, `:diagnostics:api`** | [#2886](https://github.com/albertocavalcante/gvy/issues/2886) | Move `AnalysisCompilerPolicy` and compiler helpers out of `:parser:api` (dropping `compileOnly(libs.groovy.core)`), move AST builders into `:semantics-native`, move `CompilationAccessor` off `ModuleNode` | `:parser:api`, `:semantics:core`, `:diagnostics:api` become 100% compiler-free (-175 baseline entries); guarded in `module-boundaries.gradle.kts` |
| **7. Isolated multi-version realms**                               | [#2887](https://github.com/albertocavalcante/gvy/issues/2887) | Per-target compiler evidence (#2073), detached `WorkerProtocol` (M5.1), isolated classloader & supervised worker JVMs (M5.2–M5.4), ASM facts                                                                | Concurrent Groovy 2.4–6 workspaces analyzed with their own compiler and JDK                                                                       |

## Consequences

- **Positive:** Lock-in stops growing once [#2881](https://github.com/albertocavalcante/gvy/issues/2881)
  ([#2893](https://github.com/albertocavalcante/gvy/pull/2893)) lands its CI-enforced lint boundary; `:parser:core`
  gains a concrete production role instead of languishing or being deleted; syntax features can run without a Groovy
  compiler and survive broken buffers; multi-version Groovy 2.4–6 support lands behind stable ports without breaking
  existing LSP features.
- **Trade-offs:** Maintaining transitional adapters during the strangler period adds small boundary DTOs (such as
  `DocumentFoldingFacts`) and requires discipline to burn baselines down as providers migrate. Supervised worker JVMs
  carry process/RSS overhead that must be bounded with lazy admission and idle eviction (M5.4).

## References

- Tracking epic: [#2880](https://github.com/albertocavalcante/gvy/issues/2880) (sub-issues #2881–#2887)
- Recovery and mixed-version contract: [INCREMENTAL_REPARSE_DELIVERY_PLAN.md](INCREMENTAL_REPARSE_DELIVERY_PLAN.md)
- Module boundaries and Gradle checks: [MODULE_BOUNDARIES.md](MODULE_BOUNDARIES.md)
- SDK extraction plan: [SDK_EXTRACTION_DELIVERY_PLAN.md](SDK_EXTRACTION_DELIVERY_PLAN.md)
- Modernization audit (RFC-3a, H18–H20): [MODERNIZATION_AUDIT_2026-11.md](MODERNIZATION_AUDIT_2026-11.md)
- Related issues: #622, #2073, #2324, #2333, #2348, #2369, #2385, #2390, #2421, #2532, #2598
