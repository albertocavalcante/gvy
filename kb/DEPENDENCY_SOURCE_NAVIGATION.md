# Dependency source navigation

Dependency definitions use the binary class selected by the requesting document's compile context. The selected
resource, ordered classpath, producer coordinates when available, and request currentness belong to the compilation
service. The source layer accepts those facts and returns a typed outcome. It never derives Maven coordinates from a JAR
filename, a Gradle cache directory or a global FQN cache.

The editor commands and supported browsing behavior are documented in the VS Code extension README. Ordinary definitions
are local-only. Explicit Download requests allow a bounded verified repository lookup; modifier-hover can also issue a
standard LSP definition request, so the protocol cannot reliably distinguish an actual click from its preview.

## Source selection and outcomes

The lookup order is an explicit local attachment for the exact origin and logical context, an exact packaged Groovy
component, adjacent local sources for the selected archive, then producer-reported Maven coordinates if a verified
resolver is available. JDK resources use the selected image's `lib/src.zip` and module prefix. Unknown provenance
remains unknown and can offer Attach Sources.

An exact declaration carries separate full-declaration and UTF-16 name ranges. Java inspection matches the package and
complete lexical binary name, including annotation declarations, nested types, enums and records. Groovy inspection uses
a CONVERSION-phase native parse and validated declaration-header ranges. It does not execute source code or search a
class body for the first matching name. Method names alone do not identify overloaded declarations; unsupported or
ambiguous members yield no fabricated exact definition.

`Located`, `FileOnly`, `Unavailable`, `Ambiguous`, `Stale` and `Failed` remain separate outcomes. A file without a
proven declaration can be offered through an explicit browsing action, but standard Go to Definition does not invent a
target at line one. Retired contexts fail standard definition requests with `ContentModified`; source I/O failures use
`RequestFailed`. Cancellation remains cancellation.

## Default compiler SDK

The isolated compiler supplies its exact process Groovy core when the effective project/parent resource lookup provides
no `groovy/lang/GroovyObject.class`, `.groovy` or `.java`. A project SDK marker disables the entire fallback, including
annotations missing from a partial SDK. Individual project class and source lookups complete before a fallback class is
considered. The server's application classloader is never made the project parent and the whole server JAR is never
added to the project classpath.

The fallback's allowlist enumerates actual core class entries. Packaged execution uses the generated Groovy class-digest
manifest in the same container as the process SDK; standalone/native development uses that core JAR's module and version
manifest. Every exposed class resource must match its expected digest and actual container. Classes and resources
outside this exact core table remain hidden; project AST transformation service discovery remains filtered. Unverifiable
runtime metadata leaves the SDK unavailable rather than broadening access.

The selected SDK's component, container, observed metadata stamp and complete index digest are detached native
compilation inputs and participate in source context identity. A source view cannot silently recapture a different
default SDK after a restart. This remains an observation of the trusted runtime, not a lease on immutable artifact
bytes.

Workspace input admission checks the document, selected roots, secondary sources, open-buffer URIs and lazy class-locator
results before a new parse. Cached compilation replay also checks secondary paths so a redirected alias cannot preserve
workspace facts for managed source content. Decisions are memoized within that request. This adds filesystem work
proportional to the selected paths; a cross-file operation that resolves several open documents can repeat that work.
Measure multi-buffer workspace requests separately from the native parse and lookup microbenchmarks.

Catalog construction happens once per native runtime owner. It bounds metadata to 2 MiB, a standalone core component to
64 MiB, class entries to 20,000 and one class to 2 MiB. Packaged server containers have a separate 512 MiB metadata-only
limit. The pinned Groovy 4.0.33 core contains 4,572 class entries and 17,320,065 expanded class bytes; its largest class
is 1,147,274 bytes. The standalone catalog hashes those class entries once. Warm class/resource fallback still performs
bounded resource verification and file metadata checks; it does not promise zero filesystem I/O. Default SDK, partial
project SDK, source-only SDK, project override and server-private class/resource controls belong to the native test
suite. The empty-workspace packaged E2E gate additionally proves the default server opens bundled `CompileStatic.java`
and `Immutable.groovy` and follows `TypeCheckingMode` without supplying a project SDK.

