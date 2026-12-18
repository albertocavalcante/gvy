# E2E Test Scenarios

This directory contains YAML scenario files that define end-to-end LSP test cases.

## Running Scenarios

```bash
# All scenarios
./gradlew :tests:e2eTest

# Specific scenario
./gradlew :tests:e2eTest -Dgroovy.lsp.e2e.filter=hover-documentation
```

## Scenario Categories

| Category             | Scenarios                                                                     | Description                   |
| -------------------- | ----------------------------------------------------------------------------- | ----------------------------- |
| **Lifecycle**        | `initialize-basic`, `initialize-capabilities-definition-link`                 | Server handshake and shutdown |
| **Hover**            | `hover-println`, `hover-documentation`                                        | Hover information             |
| **Completion**       | `completion-basic`, `completion-gdk`                                          | Code completion               |
| **Definition**       | `definition-*`                                                                | Go-to-definition              |
| **Diagnostics**      | `diagnostics-*`                                                               | Error reporting               |
| **Document Symbols** | `document-symbol-basic`                                                       | Document symbols              |
| **Signature**        | `signature-help`                                                              | Method signature help         |
| **Build Tools**      | `gradle-hover-deps`                                                           | Gradle integration            |
| **Code actions**     | `code-action-basic`, `code-action-organize-imports`                           | Quick fixes, Organize Imports |
| **CodeLens**         | `codelens-spock`                                                              | Test CodeLens commands        |
| **Jenkins**          | `jenkins-pipeline`, `jenkins-completion`, `jenkins-hover`, `jenkins-scripted` | Jenkins pipeline support      |

## Declaring Client Capabilities

`initialize` accepts a `capabilities` object that replaces the harness default client capabilities and is sent to the
server as written (no merging, no schema check, so negative shapes are possible). Omit it to keep the default. A string
that is exactly one placeholder takes the value's JSON type, and an unknown placeholder fails the step.

Declared capabilities only change what the server is told. By default the harness client still answers
`workspace/configuration`, `client/registerCapability`, `window/workDoneProgress/create`, `workspace/applyEdit` and
`workspace/workspaceFolders` itself, so a server that consults a capability is exercised against a client that
over-delivers. A top-level `client.replies` map scripts those answers instead, including JSON-RPC errors (see below).

```yaml
steps:
  - initialize:
      capabilities:
        textDocument:
          definition: { linkSupport: true } # definition answers become LocationLinks
```

A request's `dataOrigin` in the saved result tells the `Location` (`left`) and `LocationLink` (`right`) answers apart.

## Scripting Client Replies

`client.replies` maps a server-to-client request method to exactly one of `result` (any JSON) or
`error: { code, message, data? }`, so a scenario can act like an agent client that declines requests with `-32601`.
Unlisted methods keep the harness default. `assert` with `source: client.requests` reads every request the server sent
(`[{method, params}]`, in arrival order); notifications stay in `waitNotification`.

```yaml
client:
  replies:
    window/workDoneProgress/create:
      error: { code: -32601, message: Unhandled method window/workDoneProgress/create }
steps:
  - assert:
      source: client.requests
      checks:
        - jsonPath: "$[?(@.method == 'window/workDoneProgress/create')]"
          expect: { type: EMPTY } # vacuous on a missing path, so pair it with a positive control
```

Example: `repro-lifecycle-progress-without-capability`. Details are in the [e2e README](../../README.md).

## Behaving Like a Real Client

To reproduce a bug an agent reported, name its client profile instead of copying capabilities and replies:

```yaml
client:
  profile: claude-code # the capabilities and -32601 replies Claude Code 2.1.332 sent
steps:
  - initialize: {} # no capabilities here: the profile supplies them
```

