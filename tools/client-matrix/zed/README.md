# Zed client matrix runner

Run the same source-only projects and `scenarios.json` used by the other client adapters. This runner automates fixture
preparation, checksum and location validation, workspace settings, isolated Zed data, and the rename oracle. The editor
actions require a GUI session and a recorded operator verdict. A prepared project or successfully built extension is
insufficient evidence for a client capability pass.

## Prepare

Requirements: Python 3.11 or newer, Java 17 or newer, the verified CI server JAR, and Zed. On a build-free host also
supply a verified prebuilt extension package from the chosen gvy revision with these three files:

```
extension.toml
extension.wasm
languages/groovy/config.toml
```

The existing Zed CI job stages a `zed-adapter` artifact on main or dispatch with `source.properties` and `files.sha256`.
Verify all package hashes and the published editor tree SHA against the target revision before extracting into private
scratch. The package is copied to an otherwise empty Zed data directory. The installed-extension layout is based on the
Zed 1.33.0 extension host source, which indexes installed directories containing an `extension.toml`, discovers the
language configuration, and loads `extension.wasm`. This path requires a real-editor qualification before use in CI. If
creating a dev extension on a build-authorized host instead, use gvy's existing `make zed-check zed-build` and
**Extensions → Install Dev Extension**. Zed compiles the Rust adapter during that installation.

Prepare on the target machine, after downloading and checking the CI artifact archive's SHA-256. Provide the expected
extracted JAR hash, full source commit, and optional verified extension package and WASM hash. `OUTPUT` must be a new
directory inside task-owned private scratch. A failed preparation removes only the output directory it created, and
refuses an existing path. All paths are target-host paths.

```sh
python3 prepare.py "$SCENARIOS" "$WORKSPACES" "$JAR" "$JAR_SHA256" \
  "$GVY_COMMIT" "$JAVA" "$OUTPUT" "$EXTENSION_PACKAGE" "$WASM_SHA256"
```

Omit the last two arguments to prepare a blocked result without a WASM package. The script verifies the declared JAR and
WASM digests and records the remaining package file hashes. The caller is responsible for selecting artifacts whose
provenance establishes the supplied gvy revision.

Only the selected `.groovy` file from each source workspace is copied. The current gvy adapter cannot add
`--trust-from-client`, so importing a repository's workspace-provided build code would grant execution authority. Use
the generated source-only projects for these checks. The Java heap is limited to 1 GiB, its user home is task-local,
autosave is off, and Groovy formatting is directed to `gvy`. The prepared profile has no legacy Groovy extension.

## Run in an isolated GUI session

Use a dedicated GUI session on the Air, with one editor and server active at a time. Check
`mesh doctor air --json --require durable_job` and that the target has an active desktop session. Observe the version
with `zed --version` and write it into `results.json`. On macOS the app's log file is still a shared path even with
`--user-data-dir`, so do not run alongside a personal Zed instance. Use the foreground process output and Zed's
language-server logs for this run.

`launch.json` contains an argv array per project, including the one-based editor cursor position. From the target
machine, run the array for one project at a time. For a durable remote job, use the same command in a task-owned script
with `mesh job start air FILE --id UNIQUE_ID`, then collect its exit status and logs.

```sh
python3 -c 'import json, subprocess, sys; from pathlib import Path; sys.exit(subprocess.call(json.loads(Path(sys.argv[1]).read_text())[sys.argv[2]]))' \
  "$OUTPUT/launch.json" fixture
```

The Zed CLI opens the project and file. Confirm the Groovy language is selected, the `gvy` server initializes, and only
the prepared project is trusted. If the correct language server does not start, record startup failure and leave the
dependent capabilities blocked. Capture the client version, platform, trusted scratch state, and a server startup log
before grading other rows. Do not execute code lenses, tasks, terminal commands from the project, or imported builds.

Repeat `fixture`, `spock`, and `jenkins`. Read the selected project's `position`, `declaration`, `occurrences`,
`symbol`, `newName`, and `formatMustChange` from the copied `scenarios.json`. Its coordinates are zero-based UTF-16; the
Zed UI uses one-based coordinates for these ASCII positions. Restore the original buffer between checks. Record
screenshots or language-server log excerpts with relevant requests/responses as evidence. Keep the original files
unchanged on disk.