## Verification and packaging

`tools/source-bundle/groovy-runtime.properties` pins the exact runtime binary and source archive with SHA-256. Both
Gradle and Bazel invoke the same dependency-free Java generator. It verifies both archives before reading them,
generates a component manifest and complete Groovy class-entry digests, and includes the original source archive plus
its LICENSE and NOTICE. The packaging verifier checks the actual shaded/deploy JAR against every mapped class digest and
the bundled source digest. A runtime dependency upgrade must update the pins and pass the verifier; class/resource names
alone cannot identify the bundled origin.

For external Maven sources the resolver uses exact producer coordinates and the configured repositories. The selected
binary's actual SHA-256 must match that repository's binary checksum before requesting its source checksum or archive.
Binary proof, source checksum and source bytes come from one configured repository; a same-GAV private fork cannot
silently open public sources. Canonical unshaded Groovy uses bundled sources only when its complete binary SHA matches
the build pin. The private content store independently verifies the expected source
digest before parsing the ZIP. Missing checksum metadata is an honest unavailable state; authentication, transport and
checksum failures are failures rather than cached claims that the source was never published. A local user attachment
without an expected checksum records an observed content identity and explicit local provenance, without claiming
publisher verification.

Attachments persist by logical compile context and actual origin. They pin a snapshot of the chosen source archive and
the selected binary's content identity. Changing the original source file cannot silently replace that snapshot, and
changing the binary invalidates its attachment. These records contain paths, digests and provenance, never credentials,
live parsers or classloaders.

The previous `SourceJarExtractor` FQN-only cache, eager extraction and recursive `clearCache(deleteFiles)` API were
removed. Its only production consumer had become a cache-root parameter. `SourceNavigationService` now accepts the
explicit `sourceCacheRoot: Path`; the default dedicated directory is unchanged. Origin-aware lookup and bounded entry
materialization replace the old internal GLS API.

## Storage and scheduling

The managed content store imports one archive and materializes only a requested `.java` or `.groovy` entry. Archive
identity includes SHA-256, and an entry's identity includes archive digest and exact path. In-memory caches are bounded
to eight archive indexes, 128 materialized entries, 128 declaration results and 64 source availability results. Verified
successful inputs avoid further resolver work. Missing-source results expire after three seconds; explicit Retry
bypasses them. Transport failures are not cached as absence.

Acquisitions and declaration inspection coalesce concurrent equivalent work. Request cancellation detaches that
borrower, and shared work is cancelled when its last borrower leaves or the source service closes. No lock is held
across a repository download except the destination root's admission lock; no global bookkeeping lock is held. The
resolver has a 30-second overall deadline, five-second connection timeout, ten-second
read timeout and no automatic HTTP retries.

Limits apply before parsing or publication: 64 MiB archive, 8 MiB source entry, 20,000 archive entries, 2 MiB of indexed
entry-name characters and 8 MiB central directory. The central-directory size is checked before constructing `ZipFile`.
Traversal, drive paths, duplicate normalized paths, Windows reserved names and case/Unicode collisions fail before any
source is materialized. Atomic private publication never exposes a partial source file or follows an archive-created
symlink.

Persistent admission is also bounded: 512 MiB each of downloaded and archived content, 256 MiB each of materialized
content and portable viewing copies, and 16 MiB each of attachment and descriptor metadata, with at most 16,384 paths
per checked namespace. Attachment records are serialized within 16 KiB before staging; descriptors have a 64 KiB record
limit. Admission reserves an operation's maximum size and staging paths, and checks existing files across restarts.
Cooperating server writers use an interruptible per-root JVM queue and an OS file lock across admission and publication;
the bounded repository transfer conservatively holds that root's lock. A zero-byte lock file stays in place so all
writers lock the same inode. These are admission limits: external writes or user edits can exceed them, and the next
server write refuses publication. Capacity exhaustion returns an explicit limit failure. The service does not
automatically delete viewing copies: an editor may hold one open or the user may have modified it. These are
conservative bounds; a new import can be refused when its full reservation would exceed the budget even if its eventual
compressed size would fit.

