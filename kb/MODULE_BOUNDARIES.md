# A simpler module structure for gvy

**Planning snapshot · 12 December 2026 ·
[1a0ec554](https://github.com/albertocavalcante/gvy/tree/1a0ec554462bde7cd255aeccf14498625cec5726)**

A consumer of gvy’s JUnit adapter also gets gvy’s Spock adapter at runtime. The dependency runs through the shared
testing contract. This is a useful first classpath test. Changing the dependency itself must wait for the SDK
prerequisites below.

**Proposal.** Keep the existing Gradle projects during the initial cleanup. Put framework adapters on equal footing,
retire redundant code paths and test the dependency rules. Create a project only when a consumer can drop a dependency
or a lifecycle needs independent tests. The [Quality Bar](../docs/quality-bar.md) and the
[SDK delivery plan](SDK_EXTRACTION_DELIVERY_PLAN.md) govern implementation.

## Checks in lint

Run `./gradlew :checkModuleBoundaries --info` to see direct declarations and exercise the regression cases. On shared
machines with `build-slot` installed, prefix the command with `build-slot --`. The
[Gradle check](../gradle/module-boundaries.gradle.kts) follows direct and indirect paths. A failure shows each
configuration along the path and identifies the permitted direction.

| Owner    | Rule                                                                                                                                                                             |
| -------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Build    | Main project dependencies must be acyclic.                                                                                                                                       |
| Analysis | Keep `:parser:native` out of `:semantics:core`. Share parser contracts through `:parser:api`.                                                                                    |
| Server   | `:gls` can use parser and semantics modules. Those modules cannot depend on `:gls`.                                                                                              |
| Source   | Keep declared Groovy compiler coordinates (`groovy`, `groovy-all` under both Groovy groups) out of `:source` and its project dependencies.                                       |
| Parser   | [ClassHierarchyCopy](../tools/detekt-rules/README.md#classhierarchycopy) guards the shared Kotlin hierarchy walkers in `:parser:api` and permits the existing forwarding facade. |

The graph covers declarations on `api`, `implementation`, `compileOnly`, `compileOnlyApi`, `runtimeOnly` and their
`*Main` variants across the root build. It combines platforms and scopes conservatively. Test dependencies, custom
payloads, inherited configurations and dependencies inside external artifacts are outside this check. Use
`dependencyInsight` for a resolved classpath. The historical measurement below used a narrower selection.

## Which class name belongs at a boundary?

For `package demo` and a class `Inner` inside `Outer`, the workspace and the compiler spell the same class differently.
Keep the [name types](../semantics/core/src/main/kotlin/com/github/albertocavalcante/gvy/semantics/ClassNames.kt) until
a compiler, index or protocol API needs a string.

| Context                  | Example             | Conversion                                                                |
| ------------------------ | ------------------- | ------------------------------------------------------------------------- |
| Package-free binary name | `Outer$Inner`       | `qualified.simpleName`                                                    |
| Qualified binary name    | `demo.Outer$Inner`  | `simple.inPackage("demo")`                                                |
| Internal name            | `demo/Outer$Inner`  | `qualified.toInternal()`                                                  |
| Class symbol ID          | `demo/Outer$Inner#` | `Symbol.ofClass(qualified)`                                               |
| Type reference           | `Outer.Inner`       | `ClassNode.displayName()` with metadata, `simple.displayName()` otherwise |
| Declaration              | `Inner`             | `ClassNode.sourceSimpleName()`                                            |

Use `outer.nested(member)` when the enclosing class is known. Dots alone cannot tell a package from a source nesting
boundary. A dollar can also be part of a legal identifier. The compiler can distinguish a top-level `Dollar$Part` from a
nested class. The fallback for a bare binary name can only approximate the source display. Never use that display text
for lookup.

The value classes distinguish spellings at compile time. Their constructors trust the caller, and the existing string
entry points still accept serialized names. The
[conversion tests](../semantics/core/src/test/kotlin/com/github/albertocavalcante/gvy/semantics/ClassNamesTest.kt) cover
both `demo.C[][]` and `[[Ldemo.C;`. The index changes the package separator and keeps the array notation.

## Resolver parity corpus

Before changing a resolver, run `./gradlew :gls:test --tests '*ResolverParityTest'` with the shared-machine prefix above
where applicable. The
[test](../gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/providers/ResolverParityTest.kt) compiles two
single-file workspaces and visits every lexer identifier in the
[fixtures](../gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/providers/ResolverFixture.kt). It runs in the
unit gate with a 60-second timeout. The fixtures use ASCII, so lexer columns and UTF-16 columns coincide.

The JUnit XML in `gls/build/test-results/test/TEST-*ResolverParityTest.xml` contains a property per file. Read each row
as the file and zero-based cursor, spelling, four declaration spans, rename edit positions and optional call data. Spans
have exclusive ends. A dash means a missing answer or an inapplicable call probe.

| Probe                           | Order of answers                                                                                                                     |
| ------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------ |
| Declaration                     | Local AST strategy / SemanticDB strategy / definition provider / captured rename target                                              |
| Rename                          | All text edit starts, with the original spelling and replacement checked separately, or the refusal                                  |
| Receiver                        | Signature help / inlay hints / hover / method definition strategy / completion                                                       |
| Source member names             | AST including inherited members / index requesting inheritance / completion at the occupied name projected onto fixture member names |
| Zero-argument method candidates | Inlay AST / inlay workspace, holding the expected receiver fixed                                                                     |

The [call probes](../gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/providers/CallParity.kt) separate receiver
inference from member lookup. They cover the three source calls here. They do not inventory binary, GDK, Jenkins or
cross-file fallbacks, compare overload signatures or check file rename operations.

Definition and rename must agree on the declaration span for all 23 fixture identifiers. In Box.groovy the parameter
type at 5:14 targets the class at 0:0–3:1 ([#2600](https://github.com/albertocavalcante/gvy/issues/2600)). The implicit
call at 7:15 targets the inherited method at 2:4–2:30 ([#2601](https://github.com/albertocavalcante/gvy/issues/2601)).
Starting rename there must edit the declaration and both calls. Ambiguous dispatch outside this fixture can still cause
a refusal.

### Receiver migration

[Semantic core](../semantics/core/src/main/kotlin/com/github/albertocavalcante/gvy/semantics/Receiver.kt) classifies the
receiver before each provider decides where to look for members. A script method can identify its declaring class even
when the parser records no class parent. Spread calls need element type evidence. An unqualified call in a closure could
reach the owner or delegate. Explicit `this` and `super` use the enclosing class and its superclass, even inside a
closure. Static methods and field initializers supply their static context to hover, signature help, hints and
completion.

- [Method definition](../gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/definition/resolution/MethodResolutionStrategy.kt)
  only tries classpath lookup for explicit resolved types. Current source shadows a stale compiled copy.
- [Class definition](../gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/definition/resolution/ResolutionNodeUtils.kt)
  shares one class name candidate between workspace and classpath lookup per request. Calls and properties use
  `receiverOf` without enclosing-class inference. An unresolved `Greeter.hello()` can name a class in incomplete source.
  A local declaration or script assignment to `Greeter` blocks that fallback. A rewritten call to `abs(-1)` through a
  static import does not name `Math` at the call site.
- [Parameter hints](../gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/inlayhints/ParameterInlayHintStrategy.kt)
  rank current-buffer and workspace overloads together before consulting the GDK and classpath. The current buffer
  replaces its indexed copy. An indexed class missing a method cannot borrow a label from another package. When no owner
  is indexed, the workspace still considers simple-name matches
  ([#1374](https://github.com/albertocavalcante/gvy/issues/1374)). Unknown receivers and ambiguous closures get no
  guessed labels.
- [Method call hover](../gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/hover/MethodCallMetadataResolver.kt)
  prefers a compiler target. Groovy can rewrite a call in a static initializer to a static call with a known owner.
  Hover uses that owner directly. For implicit calls it follows the document’s parent links before ranking overloads. An
  unqualified call inside a closure keeps its call summary without claiming a target. Explicit `super` can still
  identify the inherited declaration there.
- [Signature help](../gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/SignatureHelpProvider.kt)
  checks the receiver before collecting overloads. An unknown receiver offers no signatures. A parameter explicitly
  declared as `Object` still has Object methods. Same-file overloads come from the receiver hierarchy. A child interface
  override wins even when the parent appears first in the implements list.
- [Completion](../gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/completion/CompletionContextDetector.kt)
  checks which name contains the inserted marker. At `box.read()` only members of the explicit receiver belong in the
  list. At an unqualified `read()` the enclosing class contributes inherited members alongside variables in scope. A
  cursor in an argument still gets ordinary identifier suggestions. Implicit calls retain methods generated on the
  current class. Static lookup follows the superclass chain through open buffers, indexed source and binaries. Only
  non-private static declarations from an indexed parent qualify.
- Completion, hover, signature help and parameter hints share
  [assignment tracking](../gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/LocalAssignments.kt). A
  call inside a top-level expression statement in a method can use the initializer before a later assignment, including
  in an argument like `consume(box.read())`. A reassigned `def` or `Object` local loses that evidence. All four stay
  conservative in loops, closures and nested statements.

| Call                              | Receiver agreement                                             | Completion projected onto source members                   |
| --------------------------------- | -------------------------------------------------------------- | ---------------------------------------------------------- |
| Box.groovy 6:24, `box.read()`     | All five identify `Box`.                                       | `read`, `size`                                             |
| Box.groovy 7:15, `read()`         | All five identify `Use`. Hover shows the declaration on `Box`. | `read`, `size`, `total`                                    |
| Scope.groovy 4:21, `value.read()` | All five decline to infer the alias of `this`.                 | None. The enclosing scope previously leaked into the list. |

Migrate one provider at a time under [#2406](https://github.com/albertocavalcante/gvy/issues/2406). Keep the reason
separate from the lookup name and pin any changed rows. Proving that an alias still points to `this` requires checking
assignments before the call.

### Workspace member lookup

At `Use.read()` in the fixture, the workspace index used to return only `total`. With inheritance enabled the index and
completion now both return `read`, `size` and `total`. Direct lookup still returns only `total`.

| Query                                        | Scope                                                                                     |
| -------------------------------------------- | ----------------------------------------------------------------------------------------- |
| `findMethods` or `getAllMembers(..., false)` | Direct declarations, including ordered duplicates                                         |
| `getAllMembers(..., true)`                   | Direct declarations plus eligible source members from traits, superclasses and interfaces |
| `getInheritanceChain`                        | Superclass names up to and including the first parent without visible source facts        |

[Live and captured queries](../gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/indexing/WorkspaceSymbolIndex.kt)
share
[one traversal](../semantics/core/src/main/kotlin/com/github/albertocavalcante/gvy/semantics/db/InheritedMembers.kt).
Each ancestor needs one visible definition with compiler facts. A hidden, ambiguous or missing definition stops that
path. Type arguments distinguish generic overrides from overloads. Private fields hide older declarations without
becoming suggestions on a subclass. Package-scoped members stop at the first cross-package edge. Concrete trait methods
take precedence over superclass methods. An overriding interface declaration wins over its parent regardless of the
order in the implements clause. Binary lookup remains with the provider.

Changing the parent or inherited visibility invalidates derived answers. Moving source ranges alone leaves the
declaration version unchanged. A
[captured lookup](../gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/indexing/FrozenMemberLookupTest.kt) keeps
its declarations and shadow set even if the live workspace is cleared.

### Inherited parameter hints

At `Box.groovy` 7:15 both the syntax tree and workspace now find the inherited zero-argument `read` on `Use`
([#2603](https://github.com/albertocavalcante/gvy/issues/2603)). That call has no arguments to label. The
[provider tests](../gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/providers/inlayhints/WorkspaceParameterHintsTest.kt)
also check what appears in the editor. Given a workspace parent declaring `send(String recipient)` and a child in the
current buffer declaring `send(Object fallback)`, the call `new Child().send('abc')` displays `recipient:`.

[Source method lookup](../semantics/core/src/main/kotlin/com/github/albertocavalcante/gvy/semantics/db/SourceMethods.kt)
uses the index's override and visibility rules. It groups classes once per request and keeps parameter names from the
selected declaration. Closed files can have unqualified parent names. An explicit import or the declaring package
identifies that parent. A missing or ambiguous parent ends that path.

### Open differences

| Cursor                                                   | Observation and follow-up                                                                                                     |
| -------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------- |
| Box.groovy 0:6, 4:6, 5:8 and Scope.groovy 0:6, 2:8, 4:21 | The index strategy misses names that local navigation resolves. [#2602](https://github.com/albertocavalcante/gvy/issues/2602) |

Each rename must match its pinned edit group. Scope.groovy contains two unrelated bindings named `value`. Keep both when
changing lookup. A fixed discrepancy should turn its specific assertion red. Remove the corresponding exception and
update this table with that fix.

## Measured baseline

| Observation                                                                                                           | Consequence                                                                                                                                                                                            |
| --------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 44 explicit includes, 80 main-configuration edges, zero directed cycles                                               | A topological ordering already exists. The problem is what an edge brings with it.                                                                                                                     |
| `gls` has 24 direct dependencies and reaches 27 other modules. Of its 357 main Kotlin files, 155 are under providers. | Separate wiring from request logic before deciding how many artifacts to publish. A composition root legitimately knows many adapters.                                                                 |
| `ext:junit → ext:testing → ext:spock` appears on the resolved JUnit adapter runtime classpath.                        | A consumer of the JUnit adapter gets the gvy Spock implementation through the shared abstraction. The query concerns the internal adapter. It says nothing about loading the external Spock framework. |
| `diagnostics:api` has zero internal dependencies. Its two main Kotlin files expose LSP4J and Groovy AST types.        | Checking only project edges would miss both leaks. Check exported signatures and compile a minimal consumer too.                                                                                       |
| `parser:api` has 4 of 12 main Kotlin files importing Groovy packages. `semantics:core` has 12 of 44.                  | Both are currently compiler-aware. Extract the small subset a compiler-free user needs before promising a portable API.                                                                                |
| `common` has nine direct consumers and 16 main Kotlin files. `common:concurrent` has eight consumers and three files. | Small can be useful. Protect these scopes. Do not route every shared behavior through them.                                                                                                            |

The counts cover the [root Gradle build](https://github.com/albertocavalcante/gvy/blob/1a0ec554/settings.gradle.kts),
including explicitly included tools and test helpers. The selected configurations contribute 65 `implementation`, 12
`api` and 3 `jvmMainImplementation` declarations. The graph excludes implicit parents, test suites, coverage, lint,
aggregation and the custom Maven BSP payload. Declarations alone cannot establish the resolved runtime classpath. For
example, `build-tool` separately packages `bsp:maven-bsp`. The four project dependencies in the lazily registered
e2eTest suite in tests/build.gradle.kts are outside this capture. Separate editor builds and external libraries are
outside the graph.

## Proposed direction

Arrows point from consumer to dependency. Each box shows a responsibility. Several can live in one project.

```mermaid
flowchart TD
  App[Server and CLI composition] --> LSP[Editor protocol and presentation]
  App --> Import[Gradle and Maven import]
  App --> Framework[Jenkins and test adapters]
  App --> Native[Compiler-backed analysis]
  LSP --> Query[Analysis queries and results]
  Framework --> Query
  Native --> Query
  Import --> Env[Target and dependency facts]
  Query --> Env
  Query --> Text[Source versions, ranges and edits]
  Native --> AST[Groovy compiler, parser and AST access]
```

A request captures a source revision and target, asks one analysis service for facts, then renders them for the client.
The application assembles providers. A second editor or CLI should consume the same facts without launching a server.
Build execution and artifact downloads stay with the host that controls trust. Compiler-backed services can still work
with Groovy objects privately.

| Responsibility          | Current home and proposed scope                                                                                                                                                                       | Keep out                                                               |
| ----------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------- |
| Text and identity       | `source` owns source versions, positions, ranges and guarded edits. Reuse the existing converters.                                                                                                    | Client capabilities, ASTs, I/O                                         |
| General utilities       | `common:concurrent` owns concurrency primitives. Freeze additions to `common` until each has a named owner. Move TextIndex or URI helpers only after parity checks against existing source utilities. | Domain rules hidden in generic helpers                                 |
| Syntax and compiler     | Keep `parser:native` and `parser:rewrite` as adapters. Inventory TypeSolver, Groovydoc, indexer and visualization consumers of `parser:core` before shrinking it.                                     | Protocol objects in portable contracts                                 |
| Semantic answers        | Use `semantics:core` for shared identities, member facts and uncertainty. Separate its existing compiler-specific code incrementally into `semantics-native` or the AST owner.                        | Independent resolvers per language feature                             |
| Build and dependencies  | `build-tool` and BSP integrations return target-specific source roots and artifact facts. Preserve the existing facts reader / builder split.                                                         | Maven cache lookup in Jenkins domain logic                             |
| Frameworks              | `ext:testing` owns detector contracts and registry, Spock and JUnit own implementations. Jenkins owns step and library semantics.                                                                     | A framework contract importing one concrete framework                  |
| Diagnostics and exports | Findings and related locations are owned data. CodeNarc produces them. LSP and SARIF render them. Keep LSIF and SCIP as independent writer adapters while their dependency sets differ.               | LSP severity or compiler node as the universal data format             |
| Product assembly        | Initially use packages within `gls` for startup, request acquisition, presentation and CLI. Keep workspace lifecycle, cancellation, error mapping and capability negotiation explicit.                | Second implementation of analysis or global mutable provider selection |

## Review rules for sharing code

1. Ask who owns the behavior when two features disagree. Move a shared rule and its tests to that owner. Keep output
   format, client capability checks and presentation close to their callers.
2. Use `implementation` by default. Use `api` when callers need an exposed type. If a public type drags a compiler or
   network stack into a reusable contract, redesign the boundary first. Check the 12 API declarations individually,
   including Jupyter and reports. Removing exports blindly can break consumers.
3. Keep test fixtures, build tooling and packaged runtime artifacts in separate configurations. A test helper should not
   change the shipped dependency graph.
4. Share immutable facts by document version and target. A process-wide registry or cache must have explicit ownership,
   invalidation and teardown. Use the existing lifecycle work in
   [#2396](https://github.com/albertocavalcante/gvy/issues/2396).
5. For apparently unused projects, check launchers, generated sources, publication, editor packaging and independent
   consumers. For example, DSLD has [an open feature decision](https://github.com/albertocavalcante/gvy/issues/1024).
   The older cleanup list mentions semantics/dsl, semantics/openrewrite and jupyter/kernels/jenkins, none of which is an
   explicit Gradle include at this revision.

## Review areas and acceptance gates

Each step should be independently reversible. Follow the
[foundation epic](https://github.com/albertocavalcante/gvy/issues/2385),
[SDK plan](https://github.com/albertocavalcante/gvy/blob/1a0ec554/kb/SDK_EXTRACTION_DELIVERY_PLAN.md) and
[mixed-version contract](https://github.com/albertocavalcante/gvy/blob/1a0ec554/kb/INCREMENTAL_REPARSE_DELIVERY_PLAN.md#recovery-and-mixed-version-implementation-contract).
The numbers below organize reviews. The [SDK delivery dependencies](SDK_EXTRACTION_DELIVERY_PLAN.md#pr-delivery-dag)
determine merge order. Start now with graph checks, caller inventories and characterization fixtures. Recheck each
prerequisite against current main before changing behavior.

| Proposed change                   | What must come first                                                                                                                   |
| --------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------- |
| Test adapter inversion (E1)       | A2, the detached analysis API. A2 depends on S2, F1 and A1. The finding model in section 5 is therefore earlier work.                  |
| Retire migrated engine paths (A5) | A3 and A4 plus [#1276](https://github.com/albertocavalcante/gvy/issues/1276). Preserve live consumers until the replacement is proven. |
| Findings and rendering (F1, F2)   | S1 before F1. Preserve existing diagnostic outcomes and publication checks before replacing adapters in F2.                            |
| Jenkins extraction and import     | Keep K1 → K2 → K3 for the catalog. Changes to build-import contracts follow B1 and J1 before B2.                                       |

### 1. Build maintainers — make dependencies reviewable

Under [#2390](https://github.com/albertocavalcante/gvy/issues/2390), emit direct project edges by configuration from
Gradle. Separate main, tests, tooling and packaged payloads. Start with rules that hold today, including no main cycles,
no analysis dependency on gls and no compiler dependency in source. Check transitive reachability and exported
signatures where necessary. Generate the report from the build so a static list cannot silently legitimize new edges.

**Acceptance.** A seeded violation fails with the full path, intended owner and permitted direction. A test-only
dependency does not fail production policy. Compare the Gradle rules with applicable Bazel targets and check other build
manifests before moves. Land new prohibitions with the corresponding fixes.

### 2. Test tooling — remove the accidental framework dependency

[SpockTestDetector](https://github.com/albertocavalcante/gvy/blob/1a0ec554/ext/testing/src/main/kotlin/com/github/albertocavalcante/gvy/testing/spock/SpockTestDetector.kt)
lives in the shared module while
[the server](https://github.com/albertocavalcante/gvy/blob/1a0ec554/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/GroovyLanguageServer.kt#L258)
already registers it. Move the adapter, SpockTestDetectorTest and SpockLoggingVolumeTest to ext:spock in one change.
Preserve the class name initially. Update Gradle and Bazel dependencies, test discovery packages, associated test
visibility and logging fixtures. Check publication consumers first, since the class changes JARs even if the package
stays the same.

```text
Now       ext:junit → ext:testing → ext:spock
Proposed  ext:junit → ext:testing ← ext:spock
          gls registers Spock, JUnit 5 and JUnit 4 detectors
```

The public detector implements TestFrameworkDetector. Prefer `api(project(":ext:testing"))` from ext:spock, mirroring
ext:junit. Update both production and test targets in Bazel. Include the preserved testing.spock package in test
discovery and put Logback classic/core and SLF4J on the moved logging test's compile classpath. A runtime-only
dependency cannot compile its imports.

Move the direct dependency on `common:concurrent` with the detector. Its last-module cache uses `SharedValue`. Declare
`implementation(project(":common:concurrent"))` and `//common/concurrent` in the Spock targets. Remove the testing
targets’ dependency after verifying their remaining sources. The registry itself uses the JDK’s `CopyOnWriteArrayList`.

The adapter move covers only part of E1. Replace the shared default registry with a workspace-owned instance injected
into test discovery and CodeLens. Open two workspaces with different classpaths, close one, and verify that the other
still has exactly its own detectors. Keep discovery, result and run identities distinct.

All five
[registry tests](https://github.com/albertocavalcante/gvy/blob/1a0ec554/ext/testing/src/test/kotlin/com/github/albertocavalcante/gvy/testing/registry/TestFrameworkRegistryTest.kt)
currently instantiate the Spock detector. Use a local fake for neutral registration and lookup tests. Keep the moved
cases under the Bazel-selected package `com.github.albertocavalcante.gvy.testing.spock`. Move actual Spock discovery and
extraction cases to the Spock test target. Preserve every assertion and remove the resulting unused test dependencies
from testing. Reverse the edge atomically. Keep JUnit’s parser helper dependency for superclass traversal. Audit whether
testing needs parser:native in production or just direct Groovy types. Its detector contract still takes ClassNode and
ModuleNode. Do not claim compiler independence after this move.

**Acceptance.** Repeat the runtime query below and require no gvy Spock project in the result. Compile and run a
JUnit-only consumer that invokes `appliesTo` with Groovy AST arguments. Make the Groovy types available explicitly at
compile time. Run the moved detector tests both with and without `spock.lang.Specification` visible, following
`SpockCompiledHierarchyTest`. The Spock target already includes the external library in its tests. Run registry, Spock,
JUnit and server test-discovery cases, including uncertain classpath evidence and repeated initialization. Verify moved
tests actually execute under both builds. Revert the adapter, tests and both build systems together on regression.

### 3. LSP maintainers — trim the parallel feature paths

Separate unused copies from paths being replaced. Only confirmed dead code can follow the independent cleanup track.
Check Gradle, Bazel and Buck2 references. Leave work owned by the recovery plan, including the M4.7 completion context
work, with its designated maintainers. Apply the A5 prerequisites to migrated paths.

[GroovyTextDocumentService](https://github.com/albertocavalcante/gvy/blob/1a0ec554/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/GroovyTextDocumentService.kt)
routes requests differently from the parallel engine wrappers. Trace each operation from registration before deleting
code under [#2397](https://github.com/albertocavalcante/gvy/issues/2397).

| Path             | Preserve                                                                        | Simplification candidate                                                                                          |
| ---------------- | ------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------- |
| Hover            | Current snapshot and selectable native/OpenRewrite behavior                     | Retain the actual selection point. Audit UnifiedHoverProvider separately.                                         |
| Completion       | CompletionProvider, client-specific snippets and labels, cancellation           | Remove the alternate wrapper if no supported consumer needs it. Preserve failure vs empty-result distinctions.    |
| Definition       | Open documents, Spock-first handling, declaration resolution, origin and ranges | Share the resolver, not the complete request handler. Port coverage of NativeDefinitionService before retirement. |
| Document symbols | Snapshot acquisition, retry, capability-specific tree or flat results           | Compare against UnifiedDocumentSymbolProvider’s direct mapping before retiring it.                                |

**Acceptance.** Prove there are no production, plugin, reflection, service-loader or published API consumers for each
deletion. Move valuable assertions to actual request paths. Exercise HoverSnapshotTest, SpockDefinitionProviderTest,
DocumentSymbolAcquisitionTest, completion capabilities and negative cases. Retire one wrapper per reviewable change.
Keep an implementation if real consumers remain.

### 4. Analysis maintainers — share a semantic decision

Use [#2395](https://github.com/albertocavalcante/gvy/issues/2395) for parity fixtures before consolidation.
[#2391](https://github.com/albertocavalcante/gvy/issues/2391) and
[#2392](https://github.com/albertocavalcante/gvy/issues/2392) are completed foundations. Check migration of consumers
separately. Follow [#2403](https://github.com/albertocavalcante/gvy/issues/2403) →
[#2406](https://github.com/albertocavalcante/gvy/issues/2406) for receiver resolution and
[#2405](https://github.com/albertocavalcante/gvy/issues/2405) for member provenance, then
[#2408](https://github.com/albertocavalcante/gvy/issues/2408) for lookup consumers. Keep compiler AST access in the work
tracked by [#2407](https://github.com/albertocavalcante/gvy/issues/2407).

**Acceptance.** The same symbol under the same target and document generation produces consistent results across hover,
signature help, completion, inlay hints and definition. Missing, ambiguous, failed and cancelled stay distinguishable.
Check a changed unsaved buffer, mixed target, Unicode range and refused rename. Delete displaced calculators in the same
series. Roll back one consumer at a time if parity fails.

### 5. Diagnostics and build import — cut two costly dependencies separately

- [DiagnosticProvider](https://github.com/albertocavalcante/gvy/blob/1a0ec554/diagnostics/api/src/main/kotlin/com/github/albertocavalcante/gvy/diagnostics/api/DiagnosticProvider.kt)
  returns LSP4J Diagnostic. CompilationAccessor returns ModuleNode. Move cached AST access behind the compiler-aware
  producer. Convert a single finding family end to end, keeping the old boundary adapter until consumers move. Preserve
  code, source, severity, related locations, fixes, target and version. Compare SARIF and LSP outputs, then compile a
  contract consumer without LSP4J or Groovy. Verify no extra parse.
- [JenkinsPluginManager](https://github.com/albertocavalcante/gvy/blob/1a0ec554/jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins/JenkinsPluginManager.kt)
  defaults to a Maven resolver and cache path. JenkinsStubsLocation uses AetherSessionFactory. Inject cache policy and
  the existing resolver from product assembly, including the extractor. Only isolate a narrower contract if it lets
  Jenkins stop exporting build-tool. Test offline, missing sources, cache overrides and an untrusted workspace. Keep
  network behavior unchanged.

### 6. Product and SDK maintainers — decide physical splits last

A new module needs a named owner, a stable contract, a real consumer that can exclude a dependency and a standalone
test. A package is sufficient when only navigation improves. Keep versioned analysis independent of CLI and LSP and
honor the existing SDK extraction plan. Delay repository moves until minimal consumers pass. Do not collapse reports,
index formats or metadata builders based on file count alone.

**Acceptance.** Compare production reachability, public dependencies, cold configuration and incremental rebuilds before
and after each split. Change one implementation file and one public contract independently. Record rebuilt targets, p95
response times and memory on the same fixtures. No new dependency or latency budget is inferred from this snapshot.

## Reproduce the baseline

Use an isolated checkout of the pinned revision, the repository JDK and the Gradle wrapper. On shared machines with
`build-slot` installed, prefix both commands with `build-slot --` as described in the
[contribution guide](../CONTRIBUTING.md). Start with the resolved runtime path.

```sh
./gradlew :ext:junit:dependencyInsight --configuration runtimeClasspath --dependency ext:spock
```

Look for `project :ext:spock` through `project :ext:testing`. After the move, require a successful resolution and a
passing JUnit-only consumer alongside the absence of that path. A failed lookup alone proves nothing.

<details>
<summary>Reproduce the selected Gradle declarations</summary>

Save this temporary Gradle init script as `edges.gradle` outside the checkout. The selection is deliberately narrow.
Review new configuration names and source sets when refreshing the snapshot.

```groovy
gradle.projectsEvaluated {
    def selected = ['api', 'implementation', 'jvmMainImplementation']
    rootProject.allprojects.each { p ->
        if (p.path != ':tests') {
            p.configurations.findAll { it.name in selected }.each { c ->
                c.dependencies.withType(org.gradle.api.artifacts.ProjectDependency).each { d ->
                    println(['EDGE', p.path, c.name, d.path].join('\t'))
                }
            }
        }
    }
}
```

```sh
./gradlew --no-configuration-cache -I /path/to/edges.gradle help
```

Count `EDGE` rows by configuration. For reachability, follow consumer → dependency pairs, counting each reachable
project once. Detect cycles by tracking the active traversal path. Include projects without edges by reading explicit
`include` entries from settings. A project may have no declared dependencies in this view and still be a separately
shipped product.

For source counts, use tracked Kotlin files recursively under each project’s `src/main` or `src/*Main` source sets.
Respect the `semantics-native` directory mapping. Count files with direct imports from `org.codehaus.groovy`,
`org.apache.groovy` or `groovy` once per file. These counts point to places to inspect. They cannot establish API or
runtime isolation.

</details>

**Evidence limits.** The baseline used offline Gradle 9.8.2 model inspection and JUnit dependencyInsight on JDK 21, plus
static source and issue review. No proposed code move, performance benchmark or full Bazel/Buck2 graph comparison was
run. Recheck live tickets and consumer paths before implementing a step.
