# What gvy should learn from Apache Groovy’s language server

**Design proposal · 12 December 2026** · [Quality Bar](../docs/quality-bar.md) ·
[Apache comparison and evaluation](https://github.com/albertocavalcante/gvy/issues/2588)

A developer can compile a project successfully and still see an unresolved call in the editor. Did the editor load the
right library? Did the compiler see the unsaved file? Did Jenkins supply the method at runtime? **gvy should tell the
developer which answer it can justify, why, and what would change it.**

Keep gvy independently releasable. Compare Apache’s engine against the same inputs before considering an optional
integration. The examples below illustrate product ideas. They establish neither shipped capabilities nor a backend
decision. The [Quality Bar](../docs/quality-bar.md) remains the roadmap.

## Why Apache built its own engine

[Apache’s proposal](https://issues.apache.org/jira/browse/GROOVY-12411) identifies a delay between changing the compiler
and getting editor feedback. A downstream server waits for a compiler artifact and then has to adopt it. Building the
language engine in the compiler tree lets both evolve in one change. Users still need a distribution containing that
change.

The
[upstream design](https://github.com/apache/groovy/blob/1d3e79c68705eab960e55d0c19265e9cbd90bdbd/subprojects/groovy-lsp/ARCHITECTURE.md)
names gvy among its influences. The
[review discussion](https://github.com/apache/groovy/pull/2936#issuecomment-5731710074) also explains the limits of
compiler evidence and why other servers adopting the engine remains a hypothesis.

| Apache’s choice                                                          | Lesson for gvy                                                                                                     |
| ------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------ |
| Build with the in-tree compiler                                          | Test upcoming language changes early while keeping existing project versions in the test matrix.                   |
| Share one engine across LSP, Console, groovysh and MCP                   | Resolve a symbol once for the same source and target. Let each consumer present the result.                        |
| Use joint compilation for Java and Groovy types                          | Test a Java return type used inside a Groovy closure before adding another type calculator.                        |
| Distinguish a bound call from an inferred candidate                      | Require stronger evidence for edits than for suggestions. A compile-time target cannot guarantee runtime dispatch. |
| Keep the first implementation free of a public extension API             | Demonstrate two real consumers, conflict resolution and lifecycle rules before freezing a public interface.        |
| Leave build dependency resolution and Jenkins descriptors to other tools | Make project import, framework evidence and recovery visible to the user.                                          |

See [the design comparison](../docs/lsp/comparison.md#apache-groovy-and-gvy-design-and-direction) for the upstream
tickets, conventional source and JAR discovery, and the distinction between merged code and a published release.

## Start with one confusing call

Suppose a Jenkinsfile contains `deployApp('production')`. A matching name in a step catalog might help completion.
Navigating to a shared library requires evidence that the active pipeline uses that library and that the source matches
its version.

**Illustrative hover when the library and source agree**

> **deployApp(String environment)**\
> Shared library · `company-pipelines@2.4.1`\
> Declaration · `vars/deployApp.groovy` → `call(String)`\
> [Go to definition] · [Show resolution details]

**When only the binary is available**, keep any signature the binary establishes. Explain that navigation needs matching
sources. **When the library itself is missing**, say which configured artifact was unavailable and offer to inspect the
project configuration. A same-named plugin step should appear as a separate candidate.

The [current Jenkins guide](../docs/user/jenkins.md) describes JAR mapping and its limits. The example is a target
experience for a verified mapping, including the case where a source path alone proves nothing.

### What evidence permits

| Evidence for this source version and target | Completion and hover                   | Navigation and rename                                                                     |
| ------------------------------------------- | -------------------------------------- | ----------------------------------------------------------------------------------------- |
| Compiler binds one declaration              | Show its signature and origin          | Navigate. Consider rename only after checking all affected uses.                          |
| Framework metadata identifies a step        | Name the plugin or library and version | Link verified documentation or matching source. Metadata alone cannot authorize a rename. |
| Receiver inferred from incomplete code      | Label the inference and show the clue  | Offer candidates separately. Withhold automatic edits.                                    |
| Name or spelling match only                 | Offer as a search result               | No declaration claim or rename.                                                           |
| Missing, conflicting or stale evidence      | Explain the missing input or conflict  | Recompute or decline. Never edit using an obsolete range.                                 |

An edit also needs a current document version, valid ranges and agreement across every affected target. If a shared
script resolves differently in Jenkins and Gradle, show both interpretations. Refuse a physical edit that would change a
different declaration in one of them.

### A workspace doctor that explains the next step

Extend the [existing status and version commands](../docs/user/reference-commands.md) with a read-only view. The
following is a proposed CLI transcript.

```text
$ gvy doctor
Workspace     payments-service
Target        Gradle main · Groovy 4.0.33 · JDK 21
Build import  Ready · 4 source sets
Java sources  Indexed
Spock         Detected in test
Jenkins       company-pipelines@2.4.1 binary available · matching sources missing
Next step     Check the configured sources JAR for this library version
```

Show the effective target separately from the server runtime. Distinguish pending, failed and deliberately disabled
imports. Reading status should never execute a build, fetch artifacts or change workspace trust. Offer those actions
separately where appropriate. Redact secrets and machine-specific paths from shareable reports.

## One analysis result across tools

The [SDK extraction plan](SDK_EXTRACTION_DELIVERY_PLAN.md) already defines the product and library boundary. This
proposed flow shows how a user question crosses it. Arrows represent requests for evidence.

```mermaid
flowchart TD
    Editor[Editor] --> LSP[LSP adapter]
    LSP --> Query[Analysis query]
    CLI[Direct CLI] --> Query
    MCP[Optional MCP adapter] --> Query
    Query --> Source[Current buffer and version]
    Query --> Project[Build target and dependencies]
    Query --> Framework[Framework metadata]
    Query --> Provider[Target-qualified semantic provider]
    Provider --> Compiler[Groovy compiler]
    Provider -. evaluation only .-> Apache[Apache engine]
```

An editor, CLI or optional MCP adapter asks the same analysis service about a particular document version and project
target. The service combines source, build and framework evidence with the selected provider’s answer. Return the
declaration identity, evidence origin, completeness and reason for uncertainty. A CLI reading disk must identify that
snapshot if it differs from an editor’s unsaved buffer.

Build on [the foundation work](https://github.com/albertocavalcante/gvy/issues/2385), especially
[member provenance](https://github.com/albertocavalcante/gvy/issues/2405),
[receiver resolution](https://github.com/albertocavalcante/gvy/issues/2406) and
[shared lookup](https://github.com/albertocavalcante/gvy/issues/2408). Keep protocol and compiler objects out of the
public result. Invalidate answers when source, target, dependencies or metadata change. A late worker response cannot
override a newer snapshot.

### Compatibility experiments

Follow the
[mixed-version contract](INCREMENTAL_REPARSE_DELIVERY_PLAN.md#recovery-and-mixed-version-implementation-contract). Test
each target independently, then open two targets in one session. These are candidate fixtures, not a support list.

| Target                           | Question to test                                                                   |
| -------------------------------- | ---------------------------------------------------------------------------------- |
| Groovy 2.4 and a Jenkins profile | Can a legacy pipeline retain its own semantics beside a newer Gradle module?       |
| Groovy 3 and 4                   | Does each target accept only the syntax and library members it actually provides?  |
| Groovy 5 and 6                   | Do generated members and type inference agree with the matching compiler?          |
| Groovy 7 development source      | Can a new parser or type-system change become a regression fixture before release? |

Compare isolated compiler workers against the current path. Measure cold startup, memory per additional target,
cancellation and restart after failure. Keep fresh syntax available when semantic analysis fails. Report an unsupported
target explicitly rather than silently substituting the host compiler.

### Framework priorities

1. **Jenkins.** Trace a step to plugin metadata or a versioned library. Explain missing sources, collisions and CPS
   restrictions. Follow [#122](https://github.com/albertocavalcante/gvy/issues/122).
2. **Spock.** Resolve data-table variables and interaction blocks against the effective test dependencies. Check
   version-sensitive diagnostics with an unresolved dependency as a negative control. Follow
   [#1211](https://github.com/albertocavalcante/gvy/issues/1211).
3. **Gradle.** Explain a DSL delegate, extension or version-catalog entry using the imported model. Compare a successful
   import with a disabled or failed one.

Defer broader Grails conventions and private enterprise DSLs until those cases demonstrate reusable rules for evidence,
precedence and invalidation.

### CLI first, optional agent integration

Candidate commands for [CLI research](CLI_DISTRIBUTION_RESEARCH.md) and [MCP evaluation](MCP_RESEARCH.md):

```text
gvy inspect src/PaymentService.groovy
gvy references PaymentService
gvy explain PaymentService.calculate
gvy check --format json
gvy workspace status
```

Start with one machine-readable explanation that works without an editor. Include ambiguous matches, missing inputs and
the source revision. Compare an agent using that CLI with one using a thin MCP adapter. Add the adapter only if it
improves task completion or reduces work while preserving the same evidence and trust boundaries.

## How to decide whether Apache should power a feature

Run [#2588](https://github.com/albertocavalcante/gvy/issues/2588) against original fixtures. Freeze the expected
declarations, permitted edits and required refusals before running gvy development and stable builds, Apache,
Groovy-Eclipse and, where practical, IntelliJ PSI. Use the matching compiler for language behavior and reviewed examples
for editor behavior. A majority vote among tools cannot establish correctness.

First hold source roots, dependencies, JDK and buffers constant. Record unavoidable compiler differences. Then repeat
with each tool’s project discovery and framework support. Publish raw counts, revisions, machine details, warm-up
conditions and cases that could not run. Separate unsupported features from incorrect answers.

| Measure                                        | Record                                                                                                     |
| ---------------------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| Correct navigation and wrong confident answers | Exact declaration hits per eligible query, wrong definitive answers and abstentions separately             |
| Edit safety                                    | Unexpected files or ranges changed, missed required edits, required refusals and post-edit compile results |
| Recovery and relevance                         | Correct answers during a fixed typing sequence and expected items in the first five suggestions            |
| Responsiveness                                 | Cold launch to first useful answer, warm p95 by method and peak memory with one and two targets            |

| Option                                | Benefit                                                | Decision rule                                                                                                                                                          |
| ------------------------------------- | ------------------------------------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Keep gvy independent                  | Control over recovery, integrations and release timing | Default while integration benefits remain unproven. Track duplicated compiler work.                                                                                    |
| Trial Apache for one semantic query   | Reuse upstream fixes                                   | Start with a read-only comparison. Require a measured improvement, compatible targets, no new unsafe edits and explicit latency and memory budgets before enabling it. |
| Replace the semantic provider broadly | Potentially reduce maintenance                         | Defer until released versions, API compatibility, trust, framework parity and rollback have been demonstrated in a separate design review.                             |

Repeat the comparison against the first published Groovy distribution containing the engine. If a trial fails, disable
the experimental provider, discard its cached answers and rerun the fixtures with the original provider. Preserve
failures as evidence for the next decision.

## Suggested order

| Priority                | Responsible scope and next decision                                                                                                                                                                                                                                                                                                                                                                            |
| ----------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| P0 · Establish evidence | Analysis and quality maintainers should connect [compiler resolution](https://github.com/albertocavalcante/gvy/issues/1547), [fixtures](https://github.com/albertocavalcante/gvy/issues/1546), [safe formatting](https://github.com/albertocavalcante/gvy/issues/1549) and [ecosystem comparisons](https://github.com/albertocavalcante/gvy/issues/1548). Start with one cross-file call and one refused edit. |
| P1 · Explain results    | Editor and framework maintainers should prototype the Jenkins hover and doctor together. Verify that changing the target or removing the library changes the explanation without leaking stale answers.                                                                                                                                                                                                        |
| P2 · Extend access      | SDK and tooling maintainers should compare CLI and agent workflows, then review the provider evidence. Keep backend selection independent of the user interface.                                                                                                                                                                                                                                               |

**Candidate product promise:** Understand the Groovy code your project actually runs. See where an answer came from,
what information is missing and when an edit would be unsafe.
