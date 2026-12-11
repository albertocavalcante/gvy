<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# Jenkins Declarative IntelliSense delivery

Approved 2026-11-14. This is the canonical execution record for the Jenkins work under the
[Quality Bar](../docs/quality-bar.md) and [#1551](https://github.com/albertocavalcante/gvy/issues/1551). The private
audit and raw evidence remain outside Git. The approved scope and gates follow; [delivery state](#delivery-state)
distinguishes drafts from verified delivery.

## Current checkpoint

The authoring baseline landed in [#2028](https://github.com/albertocavalcante/gvy/pull/2028), squash commit
`cd59df608e4d3c8722b9a5c374bee0e989643f6f`, after independent review and 35 passing checks. The three skipped jobs
matched their applicability conditions. The owned publication branch and checkout were removed after verifying the merge
on `main`; original dirty audit drafts and private evidence remain retained. The full 24-slice program is open.

The next-step foundation landings are verified below. The remaining shared-contract and editor work is open.

| Slice or correction       | Verified landing                                                        | Remaining scope                                                                                                                                                         |
| ------------------------- | ----------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 03 — Generic collections  | [#2046](https://github.com/albertocavalcante/gvy/pull/2046), `f72ea826` | Other insertion and signature forms remain in 09.                                                                                                                       |
| 04 — Snippet capabilities | [#2058](https://github.com/albertocavalcante/gvy/pull/2058), `df6bcaba` | Current-run diagnostic and coverage debt: [#2075](https://github.com/albertocavalcante/gvy/issues/2075), [#2076](https://github.com/albertocavalcante/gvy/issues/2076). |
| 02 — Locked oracle        | [#2068](https://github.com/albertocavalcante/gvy/pull/2068), `e347aa5d` | Descriptor extraction/profile loading remain 12–13; oracle results do not establish CPS, sandbox or Pipeline execution compatibility.                                   |
| Hover lifecycle fence     | [#2079](https://github.com/albertocavalcante/gvy/pull/2079), `6fdcf836` | Source producer [#2069](https://github.com/albertocavalcante/gvy/pull/2069), namespace precedence and typed integration remain open.                                    |

Each landing had independent complete-diff review, applicable publication checks, exact-run diagnostic/coverage review,
verified target containment and owned publication cleanup. The oracle and hover runs retain separately reviewed scopes
in [#2077](https://github.com/albertocavalcante/gvy/issues/2077) and
[#2078](https://github.com/albertocavalcante/gvy/issues/2078); later heads do not inherit their acceptance. Background
runtime diagnostic attribution, individual skips, conditional platform gaps and tool exceptions remain owned debt.

The shared source work is a contribution to the
[recovery and mixed-version contract](INCREMENTAL_REPARSE_DELIVERY_PLAN.md#recovery-and-mixed-version-implementation-contract),
including the incarnation fence in M2.1 and future Jenkins facts for M6.1. It does not close independent syntax,
compiler-free SDK, target/compiler qualification or mixed-context gates. The broader program remains open.

### Scripted and local-file extension

The approved scripted extension shares this program's snapshot, call-resolution and metadata contracts. Scripted
Pipeline is executable Groovy even outside `node {}`; Declarative structure and its executable escape bodies must remain
distinguishable. A name such as `stage`, `timeout` or `parallel` has one resolution per captured document, including
local shadowing, which every editor feature consumes.

| Slice | Deliverable                                                       | Dependencies and observable completion gate                                                                                                                    | State                                              |
| ----- | ----------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------- |
| S01   | Offline scripted/Declarative examples and local-input walkthrough | Saved GDSL, plugin manifest, library layout and provenance; example opens without controller access.                                                           | In progress                                        |
| S02   | Shared source-bound structure/execution/uncertainty context       | Extend 07/08; top-level scripts, helpers, wrapper closures, loops, dynamic parallel maps and `script {}` agree across features.                                | Tests being prepared                               |
| S03   | Scripted feature parity                                           | Reuse 03/04/09; completion edits, hover/signature resolution, highlighting and precise CPS/Declarative diagnostics, including #1477.                           | Open                                               |
| S04   | Explicit mapped local libraries                                   | Integrate #1954/#1955/#1958; vars overloads/members/docs and src navigation remain selected-document and actual-content bound, including unsaved edits.        | Open; context contract owned by library workstream |
| S05   | Packaged and offline walkthrough verification                     | Framed LSP and actual VS Code suggestion acceptance with the candidate server; formatting preserves the program and is idempotent; reconcile docs and cleanup. | Open                                               |

No new controller discovery, automatic Git acquisition or Pipeline execution is authorized by this extension. Saved
inputs remain useful with incomplete metadata, with limitations stated explicitly. Existing authoring fixes, including
[#2046](https://github.com/albertocavalcante/gvy/pull/2046), retain their own review and CI gates. This table records
implementation work; it does not certify the open slices.

| Evidence layer              | Executed result                                                                              | Scope / remaining gate                                                                                          |
| --------------------------- | -------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------- |
| Server JSON-RPC             | 3 tests passed, no failures/errors/skips                                                     | Actual framed client/server requests and responses correlate; complete lists contain 5, 5 and 11 items.         |
| Native checks               | Root `lintFix`, server staging and diagnostic gate passed                                    | Effective test worker: `-Xms256m -Xmx1g`, one fork; all normal commit hooks passed.                             |
| VS Code integration         | 6 tests passed on 1.146.0                                                                    | 3 provider captures plus 3 real suggest-widget acceptances; original baseline candidate hash checked.           |
| Desktop widget              | Settled blank lists and partial entry inspected                                              | Both language modes showed five parameter names in the controlled host; original noisy list was not reproduced. |
| Generic collection fix (03) | Merged #2046 after fail-first, native checks and independent publication review              | Other useful insertion/call forms remain in 09.                                                                 |
| Snippet capabilities (04)   | Merged #2058; negotiated snippets/plain text verified                                        | Run-specific debt #2075/#2076 remains open; no future-run waiver.                                               |
| Document mode (05)          | Source reviewed after lifecycle and configuration race fixes                                 | Public-protocol, editor lifecycle and grammar tests remain unexecuted.                                          |
| Typed metadata (06)         | Pre-composition native: 89 focused checks; broader 625/99/308 cases, zero failures, 14 skips | Final-head CI and its diagnostic/coverage review, then squash landing remain.                                   |
| Compatibility oracle (02)   | Merged #2068; complete locked current/legacy inputs and controls verified                    | 12–13 retain deterministic descriptor/profile gates; no runtime/CPS/sandbox claim.                              |

The verified behavior source is commit `e75a3983ae8c2cc19edd7b2530f7296543dccfdd`, based on
`71f7318e9397cc133b4172c097636be80db36c67`. Its complete diff matches the independently reviewed patch. The native run
passed all three tests in 5.357 seconds and the diagnostic verdict reports no unexpected diagnostics. The framed streams
retain the actual completion request/response ID (`2`) for each fixture. The initial JSON captures had reconstructed
fixture-name envelopes; those remain historical evidence rather than raw transport captures.

The initial native worker was configured at 4 GiB despite a requested 1 GiB profile. The corrected publication run
verified the effective 1 GiB cap and one fork at execution and in the child command. These limits do not measure peak
resident memory.

Earlier editor captures bind VS Code 1.146.0 to the candidate built from baseline `7caa1a59c`. Its server hash is
`33d42df2c5831e08f3d2782b9995a1de0733e56029b73c83d7fbee72793da23b`. With `snippetSuggestions=inline`,
`suggest.showSnippets=true` and the built-in Groovy extension present, the controlled host showed exactly
`booleanParam`, `choice`, `password`, `string` and `text` after settling in both Jenkinsfile and explicitly switched
Groovy mode. This is a scoped counterexample. G01 stays open for lifecycle/isolation and final packaged verification.
The argument response contains four definition keys and seven globals, preserving G06 leakage evidence. Accepted entry
text is a bare name, preserving G02. Current publication-head packaged tests remain part of slice 24.

<details>
<summary>Owned verification limits and temporary editor-diagnostic exception</summary>

The controlled macOS ARM64 editor runs on 2026-11-14 passed their assertions with three uncovered diagnostic cases. This
temporary exception retains those specific baseline receipts while their attribution is completed.

| Field           | Recorded limit                                                                                                                                                                     |
| --------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Scope           | The captured Code 1.146.0 baseline and trace run set, with the candidate hash above. `DEP0169` in two process categories and the repeated receipt-error fingerprint below.         |
| Owner / issue   | Editor-test harness coordinator; [#1603](https://github.com/albertocavalcante/gvy/issues/1603).                                                                                    |
| Expiry          | **2026-11-21**. Renew only with fresh evidence and independent review.                                                                                                             |
| Impact / reason | Assertions passed; the deprecation call sites and effect of receipt loading on this test environment remain unestablished. This is an attribution limit.                           |
| Next action     | Capture each deprecation process's stack and investigate the receipt-loading failure; fix the supported emitter or replace this exception with a precisely attributed disposition. |
| Closure         | Affected editor runs pass with the diagnostics resolved, or a fresh independently reviewed disposition identifies each emitter, impact, supported mitigation and expiry.           |

Observed fingerprints:

- Code Helper (Plugin) and AgentHost stderr each emitted `DEP0169` for `url.parse()`. Neither captured event includes a
  stack, so the call sites remain unknown.
- `[AgentHostCustomizationMarketplace] Unable to load session-bound SDK installation receipts { name: 'Error' }`.
  Independent source inspection located this string in installed Code's `workbench.desktop.main.js`, in the
  `getInstallations` catch around `agentHostService.listCustomizationInstallations`. Its cause remains unproven.

CI and future runs retain their normal diagnostic gates. No warning-free editor claim is made. Original infrastructure
and harness failures remain in private evidence, including the earlier reconstructed responses and 4 GiB configuration.

| Other open item            | Owner / next action                                                              | Closure gate                                                                       |
| -------------------------- | -------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------- |
| Original popup attribution | 05/24 editor integration; verify associations and accurately identify providers. | Actual lifecycle and packaged authoring matrix.                                    |
| Compatibility inputs       | 02 landed; 12 extractor owns deterministic descriptor regeneration.              | Both locked graphs retain controls; generated metadata reproduces identical bytes. |

Raw source, request and screenshot evidence stays outside Git. This exception and table record unresolved work.

</details>

The baseline CI receipts and run-specific diagnostic dispositions are recorded in
[#2028](https://github.com/albertocavalcante/gvy/pull/2028). They bind Main run `43611091127` and Extension run
`43611091004`, attempt 1, to reviewed head `73f9db3f` and tested merge `6a13ef7d`. CI/editor/action and passing-test
stdout debt remains owned under #1603 and **expires 2026-11-19**; renewal requires fresh evidence and independent
review. Exact process/launch contexts and unknown attribution are preserved in the PR; green tool summaries do not
certify all runtime warnings. That disposition covers only those runs and is separate from the local Code 1.146.0
exception above. Future publication heads retain their normal gates.

## 1. Outcome and fixed decisions

Deliver consistent completion, insertion, hover, signature help, navigation, and diagnostics across Declarative Pipeline
constructs. Close every record in the [audit closure ledger](#audit-closure-ledger) with executable evidence, including
the additional findings from planning.

The agreed scope is **offline IntelliSense, profile-file import, and an isolated development oracle**. Connecting to a
user’s controller, authentication, and remote validation commands are excluded.

Two compatibility targets will be locked:

| Profile | Jenkins core | Declarative plugin       |
| ------- | ------------ | ------------------------ |
| Current | **2.580.2**  | **2.2293.v6e7193cec599** |
| Legacy  | **2.479.3**  | **2.2265.v140e610fe9d5** |

The current core and plugin versions come from the [official download page](https://www.jenkins.io/download/) and
[plugin catalogue](https://plugins.jenkins.io/pipeline-model-definition/). The legacy plugin’s
[release POM](https://github.com/jenkinsci/pipeline-model-definition-plugin/blob/140e610fe9d5290e5efbb75c6da39cfb18ac7c7d/pom.xml)
declares Jenkins 2.479.3.

The schema’s existing `2.2214.v00573e73ddf1` provenance could not be resolved through the checked upstream tag or Maven
release path. It must not become an oracle input.

Other fixed decisions:

- Keep the native Groovy parser. Add a shared Declarative view over its captured source snapshot.
- Reuse the existing `jenkinsfile` language ID.
- Keep language intelligence in the server and editor presentation in the extension.
- Generate descriptor metadata in isolated development tooling; never execute workspace plugin code inside the LSP.
- Preserve explicit user settings. Do not silently change file associations or suppress snippets globally.
- Treat profile provenance, syntax confidence, and controller availability as separate facts.
- Ship early correctness fixes as their gates pass; do not wait for all 24 PRs.

## 2. Shared contracts and compatibility rules

### Domain and feature boundaries

The `jenkins` module owns the pure Declarative model, metadata, binding rules, and symbol resolution. The `gls` module
owns snapshot capture, the Groovy-AST adapter, LSP positions, edits, cancellation, and feature orchestration. The
existing extractor owns fetching, descriptor execution, generation, and the external oracle.

Introduce these minimum shared contracts:

| Contract                 | Required behavior                                                                                                                            |
| ------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------- |
| `DeclarativeDocument`    | Immutable source identity, UTF-16 ranges, construct roles, ancestry, sibling declarations, and recovery confidence.                          |
| `CompletionSite`         | Distinguishes structural statements, entry names, argument keys, expressions, literal values, members, Groovy bodies, and unknown positions. |
| `ResolvedJenkinsCall`    | Resolved, ambiguous, or unknown; includes namespace, binding model, call forms, documentation, provenance, and availability.                 |
| `JenkinsMetadataProfile` | Versioned descriptor graph with exact core/plugin inputs, aliases, parameter shapes, contexts, cardinality, and artifact hashes.             |

Resolution must distinguish, for example:

- `parameters { string(...) }`
- `withCredentials([string(...)])`
- `options { timeout(...) }`
- `steps { timeout(...) { ... } }`

Completion, hover, signature help, and diagnostics must consume the same resolution result. Local methods, variables,
and shared-library declarations retain their shadowing behavior.

Requiredness and availability need explicit unknown states. An unknown value must never become an invented optional
parameter or a claim that a plugin is absent.

### Configuration and precedence

Add flat server settings `jenkins.metadata.profile` and `jenkins.metadata.profileFile`, exposed with the extension’s
existing `groovy.` prefix.

Selection order:

1. Explicit profile file.
2. Explicit bundled profile ID.
3. Bundled current profile, visibly identified as the assumed fallback.

Metadata precedence:

1. Explicit user metadata overrides, within the matching namespace and labelled as overrides.
2. Selected descriptor profile.
3. Static discovery for otherwise unknown symbols.
4. Curated fallback metadata.

Parsed GDSL may add callables and globals without degrading known descriptor signatures.

Existing plugin configuration continues to constrain fallback catalogues. A complete imported manifest owns its
profile’s plugin graph. Contradictory **explicit versions** produce a configuration error; omitted versions remain
unknown. Preserve disabled-versus-absent information when supplied.

Profile loading must work without a plugins file and must not invoke the plugin downloader. Do not activate dormant
configuration-discovery paths incidentally.

Imports are data-only JSON, limited to 16 MiB and depth 64, with no executable content or remote references. Reject
unsupported schema major versions. An invalid replacement retains the exact last-good profile, marked stale with its
digest and error; an invalid first import uses a visibly identified bundled fallback.

Add a read-only `groovy/jenkinsContext` request exposing effective mode, selected profile identity, provenance, and
readiness. The extension uses it for per-document status, without per-keystroke requests.

### Snapshot and mode rules

Mode precedence is explicit enable/disable configuration, then the client’s `jenkinsfile` language ID, then existing
filename detection.

Preserve the language ID through document changes and reset it correctly on close/reopen. Derived state must be keyed by
document incarnation, version/content identity, effective configuration, profile generation, and classpath context. Each
request uses one consistent snapshot.

## 3. PR sequence

Dependencies below refer to PR numbers in this plan.

### Wave A — Establish evidence and ship independent fixes

| PR                                                                  | Change                                                                                                                                                                                                             | Dependencies and completion gate                                                                                                                                                                                                                                  |
| ------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **01 — Establish Declarative authoring regressions**                | Create the canonical delivery record, reconcile the audit’s provenance correction, and add representative server/editor fixtures. Capture raw LSP results separately from the actual suggest widget.               | **None.** Reproduce confirmed defects on the base. Inferred defects become reproduced failures or documented counterexamples. Any repository-supported expected failure has an owning issue and is removed by its fix.                                            |
| **02 — Pin compatibility inputs and build the oracle**              | Lock both complete transitive plugin graphs, core artifacts, tool inputs, versions, and hashes. Establish isolated upstream parser/validator execution and known accepted/rejected cases.                          | **01.** Both graphs boot and validate their controls. Dependency minimums and hashes are verified. Explicit oracle requests fail when inputs are unavailable. Runs use unique non-root resources, loopback binding, explicit heap limits, and cleanup on failure. |
| **03 — Fix generic collection snippets**                            | Correct generic lists/maps, fully qualified names, nested generics, arrays, primitives, wrappers, and unknown-type handling. Keep legal string-form `choices` support.                                             | **01.** Fail-first cases prove `List<String>` receives a collection scaffold. Existing primitive and raw-container behavior remains correct.                                                                                                                      |
| **04 — Negotiate snippet capabilities**                             | Honor omitted, false, and true LSP `snippetSupport`. Render valid plain-text alternatives through structured insertion templates.                                                                                  | **01.** Every affected completion path handles both `insertText` and `textEdit` correctly. Clients without snippet support receive no placeholder syntax.                                                                                                         |
| **05 — Preserve Jenkins document mode and verify editor isolation** | Carry language ID through document lifecycle; support untitled Jenkins documents; exercise existing associations and selectors. Offer an explicit switch action when a detected Jenkins document uses Groovy mode. | **01.** Actual editor tests cover associations, explicit overrides, switching, reopen, grammar, and LSP activation. Built-in Groovy snippets are isolated in Jenkinsfile mode; unrelated providers are accurately attributed.                                     |

### Wave B — Establish one semantic path for IntelliSense

| PR                                                              | Change                                                                                                                                                                                                                                                                         | Dependencies and completion gate                                                                                                                                                                                                                                  |
| --------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **06 — Preserve typed metadata and provenance**                 | Separate executable steps, nested Describables, directive entries, options, conditions, agents, tools, triggers, and globals. Preserve positional arguments, return types, value domains, block support, contexts, aliases, and unknown states. Add adapters for current data. | **01.** Round trips preserve these fields. Legacy inputs remain readable. Credentials-binding `string` no longer enters the executable-step catalogue merely because its name is known.                                                                           |
| **07 — Derive snapshot-bound Declarative context**              | Build the immutable document view and completion-site classifier. Reuse existing UTF-16 conversion utilities. Add bounded recovery for incomplete source.                                                                                                                      | **06.** Tests cover ancestry, sibling state, argument roles, Groovy escape bodies, malformed input, CRLF/bare CR, astral characters, cancellation, and stale snapshots.                                                                                           |
| **08 — Unify contextual call resolution and hover**             | Route directive-key completion, method hover, and parameter-key hover through the shared resolver. Preserve local/shared-library shadowing and unresolved dynamic calls.                                                                                                       | **06, 07.** Parameter-definition and credential-binding `string` display the appropriate model. Nested unrelated calls remain unrelated. Ambiguous calls do not acquire invented signatures.                                                                      |
| **09 — Insert useful calls and provide Jenkins signature help** | Generate required arguments, tab stops, legal call forms, and descriptor-aware named-argument signatures. Integrate signature help with accepted calls in VS Code through the thin presentation layer.                                                                         | **03, 04, 08.** Blank/partial entry names, existing parentheses, command syntax, optional arguments, and commas produce correct edits. Active-parameter help agrees with hover and completion. Unknown metadata falls back safely without duplicate signatures.   |
| **10 — Filter candidates by site and structure**                | Separate key, value, literal, member, and structural candidates. Use placement, sibling cardinality, and execution-body exclusivity.                                                                                                                                           | **07, 08.** Complete-list assertions cover every site. Already-present singleton sections disappear appropriately, while editing their existing declaration and adding repeatable entries still work. Groovy expression completion remains available where legal. |
| **11 — Index declared parameters and environment variables**    | Index literal declarations from unsaved snapshots; provide scoped members, types, hover, and definition links.                                                                                                                                                                 | **07, 08.** Root build parameters inform `params`; pipeline/stage environment declarations inform scoped `env`. Edits, removal, shadowing, duplicate/dynamic names, and cross-stage visibility remain correct. Environment values retain string semantics.        |

### Wave C — Replace static assumptions with reproducible profiles

| PR                                                      | Change                                                                                                                                                                                                                                                              | Dependencies and completion gate                                                                                                                                                                                                                                    |
| ------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **12 — Extract complete Declarative descriptor graphs** | Extend the existing extractor to obtain parameter definitions, agents, conditions, options, triggers, tools, steps, nested Describables, globals, aliases, and binding forms. Keep structural rules as explicit versioned tables checked against upstream behavior. | **02, 06.** Extraction is deterministic. A small fixture plugin adds a parameter, condition, and agent without editing curated JSON. Descriptor names differing from class names are correct. Unsupported static discoveries remain unknown.                        |
| **13 — Load profiles and offline imports consistently** | Implement profile selection, schema migration, precedence, all-catalogue filtering, atomic reload, status reporting, and legacy metadata integration. Remove the plugins-file dependency from metadata loading.                                                     | **08, 12.** Metadata-only configuration works with no plugin downloads. Test both targets, conflicting explicit versions, missing versions, disabled plugins, invalid/oversized imports, unknown schema versions, concurrent reloads, and exact last-good identity. |

“Verified extraction” means verified against the locked inputs. It does not mean those plugins were observed on the
user’s controller.

### Wave D — Complete each Declarative authoring surface

| PR                                                  | Change                                                                                                                                                             | Dependencies and completion gate                                                                                                                                                                                                 |
| --------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **14 — Complete legal agent forms**                 | Model inline zero-argument agents, value-taking agents, and block agents. Add positive node-agent child completion and profile-specific Docker/Kubernetes support. | **09, 10, 13.** Valid inserted forms pass the oracle. `node` offers its legal options. Unsupported forms and unavailable profile capabilities are handled accurately.                                                            |
| **15 — Apply option scope and wrapper eligibility** | Distinguish pipeline, stage, and matrix option contexts using descriptor information. Support eligible wrapper steps without treating every step as an option.     | **10, 13.** Exact candidate sets match both locked targets; parameter help and hover use the same eligible model.                                                                                                                |
| **16 — Complete typed `when` conditions**           | Add condition argument schemas, values, aliases, flags, and child cardinality. Separate outer flags, combinators, and expression bodies.                           | **09, 10, 13.** `beforeAgent`/`beforeInput`/`beforeOptions` stay at the outer container. `not`, `allOf`, and `anyOf` enforce their verified rules. Condition keys and values complete; expression bodies retain Groovy behavior. |
| **17 — Model Declarative libraries**                | Add `lib` entries, insertion, hover, and structural handling. Preserve existing `@Library` resolution and scripted library calls.                                  | **09, 10, 13.** `libraries` offers its legal entries without a generic step catalogue. Accepted examples validate, and shared-library navigation regressions pass.                                                               |
| **18 — Complete input and descriptor-entry bodies** | Finish nested input parameters, triggers, and tools using generated models. Connect stage-input declarations to their verified stage-scoped environment exposure.  | **09, 10, 11, 13.** Nested parameter definitions resolve correctly. Input parameters do not become root `params` entries. Tool names and other controller-specific values remain unknown unless supplied as data.                |
| **19 — Complete parallel and matrix authoring**     | Add containing-stage `failFast` for both parallel and matrix execution; finish axes, exclusions, contextual `notValues`, and legal nesting candidates.             | **10, 13.** Positive and negative cases match the oracle. `failFast` is not inserted inside matrix configuration, and remains distinct from scripted parallel arguments and `parallelsAlwaysFailFast`.                           |

Each DSL PR must include complete candidate-set, insertion, hover/signature where applicable, and accepted/rejected
upstream cases.

### Wave E — Close validation, recovery, and delivery gaps

| PR                                                                 | Change                                                                                                                                                                                                                                            | Dependencies and completion gate                                                                                                                                                                                                              |
| ------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **20 — Validate Declarative structure**                            | Extend the AST-based stage rule into shared-model validation for required sections, legal placements, singleton cardinality, duplicate constructs where upstream rejects them, execution bodies, agents, conditions, input, and matrix structure. | **14–19.** Every rule has independent accepted/rejected fixtures, stable diagnostic codes, and correct ranges. Scripted pipelines and Groovy escape bodies avoid Declarative false positives.                                                 |
| **21 — Complete values and validate argument binding**             | Add editing support inside existing value literals and validate known argument names, requiredness, supported literal types, and binding forms.                                                                                                   | **09, 13, 20.** Booleans, enums, collections, quoting, escaping, nested Describables, and existing keys behave correctly. Dynamic expressions and unknown models do not produce speculative errors.                                           |
| **22 — Gate target-language compatibility**                        | Establish a feature ledger against both exact target compilers/converters. Add local incompatibility diagnostics only for syntax whose target rejection is proven.                                                                                | **02, 13, 20.** Fixtures demonstrate relevant differences between gvy’s Groovy parser and target Jenkins parsing. Support claims distinguish local parsing, Declarative validation, CPS/sandbox behavior, and execution.                      |
| **23 — Complete recovery, concurrency, and performance hardening** | Sweep incremental edits, profile changes, reopen, cancellation, cache eviction, and large/recovered documents. Remove redundant scans and obsolete recovery paths.                                                                                | **09–22.** No stale edits/results cross source or profile generations. Closed documents and retired profiles release state. Fixed workloads report cold/warm latency and memory without repeatable regressions attributable to the new model. |
| **24 — Verify regeneration, packaged IntelliSense, and closure**   | Wire reproducible regeneration and upstream drift detection into CI; exercise the packaged extension; reconcile design notes and issue status; remove superseded feature paths.                                                                   | **All earlier PRs.** Locked inputs reproduce identical metadata. Drift creates a reviewable change. Packaged editor tests prove the complete authoring flow. Every audit record has a passing proof or documented disconfirmation.            |

## 4. Verification and merge discipline

Each behavior-changing PR follows fail-first development: prove the regression against its actual base, implement the
fix, and verify the final publication head.

Use three complementary layers:

- **Pure and server tests:** exact candidate sets, namespaces, insertion edits, binding rules, diagnostics,
  source/profile identity, and capability negotiation.
- **Real VS Code tests:** actual suggest-widget contents and accepted text, plus hover/signature behavior and document
  language lifecycle. Provider API results alone are insufficient for the screenshot regression.
- **Independent Jenkins oracle:** generated output and handwritten positive/negative fixtures checked against both
  locked environments. Expected results must not be generated by gvy’s candidate parser.

The final matrix includes:

- Parameter definitions versus credential bindings; root and stage input parameters.
- Blank/partial names, keys, expressions, literals, members, nested maps/calls, and command syntax.
- All agent forms, option scopes, conditions/combinators, post bodies, libraries, tools, triggers, parallel, and matrix.
- Unsaved declarations, removal, shadowing, ambiguous/dynamic names, and scoped visibility.
- Incomplete syntax, strings/comments/interpolation, Unicode positions, line endings, rapid edits, cancellation, and
  reopen.
- Profile selection, import failure, plugin changes, schema migration, fallback identity, and offline startup.
- Clients with snippet support omitted, disabled, and enabled.

Ordinary tests remain offline. Oracle execution is an explicit development gate and never executes fixture Pipelines.

Run repository-required lint and applicable checks. Use `build-slot --` for heavy builds, one Gradle build at a time,
and one oracle environment at a time. Shell changes receive ShellCheck and shfmt. CI changes retain verified SHA pins
and exact version comments.

Every PR receives independent complete-diff review. State-sensitive PRs—especially snapshot handling and profile
reload—receive higher-effort review. Merge only the reviewed head with all applicable checks satisfied, then verify the
squash commit and clean up the owned branch/worktree.

## 5. Integration, rollout, and finish line

Use one coordinator, at most two implementers on independent paths, and an independent reviewer. Terra at medium effort
is the default for implementation and routine review; use Luna for bounded inventories and mechanical work, and
stronger/high-effort review for unresolved state or compatibility issues. Heavy validation remains serialized.

The main dependency paths are:

- **Immediate fixes:** 01 → 03/04/05.
- **Shared IntelliSense:** 06 → 07 → 08 → 09/10/11.
- **Metadata:** 02 + 06 → 12 → 13.
- **DSL coverage:** 09/10/13 → 14–19 → 20–22.
- **Final closure:** 23 → 24.

Correctness fixes become default behavior when their gates pass. Internal adapters preserve behavior during migration;
they must not produce duplicate candidates or conflicting feature answers. Revert a failing slice without changing user
configuration.

Track delivery through one canonical task plan linked to the existing quality track and relevant issues, including
**#607, #516, #588, and #1461**. Keep raw private evidence outside Git. Reconcile stale design claims instead of
creating a competing roadmap.

The program is complete when:

- All **G01–G25** records have executable closure or documented disconfirmation.
- Snippet-capability handling, metadata-only loading, and unverifiable schema provenance are also resolved.
- Both compatibility profiles pass their declared conformance suites.
- The packaged extension demonstrates the screenshot workflow and subsequent parameter authoring.
- No relevant expected failure, unowned exception, or missing required check is hidden by a completion claim.
- All changes are reviewed, merged, verified, and cleaned up.

Unknown controller configuration, arbitrary plugin runtime behavior, and full Pipeline execution remain explicitly
outside the offline support claim.

## Delivery state

Baseline: `7caa1a59c2e619a23ea163cebcfa2348749ec5e1`. The current checkpoint separates executed evidence from
publication and feature closure. Native work moved to an isolated Air checkout because the Mini's canonical Gradle home
resolves to the nearly full T9 volume. No implementation gate is closed by writing this record.

The coordinator owns integration, publication-head validation, independent review, merge verification and cleanup. Each
row's next action is to implement its change and satisfy the completion gate in section 3 after its dependencies.

| Slice | Responsible scope                | State                               | Evidence / next action                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| ----- | -------------------------------- | ----------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 01    | Server/editor tests; coordinator | Merged                              | #2028 / `cd59df608`; reviewed head, CI, merge and owned publication cleanup verified.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| 02    | Extractor/oracle                 | Merged                              | #2068 / `e347aa5d`; both locked environments and controls verified. Descriptor/profile work remains 12–13.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| 03    | Completion insertion             | Merged                              | #2046 / `f72ea826`; generic collection correction reviewed, validated and landed.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| 04    | LSP capability negotiation       | Merged                              | #2058 / `df6bcaba`; snippet capability behavior verified. Exact-run diagnostic/coverage debt #2075/#2076 remains open.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| 05    | Document lifecycle/editor        | Draft                               | Preserve language ID and test actual editor isolation.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| 06    | Jenkins metadata                 | Review rework published; CI pending | Pre-composition native snapshot: Jenkins 625 total (613 passed, 12 skipped); GDSL 99 passed; GLS selection 308 total (306 passed, 2 skipped); 89 focused checks passed. Review rework (an unattributed legacy record joins the sole evidenced record of its namespace, stated projection-drop reasons, #2085 rationale) postdates that snapshot and relies on CI. The preserved count-inventory failure and owned warning/coverage gaps are recorded in [#2087](https://github.com/albertocavalcante/gvy/issues/2087) and [#2088](https://github.com/albertocavalcante/gvy/issues/2088). Final-head CI remains open. |
| 07    | Declarative syntax view          | Draft #2069                         | Snapshot repair #2079 / `6fdcf836` merged. Source-bound context, namespace precedence and merged typed catalogue integration remain.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| 08    | Shared resolution/hover          | Pending                             | Context-qualified calls with shadowing.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| 09    | Insertion/signature help         | Pending                             | Required arguments and accepted-call signatures.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| 10    | Completion sites                 | Pending                             | Exact candidate sets, siblings and cardinality.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
| 11    | Declaration index                | Pending                             | Unsaved scoped params/env members and navigation.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| 12    | Descriptor extraction            | Pending                             | Deterministic graphs and custom fixture plugin.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
| 13    | Offline profile loading          | Pending                             | Atomic reload, precedence and exact last-good identity.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| 14    | Agents                           | Pending                             | All legal forms, including node child options.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| 15    | Options                          | Pending                             | Pipeline/stage/matrix scopes and eligible wrappers.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| 16    | Conditions                       | Pending                             | Typed arguments, outer flags and child cardinality.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| 17    | Libraries                        | Pending                             | lib entries and preserved shared-library navigation.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| 18    | Input/entries                    | Pending                             | Scoped input parameters, triggers and tools.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| 19    | Parallel/matrix                  | Pending                             | Containing-stage failFast and axis/exclusion structure.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| 20    | Structure diagnostics            | Pending                             | Independent positive/negative cases and stable codes/ranges.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| 21    | Values/binding                   | Pending                             | Literal edits and conservative known-model validation.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| 22    | Target language                  | Pending                             | Both exact compilers/converters; no execution claims.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| 23    | Recovery/performance             | Pending                             | Generations, cancellation, eviction and measured workloads.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| 24    | Regeneration/package closure     | Pending                             | Deterministic regeneration, actual packaged flow and audit closure.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |

## Audit closure ledger

The audit recorded source findings separately from executable reproductions. All records remain open until passing proof
or a measured counterexample is linked here. The named slices own the next action and acceptance criteria in section 3;
private source snapshots establish provenance, not passing behavior.

| Record     | Impact                          | Owning slices | Current evidence / next action                                                                                                            |
| ---------- | ------------------------------- | ------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| G01        | Editor snippet pollution        | 01, 05, 24    | Controlled-host widget/acceptance captured; original noisy list not reproduced. Preserve that limit through 05/24.                        |
| G02        | Bare descriptor-entry insertion | 01, 09        | Real provider/widget acceptance captures bare names for blank and partial sites; 09 owns useful call insertion.                           |
| G03        | Quoted generic collections      | 01, 03        | Closed for the reproduced generic collection defect by reviewed/validated #2046 / `f72ea826`. Other call insertion remains G02/09.        |
| G04        | Context-insensitive hover       | 01, 08        | Reproduce parameter-definition versus credentials-binding string.                                                                         |
| G05        | Missing Jenkins signature path  | 01, 09        | Measure actual signature results before asserting absence.                                                                                |
| G06        | Key/value candidate leakage     | 01, 07, 10    | Assert entire lists at keys, expressions and nested calls.                                                                                |
| G07        | Existing literal editing        | 01, 21        | Reproduce edits inside existing quoted values.                                                                                            |
| G08        | Declaration-aware params/env    | 01, 11        | Measure unsaved declarations, edits and scope.                                                                                            |
| G09        | Static schema/version selection | 02, 12, 13    | Existing provenance is unverified; never use as oracle input.                                                                             |
| G10        | Placement not enforced          | 07, 10, 20    | Test ancestor roles and illegal placement.                                                                                                |
| G11        | Singleton/exclusive siblings    | 07, 10, 20    | Test suppression while preserving existing-node editing.                                                                                  |
| G12        | Option scope                    | 12, 15        | Compare exact eligible sets against both locked targets.                                                                                  |
| G13        | Agent forms/node children       | 14            | Positive child candidates and oracle-accepted inserted forms.                                                                             |
| G14        | When flags/combinators          | 16            | Outer flags and verified child counts.                                                                                                    |
| G15        | Typed condition arguments       | 12, 16        | Descriptor schemas, aliases and literal values.                                                                                           |
| G16        | Declarative failFast            | 19            | Containing-stage parallel and matrix controls.                                                                                            |
| G17        | Libraries body                  | 17            | Proper lib entry set and accepted insertion.                                                                                              |
| G18        | Declarative dynamic discovery   | 12            | Fixture plugin adds parameter, condition and agent.                                                                                       |
| G19        | Partial plugin filtering        | 13            | All catalogues, disabled/absent/unknown states.                                                                                           |
| G20        | Static scanner guesses          | 06, 12        | Differing descriptor function/class/Symbol control.                                                                                       |
| G21        | Flattened rich metadata         | 06            | Round-trip shape/provenance and consumer tests.                                                                                           |
| G22        | Limited semantic diagnostics    | 20, 21        | Independent accepted/rejected rules; script escape controls.                                                                              |
| G23        | Separate recovery model         | 07, 23        | Snapshot-bound malformed/Unicode/line-ending cases.                                                                                       |
| G24        | Target-language compatibility   | 02, 22        | Exact target rejection before local diagnostics.                                                                                          |
| G25        | End-to-end proof gaps           | 01, 24        | Protocol, actual widget and accepted text captured for initial sites; oracle/full packaged matrix remain open.                            |
| Additional | Snippet capabilities            | 04            | Closed by reviewed/validated #2058 / `df6bcaba`; omitted/false support receives plain insertion and edits, true support retains snippets. |
| Additional | Metadata-only loading           | 13            | No plugins-file/download dependency.                                                                                                      |
| Additional | Unverifiable schema provenance  | 01, 02, 12    | Curated schema is not verified extraction; replace only with locked evidence.                                                             |

## Provenance correction

The curated schema records `2.2214.v00573e73ddf1`. The audit could not resolve this exact version through the checked
upstream tag or Maven release path. The earlier automation proposal also used an unverified `2.2277.v00573e73ddf1`
example and a speculative version matrix. Neither establishes compatibility. The approved current/legacy inputs above
are fixed inputs to verify and lock in 02. The upstream AST JSON schema describes interchange, not the complete Groovy
DSL or runtime descriptor graph. Static scanning stays a bounded fallback; isolated descriptor execution belongs in the
existing extractor.
