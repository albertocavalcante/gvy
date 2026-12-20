# JetBrains / LSP4IJ manual acceptance

This procedure uses the real LSP4IJ client with the shared `../scenarios.json` fixture and source snapshots. It requires
a dedicated IntelliJ test profile. The GVY plugin foundation in `editors/jetbrains` does not currently register a server
provider. Loading that plugin alone cannot run these tests.

## Prepare

1. Provision IDEA 2025.3 or newer and install pinned LSP4IJ **0.31.0**, checking the exact IDE build in About and the
   installed plugin version under Plugins. Use a dedicated sandbox with Groovy's built-in IDE plugin disabled, any
   native language-server mapping for Groovy disabled, and no Gradle/Maven project import. This makes it possible to
   attribute actions and diagnostics to LSP4IJ. Open only the independent source-only copies of the three scenario
   workspaces. Leave the owner's IDE configuration and open projects alone.
2. Use the exact CI artifact and SHA-256 from the matrix provenance. Verify the JAR hash locally
   (`shasum -a 256 /absolute/path/to/gls.jar`) and record Java version. Create a private scratch directory for the
   server home. The server is launched with `-Xmx1g`, a private home, JVM startup logs redirected to stderr, and
   `--trust-from-client`. Do not run Gradle, Maven, Jenkins or the fixtures.