The presentation layer receives immutable content metadata independently of its URI adapter. Capable clients get
context-qualified read-only managed documents. Portable clients get independent writable copies; a modified copy is
preserved and a later lookup creates a new one. Copies are never hardlinks into verified content, and two compile
contexts keep distinct presentation identities for the same source bytes. Source content is validated on reopening and
prior to parsing. A local source archive is freshly hashed before reuse, so warm local lookup still performs bounded
archive I/O. Java inspection admits at most 1 Mi UTF-16 characters before parsing; its public file API separately
limits input to 4 MiB. The 8 MiB materialized-entry limit is a storage limit and does not widen the parser budget.

## Validation and remaining boundaries

The native JMH suite separates complete compilation from warm annotation-name lookup. `AnnotationParseBenchmark`
uses five fixed synthetic fixtures: no annotations, collectors, type-use annotations, recursive generics and malformed
input. Each runs at CONVERSION and CANONICALIZATION with the same explicit runtime parent, so the parse workload also
compiles against the baseline API. It includes existing recovery and closes each resulting loader. It does not measure
isolated capture or a cold runtime SDK catalog. `AnnotationLookupBenchmark` freezes one immutable index during setup,
retires its loader, and times a single cursor lookup at 32, 512 and 4,096 source occurrences. It never recompiles inside
the measured lookup. Fixture contracts fail setup rather than silently changing the workload.

Run these through the host's admitted build slot and toolchain profile, with explicit Gradle and fork heaps:

```sh
JAVA_TOOL_OPTIONS=-Xmx512m build-slot --slots 1 -- ./gradlew :parser:native:jmh \
  -PannotationBenchmark='.*Annotation(Parse|Lookup)Benchmark.*' \
  -Dorg.gradle.jvmargs='-Xms256m -Xmx1536m -XX:MaxMetaspaceSize=1024m' \
  -Pkotlin.compiler.execution.strategy=in-process --max-workers=1 --no-parallel
```

Retain the raw JMH JSON (including sample percentiles and GC allocation metrics), source/fixture hashes, base and
candidate revisions, dirty state, exact command, runtime versions, machine and memory profile. Compare the parse
benchmark's identical source against base and candidate on a quiet machine; report the new lookup workload separately.
Shared-host timing cannot establish a release threshold. The structural CONVERSION test separately checks that eager
syntax indexing does not recursively observe class directories for stamps or select a compiler SDK. Existing compiler
configuration still scans classpath entries for transforms. Numerical performance acceptance remains
a gate until comparable measurements exist.

Run focused source-store, source-navigation, Java annotation, source-cancellation, resolver HTTP and definition-boundary
tests before the wider GLS suite. Run the packaging verifier on both Gradle's shadow JAR and Bazel's deploy JAR,
including bad-digest and changed-shaded-class negative controls. The actual packaged offline flow must open
`CompileStatic.java` and `Immutable.groovy` at their declaration names; the managed Java browser must then navigate a
type reference to `TypeCheckingMode` without a Java extension or network request.

The browser deliberately resolves Java type-name links in managed source documents only. It is not a Java language
server and does not infer expression receivers, methods or overloads. Maven/BSP targets without producer artifact
evidence retain an attach-source escape hatch. This work does not complete the broader captured semantic session and
immutable artifact-byte work tracked in #1713 and #1768; request currentness still uses the compilation service's
existing authorities, and archive stamps alone do not prove unchanged binary bytes.

Workspace annotation name selections use immutable text already supplied for the requesting document or an open source.
For a compiler-selected disk-only foreign declaration, the target URI and declaration are preserved but selection can
cover the full declaration. Exact name precision for that case belongs to the frozen-source work in #1713: the
compilation/snapshot layer must supply the selected source text with provenance, followed by unsaved/disk replacement
and UTF-16 name-range controls. This limitation does not affect verified dependency source text.