The profile lives in [`../client-profiles/claude-code.yaml`](../client-profiles/claude-code.yaml). A scenario with a
profile cannot also declare `client.replies` or `initialize.capabilities`; parsing fails and names the conflict. See the
[e2e README](../../README.md#client-profiles).

## Server Mode Migration

> **Note**: Scenarios are being migrated from `mode: stdio` to `mode: inProcess` for faster test execution. See the
> parent [README.md](../../README.md) for details.

The scenarios that use `closeStdin` or `awaitExit` must stay in stdio mode: an in-process server has no stdin or
process.

Currently migrated:

- ✅ `initialize-basic.yaml`

Pending migration:

- ⏳ All other scenarios

## Cursor Markers and Inline Files

Write `|^|` or `|^name|` where the cursor should be instead of counting lines and columns, and declare the files a
cross-file scenario needs inline under `workspace.files`:

```yaml
name: definition-crossfile-inline
workspace:
  fixture: empty-workspace # optional; inline files are written over it
  files:
    src/main/groovy/com/example/Greeter.groovy: |
      package com.example
      class |^decl|Greeter {}
    src/main/groovy/com/example/App.groovy: |
      package com.example
      new |^use|Greeter()
steps:
  # ...initialize, initialized, wait for groovy/status...
  - openDocument:
      path: "{{cursor.use.path}}" # no text: sends the file as written to disk
  - request:
      method: textDocument/definition
      params:
        textDocument: { uri: "{{cursor.use.uri}}" }
        position: "{{cursor.use}}" # becomes { line: 1, character: 4 }
      saveAs: result
  - assert:
      source: result
      checks:
        - jsonPath: $.items[0].range.start.line
          expect: { type: EQUALS, value: "{{cursor.decl.line}}" }
```

When `openDocument.text` is omitted, the document must be a readable file; a missing or unreadable fixture fails the
step before the notification is sent. To open a new empty buffer, set `text: ""` explicitly. The Kotlin DSL follows the
same contract: use `openDocument("New.groovy", text = "")` for an empty buffer.

Markers:

- Are recognized in `workspace.files`, `openDocument.text` and full-text `changeDocument.text`. They are stripped before
  the text reaches the server or the disk. A marker in incremental `contentChanges` or `saveDocument.text` fails the
  step, since markers are not processed there.
- Are found after `{{...}}` placeholders are replaced, so positions match the text the server receives. A variable whose
  value contains `|^name|` therefore adds a marker.
- Use names that start with a letter or `_`, followed by letters, digits, `_` or `-`. `line`, `character`, `uri` and
  `path` are reserved. A name, or the anonymous marker, may appear only once per text and once across all inline files.
- Count positions in the text after every marker is removed: zero-based lines (split on `\n`, `\r\n` or `\r`) and UTF-16
  code units, as LSP does by default. An emoji before the marker counts as two characters.
- Belong to the latest text of their document. A later `openDocument` or full-text `changeDocument` of the same document
  replaces all of its cursors, so a name the new text no longer marks stops resolving. Other documents keep theirs.
- Have no escape syntax: any `|^|` or `|^name|` in the text is taken as a marker, even inside a Groovy regex such as
  `~/(foo|^bar|baz)/`. Write such text another way (for example `~/(foo|(^bar)|baz)/`) or put it in a fixture file.

| Placeholder                   | Value                                                                                       |
| ----------------------------- | ------------------------------------------------------------------------------------------- |
| `{{cursor}}`                  | Anonymous marker as an LSP position `{ line, character }`                                   |
| `{{cursor.name}}`             | Named marker as an LSP position                                                             |
| `{{cursor[.name].line}}`      | Zero-based line                                                                             |
| `{{cursor[.name].character}}` | Zero-based UTF-16 column                                                                    |
| `{{cursor[.name].uri}}`       | URI of the document that contained the marker                                               |
| `{{cursor[.name].path}}`      | Decoded, `/`-separated path of that URI relative to the workspace root; an error outside it |

A string that is exactly one placeholder takes the value's JSON type, so `position: "{{cursor.use}}"` is an object and
`value: "{{cursor.decl.line}}"` is a number. A placeholder inside a longer string is replaced by its text. The
high-level `completion` and `rename` steps accept `position:` in place of `line`/`character`. `cursor` is reserved, so
`saveAs: cursor` and `extract` into `cursor` fail.

Inline files:

- Map a workspace-relative path to the file's text. Absolute paths, `..` segments and paths naming a directory are
  rejected. Paths are normalized (`./a//B.groovy` is `a/B.groovy`), and two keys naming the same file are rejected.
- Are written as UTF-8 with LF line endings before `initialize`, replacing fixture files at the same path.

Scenario parsing rejects duplicate YAML keys and unknown fields throughout the scenario schema. Raw protocol JSON
(`params`, `initializationOptions` and expectation values) and map entries such as `env` and inline file paths keep
their own keys. For example, a numeric check is `expect: { type: GTE, value: 1 }`; a check's `message` belongs beside
`jsonPath` and `expect`, rather than inside `expect`. Equality checks require a `value`; `value: null` explicitly
represents JSON null. An empty `expect: {}` checks existence. Snapshot expectations take only a nonblank string path.

## Changing Files on Disk Without Telling the Server

Agent clients change files through shell commands, formatters and `git`, and never send
`workspace/didChangeWatchedFiles`. `writeFile` and `deleteFile` reproduce that: they change the disk and **do not notify
the server**. No `didOpen`, `didChange`, `didSave` or watched-file event is sent, so the server only learns of the
change if it checks the disk itself.

```yaml
steps:
  # ...initialize, initialized, wait for groovy/status, open Main only...
  - writeFile:
      path: src/main/groovy/demo/Fresh.groovy # create or overwrite, relative to the workspace root
      text: |
        package demo
        class |^fresh|Fresh {}
  - deleteFile: { path: src/main/groovy/demo/Old.groovy } # must exist
  - writeFile:
      root: outside # a directory next to the workspace, outside it
      path: p/Foo.groovy
      text: "package p\nclass Foo {}\n"
  - openDocument:
      uri: "{{outside.uri}}/p/Foo.groovy" # open a file that is not in the workspace
```

- `root` is `workspace` (default) or `outside`. The outside root is a sibling directory of the workspace that the
  harness creates on first use and deletes with the workspace, also when the scenario fails. It is exposed as
  `{{outside.path}}` and `{{outside.uri}}`; the URI has no trailing slash, so write `{{outside.uri}}/p/Foo.groovy`.
- Paths use the inline-file rules (relative, no `..`, naming a file) and additionally must not pass through a symbolic
  link. Nothing can be written or deleted outside the two roots (hard links aside). `deleteFile` of a missing file or a
  directory fails.
- `writeFile` text goes through `{{...}}` interpolation, then LF normalization, then cursor-marker stripping, like
  `openDocument.text`; the file's markers are registered again, replacing the earlier ones for that file. Markers in an
  outside file resolve `.line`, `.character` and `.uri`; `.path` is an error there, as for any file outside the
  workspace.
- The step does not wait for the server. A scenario that depends on the server noticing must assert on the answer.
- The Kotlin DSL has `writeFile(path, text, root)` and `deleteFile(path, root)`.

Examples: `repro-workspace-disk-change-unseen.yaml` and `repro-workspace-outside-file-pollution.yaml`.

## Raw Protocol Parameters

Generic `request` and `notification` steps send the authored `params` JSON value, preserving unknown keys, explicit
nested nulls, and object, array or scalar shapes. Missing object fields remain distinct from fields set to null.
Omitting `params` keeps the SDK's existing `params: null` envelope. Arrays and scalars can exercise invalid-parameter
responses; the server still decides whether a method accepts that shape.

High-level request helpers such as `completion`, `codeAction` and `rename` use generic dispatch and share this raw JSON
transport. Typed initialization and document lifecycle steps, plus the typed `groovy/discoverTests` and `groovy/runTest`
request routes, keep their SDK models and serialization rules. Received raw JSON trees retain explicit nulls for
assertions.

## Numeric JSON Values

YAML JSON fields preserve large integers and supported precise decimal values through protocol transport, response
decoding, JsonPath field/index access and variable extraction. Ordinary integral values use `Long`, larger integers use
`BigInteger`, and supported decimals use `BigDecimal` in the JSON-to-Java bridge. Typed SDK fields keep their declared
types.

`GTE` and `LTE` compare exact numeric values and require two JSON numbers; quoted numeric strings are rejected. `EQUALS`
keeps representation-sensitive structural JSON matching. YAML retains decimal scale, while exponent spelling and the
sign of negative zero can canonicalize. Numeric bounds treat negative zero as zero.

YAML decimal loading and mathematical comparison support BigDecimal's scale range. Larger valid JSON numbers remain
available to raw transport, field/index access and structural equality, while unsupported comparisons fail explicitly.
YAML outside that decimal range and nonfinite forms such as `.nan` and `.inf` fail parsing. Extending the numeric domain
is tracked in [#1700](https://github.com/albertocavalcante/gvy/issues/1700); precise third-party JsonPath numeric filter
comparison is a separate, unverified contract.

## Document Versions

`openDocument` defaults to version 1. When `changeDocument.version` is omitted, YAML and Kotlin steps send the next
version for that URI. Explicit versions are sent unchanged, so scenarios can exercise stale or out-of-order changes; a
later automatic version advances past the highest version prepared in that document lifecycle. Closing and reopening a
document starts a new sequence.

Automatic versions require an earlier high-level `openDocument` or an explicit `changeDocument.version`. Raw
`notification` steps do not update this bookkeeping. Use explicit versions when mixing raw document notifications with
high-level change steps.

## Check formatted text and a second pass

[formatting-basic.yaml](formatting-basic.yaml) opens an unformatted document and calls `formatting` twice.

1. Set `applyEdits: true` immediately after `openDocument` for the same URI. The harness applies simultaneous edits to
   the exact text sent to the server, using the negotiated position encoding (UTF-16 by default). Checks see `$.edits`
   and the complete `$.text`. Compare the text with `EQUALS`, including indentation and the final newline.
2. If the text changes and the checks allow execution to continue, the harness sends one full-buffer `didChange` at the
   next version and drops that document's old cursors. It leaves the file on disk untouched. A null response, malformed
   edit or overlap fails before any change is sent.
3. Omit `applyEdits` on the second `formatting` step. Checks see the original response. Use `EQUALS` with `value: []` on
   `$` to reject both null and redundant edits.
4. For gvy, verify the reason for each reply. In a fresh session with one formatting request at a time, consume the
   matching `telemetry/event` before making another request. Match the document URI and the formatter's `ignoredOptions`
   field. Assert `SUCCESS` (0) on the first event and `NO_OP` (1) on the second. LSP4J sends these statuses as
   zero-based numbers. Filtering the wait by the desired status could skip a failure. The server also returns `[]` for
   `REFUSED` (2), `ERROR` (3) and `NOT_FOUND` (4).

For a file that is already formatted, follow [formatting-closure-spacing.yaml](formatting-closure-spacing.yaml). Keep
the original buffer open and require both `[]` and `NO_OP` on **each** pass. Even an edit that writes identical text
back to the file fails this check.

In the Kotlin DSL, use `formatting(path, applyEdits = true)` for the first request. The adjacent open is required
because the harness does not reconstruct arbitrary intervening edits or raw notifications.

## Adding New Scenarios

1. Create `your-test.yaml` in this directory
2. Define the server mode, workspace fixture, and steps
3. Run with `./gradlew :tests:e2eTest -Dgroovy.lsp.e2e.filter=your-test`

See [../../README.md](../../README.md) for full scenario format documentation.