3. In **Settings → Languages & Frameworks → Language Servers (LSP4IJ)** select the add action and **Import template…**,
   pointing at `lsp4ij-template/`. Fill the Java, scratch home and JAR path inputs. Check that the displayed resolved
   command uses the verified JAR, that the `*.groovy` mapping uses `groovy` as language ID, and that Initialization
   Options show `authority.execution` = `denied`. The command must use stdio. This template follows the
   [pinned template descriptor](https://github.com/redhat-developer/lsp4ij/blob/0.31.0/docs/UserDefinedLanguageServerTemplate.md)
   and
   [import instructions](https://github.com/redhat-developer/lsp4ij/blob/0.31.0/docs/UserDefinedLanguageServer.md#custom-template).
4. Enable verbose trace in the LSP4IJ language-server console and open the first scenario document. Verify `[started]`,
   successful `initialize` response, `initialized` and `textDocument/didOpen` with the selected URI. Verify the initial
   authority setting and server's denied build-import status. The
   [LSP console guide](https://github.com/redhat-developer/lsp4ij/blob/0.31.0/docs/UserGuide.md#lsp-console) describes
   the trace and server state. Record `serverInfo`, initial capabilities, server PID and startup duration. If the
   protocol cannot initialize, stop and mark subsequent checks blocked.

## Run the shared scenarios

Read `../scenarios.json` for the source names, query positions, declaration and occurrence positions, symbols, renames
and formatting expectation. IntelliJ's caret UI is one-based; the scenario uses zero-based UTF-16 coordinates. For each
workspace use a fresh test copy and a fresh server session. Use the exact source bytes and hash recorded by the
coordinator, and preserve originals outside the IDE because it may auto-save.

For each project, run each check on a clean buffer restored to the source snapshot. Record the actual client
request/response or notification and the corresponding visible result. A native IDE result without a matching gvy
protocol exchange does not establish that LSP4IJ supports the scenario.

| Capability  | IDEA / LSP4IJ action and acceptance evidence                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
| ----------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Startup     | Open the scenario file. Verify LSP4IJ starts gvy for the real project URI with the expected JAR and trust-denied mode.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| Hover       | Put caret at scenario query position, invoke Quick Documentation. Record `textDocument/hover` with the queried URI/position, matching response and rendered symbol.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| Definition  | Use Go to Declaration or Usages. Record `textDocument/definition` response, then verify jump to expected declaration in the same file. If IntelliJ invokes only native navigation or a different LSP method, record the missing comparable definition check separately.                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| References  | Invoke Find Usages at the scenario query position. Record `textDocument/references`, its `includeDeclaration` flag and returned locations, and compare to expected occurrence positions. If the client requests `includeDeclaration: false`, grade the returned use positions and mark the shared include-declaration assertion unverified.                                                                                                                                                                                                                                                                                                                                                                                       |
| Diagnostics | Insert the exact appended malformed statement from the scenario `checks.diagnostics`. Record `didChange` and subsequent `publishDiagnostics` (or pull diagnostics response) containing the new `Unclosed '('` error at or after the appended line. Verify visible underline or Problems entry. Restore the source and record error removal.                                                                                                                                                                                                                                                                                                                                                                                       |
| Formatting  | Invoke Reformat Code with no selection. Verify receipt of a `textDocument/formatting` response and application in the editor, required change on fixture only, preservation of non-whitespace characters for these fixed samples, and idempotence on the next format. Save a before/after diff separately and undo to original bytes. If IDEA saves the formatted source to disk, mark the in-memory-only assertion failed or unverified even if restored.                                                                                                                                                                                                                                                                        |
| Rename      | At query position use Rename with preview and the shared `newName`. Verify `textDocument/rename` response replaces all specified occurrences, with no unrelated or out-of-document edits. Require exactly the listed occurrence ranges and new text; compare the entire resulting disposable buffer against an independently constructed expected copy, with only those substitutions. Apply only in the disposable copy, avoid saving if the IDE allows, and undo/revert. If IDEA auto-saves, record the in-memory-only assertion as failed or unverified even if the restored on-disk bytes match the pinned source. Restore and verify those bytes before closing. Do not accept native Groovy refactoring as LSP4IJ evidence. |
| Shutdown    | Stop the configured language server, close the test workspace and verify its recorded PID exited.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 |

An action that returns a valid protocol result but is incorrectly rendered/applied is a client defect. A wrong server
response is evidence of a server defect. A timeout or failure to invoke the requested method remains a separate failed
or blocked check, with trace. In particular, IDEA Find Usages may omit declarations by design; record its actual
request. Avoid counting capabilities as passes from UI alone or from a raw stdio probe.

After each project, revert the disposable source and compare its hash to the preserved original. Save evidence including
exact IDE build, LSP4IJ version, artifact SHA and gvy source SHA, source project revision and file hash, outcomes and
reproduction logs. Redact private paths before filing. Before reporting completion, stop the test server and isolated
IDE, remove disposable roots and scratch home, and keep only evidence. Do not remove an existing IDE or user
configuration.

## Headless continuation

LSP4IJ's pinned release includes IntelliJ Platform test fixtures. Its existing hover and formatting tests inject mock
server replies. A real client runner needs a separate test class using the Platform test fixture and real
`UserDefinedLanguageServerDefinition` rather than the mock registration in `LSPCodeInsightFixtureTestCase`. Load LSP4IJ
0.31.0 in the test IDE, register the same file pattern and initialization options as the template, copy the shared
sources into temporary project roots, open `myFixture` editors, wait for the LSP4IJ connection/indexing and drive actual
providers and editor actions. Assert both observed editor state and matching protocol response; enforce shutdown in
teardown and use bounded waits. This is a proposed implementation, requiring a compiled test harness and actual IDE run.
[LSP4IJ test fixture source](https://github.com/redhat-developer/lsp4ij/blob/0.31.0/src/test/java/com/redhat/devtools/lsp4ij/fixtures/LSPCodeInsightFixtureTestCase.java),
[real user-defined server definition](https://github.com/redhat-developer/lsp4ij/blob/0.31.0/src/main/java/com/redhat/devtools/lsp4ij/server/definition/launching/UserDefinedLanguageServerDefinition.java).

Run this on a hosted Linux runner with a pinned IDEA distribution, Java 21, and CI JAR once weekly or on demand
initially. Trigger a narrow optional check on changes to this runner or LSP4IJ integration. Leave the existing
path-filtered GVY foundation tests in place. Measure CPU, wall time, peak disk and JVM footprint for the first run
before broadening cadence. The existing gvy project-client issue reports one 13-minute JetBrains validation job; the IDE
qualification issue reports about 4 GiB per extracted IDE. Avoid full three-version Plugin Verifier fan-out on server
PRs. See [gvy #2296](https://github.com/albertocavalcante/gvy/issues/2296) and
[#2425](https://github.com/albertocavalcante/gvy/issues/2425).