| Capability  | Zed command palette action                                     | Pass criterion                                                                                                                                                                                                                                                                          |
| ----------- | -------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Hover       | `editor: hover` at the scenario cursor                         | Rendered hover contains `symbol`.                                                                                                                                                                                                                                                       |
| Definition  | `editor: go to definition` at the same cursor                  | Jumps to the same document and range containing `declaration`.                                                                                                                                                                                                                          |
| References  | `editor: find all references` at that cursor                   | The results contain every location in `occurrences` (including declaration). Other legitimate references are allowed.                                                                                                                                                                   |
| Rename      | `editor: rename`, enter `newName`, confirm                     | Every expected occurrence changes and no other document or non-symbol text changes. Compare captured unsaved buffer to `expected/PROJECT-rename.groovy` with `cmp`. Inspect any other affected buffers. Undo without saving.                                                            |
| Diagnostics | Append a new line `def matrixBroken = (` in the unsaved buffer | A new error containing the exact text `Unclosed '('` appears at or after the appended line. Undo, then require that same diagnostic to clear. Pre-existing errors are allowed.                                                                                                          |
| Formatting  | `editor: format`, twice, with the original unsaved buffer      | The fixture changes after the first operation. Real source may be formatted already. All non-whitespace bytes are invariant for these fixed samples, and first and second formatted buffers match exactly. Capture both unsaved results and use the oracle below, then undo formatting. |

Run the formatting oracle on the two captured buffers outside the project. It uses the same ASCII whitespace set as
Neovim's fixed-sample check. `PROJECT` is the scenario project ID; `FIRST` and `SECOND` are paths to the captured
unsaved buffers after the first and second formatting requests.

```sh
python3 - "$OUTPUT/results.json" "$PROJECT" "$FIRST" "$SECOND" <<'PYCODE'
import hashlib
import json
import sys
from pathlib import Path

receipt_file, project, first_file, second_file = sys.argv[1:]
receipt = json.loads(Path(receipt_file).read_text())
scenario = json.loads(Path(receipt_file).with_name("scenarios.json").read_text())
expected = receipt["inputs"][project]
case = next(case for case in scenario["projects"] if case["id"] == project)
first = Path(first_file).read_bytes()
second = Path(second_file).read_bytes()
assert hashlib.sha256(first.translate(None, b" \t\r\n\v\f")).hexdigest() == expected["nonWhitespaceSha256"], "formatting changed non-whitespace text"
assert first == second, "formatting is not idempotent"
if case["formatMustChange"]:
    assert hashlib.sha256(first).hexdigest() != expected["sha256"], "expected fixture formatting to change source"
PYCODE
```

Zed 1.33.0's upstream `FindAllReferences` LSP request explicitly sends `includeDeclaration: true`. Standard macOS
keybindings also expose the actions (hover `Cmd-K Cmd-I`, definition `F12`, references `Option-Shift-F12`, rename `F2`,
diagnostics panel `Cmd-Shift-M`, format `Cmd-Shift-I`). Use the command palette to avoid keymap differences.

Save copied **evidence** outside the project; for example, copy all text of the changed buffer into a scratch evidence
file through the GUI. Do not save the editor buffer. Compare the copied buffer with the generated oracle (`cmp`), and
record mismatched text in detail after checking relevant source positions. Compare the original project file SHA-256
with `inputs[PROJECT].sha256` before closing the window. Update each `rows[]` entry in `results.json` with `pass`,
`fail`, `blocked`, or `not-run`, its observed detail, and the evidence filename. No-result, missing capability, request
error, and timeout are distinct details. If a check cannot be graded due to missing capture, leave it `not-run` or
`blocked`.

Close the task-owned window and process before starting the next project. Collect the small result, logs, and evidence
before deleting the temporary profile/projects. Preserve the shared scenario and the private result receipt.

## CI qualification

Keep existing path-filtered Rust unit/lint/WASM compilation checks. On a nightly or manually dispatched main workflow,
package the existing WASI build (`editors/zed/target/wasm32-wasip2/release/gvy_zed.wasm`) as `extension.wasm` alongside
the manifest and language configuration. Publish the revision and SHA-256 checksums with the package, then consume it
with the same-commit CI server artifact. This eliminates the Rust build on the GUI host. On hosted Linux, qualify a
pinned released Zed app under a working graphical display/renderer (for example Xvfb with a compatible Vulkan software
driver), confirm the extension loads from the isolated data directory, then automate the six editor actions through a
supported UI driver. Treat this as a separate feasibility job, outside required PR checks. A Rust-only check or direct
stdio client does not cover Zed editor behavior. Until that qualification passes, run the checklist on the Air GUI
session and attach results to the matrix on release/main checkpoints.
