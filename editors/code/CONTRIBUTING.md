# Contributing to VS Code Groovy Extension

Thank you for your interest in contributing to the Groovy Language Support extension for Visual Studio Code!

## Development Setup

### Prerequisites

- **Node.js 22+**: For extension development
- **pnpm**: 12 (CI pins 12.14.0). The manifest has no `packageManager` field on purpose: with one, pnpm writes a second
  YAML document into `pnpm-lock.yaml` that Bazel's `rules_js` cannot parse
- **Java 17+**: Required for the Groovy Language Server
- **VS Code**: For testing the extension
- **Git**: For version control

### Getting Started

1. **Clone the repository**

   Development happens in the [gvy monorepo](https://github.com/albertocavalcante/gvy/tree/main). The
   [standalone extension repository](https://github.com/albertocavalcante/vscode-groovy) is a read-only mirror.

   ```bash
   git clone https://github.com/albertocavalcante/gvy
   cd ./gvy/editors/code
   ```

2. **Install dependencies**

   ```bash
   pnpm install
   ```

3. **Prepare the Groovy Language Server**

   ```bash
   pnpm run prepare-server
   ```

4. **Compile the extension**
   ```bash
   pnpm run compile
   ```

## Development Workflow

### Project Structure

```
editors/code/
├── client/src/          # Extension source code
│   ├── commands/        # VS Code commands
│   ├── configuration/   # Configuration management
│   ├── java/           # Java detection and management
│   ├── server/         # Language Server client
│   ├── ui/             # UI components (status bar, etc.)
│   └── extension.ts    # Main extension entry point
├── server/             # Language Server JAR
├── syntaxes/           # TextMate grammars
└── tools/              # Build and setup scripts
```

### Available Scripts

- `pnpm run compile` - Compile TypeScript and bundle with esbuild
- `pnpm run watch` - Watch mode for development
- `pnpm run lint` - Run ESLint
- `pnpm run check-types` - TypeScript type checking
- `pnpm run package` - Build and package VSIX
- `pnpm run prepare-server` - Download/prepare Groovy Language Server

### Promise handling

The AI adapter (`client/src/features/ai/`) enforces type-aware floating/misused-promise rules. These include VS Code's
`Thenable` results: await or return work needed by the caller, and attach rejection handling to intentional background
work. `void` alone does not handle rejection. Avoid awaiting a non-modal notification just to satisfy lint; that can
delay its caller until the user dismisses it.

`pnpm run lint` checks the production code. The normal `pnpm test` suite also exercises the actual configured rules with
typed Promise and VS Code Thenable fixtures, including negative cases and awaited/returned/handled controls. Weakening
or removing either rule must fail these tests. Other source modules retain their existing policy while their effects are
classified under [#1801](https://github.com/albertocavalcante/gvy/issues/1801); this is not project-wide enforcement.

### Updating the Pinned LSP Version

When a new stable LSP version is released:

1. Update `editors/code/tools/prepare-server.js`:
   - `PINNED_RELEASE_TAG = "v0.x.y"`
   - `PINNED_JAR_ASSET = "gls-0.x.y.jar"`
   - `PINNED_DOWNLOAD_URL = ...`
   - `PINNED_JAR_SHA256 = "..."` (get from release checksums.txt)

2. Test fallback behavior:
   ```bash
   GLS_USE_PINNED=true pnpm run prepare-server
   ```

Preparation defaults to the pinned release. Set `GLS_CHANNEL=release` to select the latest stable release or
`GLS_LOCAL_JAR` to select a local JAR. The pinned version serves as:

- Fallback for network issues (with `GLS_ALLOW_PINNED_FALLBACK=true`)
- Explicit stability option (with `GLS_USE_PINNED=true`)
- Emergency escape hatch if latest has critical bugs

### Testing the Extension

1. **Open in VS Code**

   ```bash
   code .
   ```

2. **Launch Extension Development Host**
   - Press `F5` or go to Run → Start Debugging
   - This opens a new VS Code window with your extension loaded

3. **Test with Groovy files**
   - Create or open `.groovy`, `.gradle`, or `Jenkinsfile` files
   - Verify language features work (syntax highlighting, completion, etc.)

4. **Check the Output panel**
   - View → Output → Select "Groovy Language Server"
   - Monitor for any errors or issues

#### Compare the Groovy grammars

A Groovy file can lose a useful distinction before any semantic tokens arrive. From `editors/code`, pass the installed
VS Code application root (the directory containing `extensions/groovy`) to the test-only capture.

```bash
pnpm exec ts-node client/src/test/highlighting/capture.ts "$VSCODE_APP_ROOT" > "$PRIVATE_DIR/scopes.json"
```

Use a private output directory outside the checkout. Read the JSON only on a successful exit. The two entries are stock
VS Code (A) and the checked-out gvy grammar (B). The editor integration suite uses `vscode.env.appRoot` for the same
test. The installation records the editor build separately from the historical 1.148.0 reference. Both the 1.144.0 floor
and the reference build must supply the reviewed grammar bytes. The source suite checks the working tree. Packaged VSIX
tests select other cases and do not certify this comparison. Neither path needs a language server to collect grammar
data. For a focused local check, use
`pnpm exec mocha --no-config --require ts-node/register client/test/unit/highlighting.test.ts`.

The [capture](client/src/test/highlighting/capture.ts) fixes the
[corpus](../../tools/perf/bench/corpus/highlighting.json), grammars and engine bytes. Each source has a digest, line
endings, zero-based UTF-16 columns, absolute byte offsets and full outer-to-inner scope stacks. Ends are exclusive. For
the partial edit and undo, reuse the unchanged prefix and compare every resulting span and end-of-line rule stack with a
scan from the initial state.

For each version-one fixture, join the `probes` pairs to `syntax` by fixture ID and probe ID. Compare each reported
category with the expected category. The projection requires evidence across the probe, and exact token boundaries for
names, operators, keywords and numbers. `plain` means no supported classification. Keep the stacks for diagnosis.

| Initial lexical probes   | Count | Examples                                                                            |
| ------------------------ | ----: | ----------------------------------------------------------------------------------- |
| Both met the expectation |    13 | Control flow, safe navigation, the number after the URL                             |
| Only stock did           |    10 | Four map keys, two named labels, closure arrow, regex body and escape, import alias |
| Only gvy did             |     1 | The complete `12.50G` literal                                                       |
| Neither did              |     2 | Dollar-slashy URL body and interpolation                                            |

These are observations for seven sources. An unrecognized category can also indicate a projection limitation. The
isolated registries have no injected grammars. Stock references an unavailable optional `text.html.javadoc` scope. Other
unknown external scopes fail. The result says nothing about final colors, semantic roles or user preference.

The VS Code 1.148.0 reference checks the original seven files independently of the category mapping. To refresh, capture
`_workbench.captureSyntaxTokens` in separate disposable profiles with only the selected Groovy grammar active. Verify
each file's text. In corpus order, encode each file as `[filename, pairs]` where each pair contains one non-newline
UTF-16 unit and the ordered stack joined with spaces. SHA-256 the UTF-8 bytes of `JSON.stringify` on the outer array.
Adjacent equal stacks may have different segment boundaries. Review all differences before changing a pin. Never use the
standalone tokenizer to generate its own editor reference.

#### Check what the editor actually painted

In `String show(String who)`, the server can classify `who` as a parameter while VS Code paints it like `show`. To
isolate the effect, replay the same settled answers in five clean windows. Each uses only one Groovy grammar. The
observer disables the built-in Groovy contribution, registers the selected grammar bytes and checks the effective
language and settings. It does not start gvy or change the installed extension.

| Arm | Groovy grammar | Semantic contribution                                          |
| --- | -------------- | -------------------------------------------------------------- |
| A   | VS Code        | No provider, semantic highlighting off                         |
| B   | gvy            | No provider, semantic highlighting off                         |
| C   | gvy            | Settled server answers with the checked-out Groovy mappings    |
| D   | VS Code        | Same answers and mappings as C                                 |
| E   | gvy            | Same as C with only `*.declaration` and `*.definition` removed |

Use a trusted local [packaged capture](../../tests/e2e/README.md#compare-semantic-tokens-during-an-edit). Keep its
original digest and build identity separately. The [reader](client/src/test/highlighting/replay.ts) checks the recorded
source, launch, legend, wire messages, request bindings and decoded tokens for consistency. It cannot authenticate who
produced the trace. Do not use an unreviewed executable, checkout or capture.

Run from `editors/code` on a macOS desktop with the reference VS Code 1.148.0 installation. Point
`GVY_HIGHLIGHT_CAPTURE_DIR` at the private directory containing `original.json`. Use a new private destination. The test
opens and closes disposable windows one at a time. Leave them visible and undisturbed. If the observer cannot confirm
that its process group exited, it fails and prints the retained private profile path. Verify the test processes have
exited before removing that directory. The group check cannot track a detached helper that starts a new process group.

```bash
set -e
umask 077
VSCODE_APP_ROOT="/Applications/Visual Studio Code.app/Contents/Resources/app"
OUTPUT=$(mktemp -d "$HOME/gvy-paint.XXXXXXXX")
printf 'Private observations in %s\n' "$OUTPUT"
SKIP_PREPARE_SERVER=true pnpm install --frozen-lockfile
pnpm run compile:tests
for theme in "Dark+" "Light+" "Dark 2026"; do
  node client/out/test/highlighting/render.js "$VSCODE_APP_ROOT" \
    "${GVY_HIGHLIGHT_CAPTURE_DIR:?}/original.json" "$theme" > "$OUTPUT/$theme.json"
done
```

Each successful output contains five arms × seven documents. Read `delta` for the C → E comparison. For each file,
compare the declaration with its use and its method before and after. Each style includes foreground, font style and
weight. A mixed name has a null style. Indistinguishable controls cannot prove an improvement. `changed` counts
differing UTF-16 units and `outside` counts those outside the selected declaration, including every difference in files
without a declaration target. Inspect the raw runs in `arms` to localize a change. Compare D with C for the grammar
effect while holding the overlay fixed. A successful capture can still show a product defect.

The [test extension](client/src/test/highlighting/host.ts) requires one completed provider response for each semantic
document and checks the document again after observation. The [renderer](client/src/test/highlighting/render.ts) uses a
private pipe to the process it started. It requires a distinguishing foreground against the corresponding lexical view,
exact visible text, and three consecutive matching observations on distinct animation frames. The
[probes](client/src/test/highlighting/overlay.ts) are calibrated for the pinned themes. A lexical fallback, wrong
background, stale callback, clipped row or expired deadline cannot earn a pass. Keep failures with their exit status.
Ignore redirected JSON on failure, even if a file exists.

This is a local test of the seven small, unwrapped original sources and forced semantic settings. A changed palette,
editor build, grammar, mapping contract or fixture needs a reviewed calibration. Other languages, virtualized documents,
edits during rendering, default theme settings, packaged activation and latency require separate evidence. Run
`pnpm exec mocha --no-config --require ts-node/register client/test/unit/highlight*.test.ts` for the focused controls
without opening a window.

#### Verify the packaged Groovy provider

A correct replay can hide a broken extension. [The live test](client/src/test/highlighting/packaged.ts) opens the seven
original Groovy files through the extension in a trusted VSIX. It does not register a replay provider. Use macOS VS Code
1.144.0 or 1.148.0 at the [pinned commits](client/src/test/highlighting/activation.ts), a JDK 21 installation, a private
output directory outside Git and a fresh output name.

Obtain the [exact main package](#install-an-exact-main-commit-from-ci) without installing it. Verify both `vsix` and
`current-editor-server` artifact archives against their GitHub digests for the same trusted Extension CI run, successful
attempt and source SHA. Extract each separately. Set `VSIX_SHA256` from the verified inner VSIX and `SERVER_SHA256` from
the **separate** server artifact's `gls.jar`. Archive digests and extracted file digests differ. Keep the run, source,
artifact IDs and digests alongside the output. Only use trusted inputs. The test extracts and executes the supplied
extension and cannot authenticate a caller's expected hashes.

From `editors/code` with the locked dependencies installed, run

```bash
pnpm run compile:tests
pnpm exec mocha --no-config --require ts-node/register client/test/unit/packaged*.test.ts
umask 077
node client/out/test/highlighting/packaged.js "$VSCODE_APP_ROOT" "$VSIX" "$VSIX_SHA256" "$SERVER_SHA256" groovy \
  > "$PRIVATE_DIR/live.json"
```

The next argument is an optional activation route. Run each in its own fresh process, recording exit status and stderr
even if a route fails. Use a new private directory for each editor and attempt. Schema 2 adds `activation`. The
controller checks the route, URI scheme, language, project presence and count of initial starts.

| Argument           | First document      | Workspace        | Starts after activation | Starts after Edit |
| ------------------ | ------------------- | ---------------- | ----------------------: | ----------------: |
| `groovy` (default) | Edit.groovy         | None             |                       1 |                 1 |
| `jenkins`          | Jenkinsfile         | None             |                       1 |                 1 |
| `untitled`         | Unsaved Groovy      | None             |                       1 |                 1 |
| `gdsl`             | pipeline.gdsl       | Only that file   |                       0 |                 1 |
| `gdsl-project`     | pipeline.gdsl       | Also Project.gvy |                       1 |                 1 |
| `reopen`           | Visible Edit.groovy | None             |                       1 |                 1 |

Use `.gvy` to exercise discovery without the separate `workspaceContains:**/*.groovy` activation event. The
[project case](https://github.com/albertocavalcante/gvy/issues/2796) fails on the original affected VSIX. Keep that
failure visible. A subsequent Groovy open could otherwise disguise a missed project. The standalone case must first
finish GDSL activation and stay quiet for another 1.5 seconds. This bounds the observation. It cannot exclude a later
independent launch. Only then does the harness open Edit and wait for a provider legend. All routes make token probes on
the same seven Groovy files. The trigger alone does not measure Jenkinsfile, untitled or GDSL coloring. Disposal during
pending discovery has a separate [unit control](client/test/unit/extension.test.ts).

The command verifies the VSIX bytes before extraction. It launches an isolated extension host with the built-in Groovy
extension disabled. It verifies Dark+, semantic highlighting on, the pinned grammar, the absence of a server override
and a bounded JVM heap. Only the first document can trigger cold activation. The other files open in sequence in the
same session. The observer counts Node child process launches with a literal `-jar` from before opening the trigger
through the final check. It requires one running Java process using the exact bundled path. This observation cannot
count subprocesses launched by another runtime or a future shell wrapper.

For each document the test makes three explicit public API probes. Each needs a distinct JSON-RPC response ID and
exactly one matching token array on that child's stdout during the probe. A partial frame or a response window over 1
MiB fails. The observer does not intercept outgoing requests. The first probe can follow internal editor requests. The
two later probes, after 500 ms and another 250 ms, must agree. They establish agreement at those points only. Inspect
`changed` and both arrays even on success. A difference from the first probe is retained. Elapsed times share one
extension-host clock and include previous probes and waits.

Only use a complete successful receipt. Retain failures separately. Compare the legend, text hashes, ranges, roles and
modifiers before comparing colors. A successful run says nothing about the paint, startup latency, other activation
routes, or recovery while typing. Compare different JAR digests as separate builds.

#### Compare packaged paint with a replay of the same answers

The token command above can succeed even when the expected distinction is invisible. To compare settled styles, use the
same trusted inputs and a new private directory for each attempt. This optional mode requires the calibrated macOS
1.148.0 build, the `groovy` route and one of `Dark+`, `Light+` or `Dark 2026`. Leave the test windows visible and
undisturbed. Use separate output names for each theme, package and attempt. The example runs one theme.

Keep the macOS temporary path short. Both renderer commands create private profiles below the system temporary
directory. A long nested path can make the editor exit before observation. If that happens, keep the failed attempt and
run again with a short temporary root such as `TMPDIR=/tmp` for that command. Each profile still gets a fresh, private
directory.

```bash
umask 077
node client/out/test/highlighting/packaged.js "$VSCODE_APP_ROOT" "$VSIX" "$VSIX_SHA256" "$SERVER_SHA256" groovy \
  --paint "Dark+" > "$PRIVATE_DIR/dark.json" 2> "$PRIVATE_DIR/dark.err"
```

Keep the exit status, both files and package provenance even on failure. Schema 4 adds `paint` to a successful packaged
observation. [The controller](client/src/test/highlighting/paint.ts) runs three isolated profiles in order.

| Profile | What is running                                                                 | Where to look                                                                           |
| ------- | ------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------- |
| B       | Only the verified gvy grammar, semantic highlighting off                        | `paint.syntax.observations`                                                             |
| Live    | The trusted packaged extension with its own server and semantic highlighting on | `observations` for the three explicit token probes, then `paint.visible` for the editor |
| C       | A separate test provider with the verified live legend and settled arrays       | `paint.replay.observations` including completed callbacks                               |

The grammar bytes, Groovy scope mappings, editor build, palette and display settings must agree where applicable.
Jenkinsfile and GDSL can share that grammar. The host checks each measured document again while visible. Each accepted
observation has three matching full-source samples on separate animation callbacks. A semantic sample needs a calibrated
foreground that differs from B. Missing evidence, a changed document or an incomplete viewport fails the attempt. Use
the pinned short fixtures without wrapping.

Inspect `paint.comparison` per file. Each entry counts non-newline UTF-16 units. Every difference reports its zero-based
line and UTF-16 column plus the live and replay foreground, weight and font style. Adjacent run boundaries can differ. A
nonempty list is a measured difference and still produces output. Recompute `paint.settledHash` with SHA-256 over UTF-8
`JSON.stringify({ legend, files })`, mapping fixture IDs to settled arrays in observation order. This identifies the
replay inputs for this run. The separate five-arm experiment still requires its own audited trace.

An empty list establishes agreement in these samples. Both views can share a defect. Compare the role and syntax
expectations separately. The live ready signal identifies a visible document. It cannot bind a specific server reply to
the rendered styles, measure first paint or confirm physical screen presentation. A coincident or missing distinguishing
color leaves attribution unproven. No thresholds, CI gate or automatic baseline update are implied.

#### Check settled tokens after closing and reopening Edit

Use `reopen` in place of `groovy` in the packaged command above, with a fresh output path. This is a separate schema 3
observation. Other routes still use schema 2. Use a fresh test profile without interacting with its window. The
controller creates its own Edit.groovy and never modifies a supplied workspace file.

The route uses `vscode.open` for Edit because a programmatic document open can leave the model alive after the tab
closes. After the seven initial files, require the exact document's close event, a closed object and no remaining Edit
tab. Insert one leading newline on disk. Reopen the same URI as a new document, measure it, then repeat the close and
restore the original bytes for a third visit.

A fixed delay can overlap an automatic request. Before the first explicit probe of each Edit visit, wait up to 15
seconds for a complete token response on the already flowing server stream. Listen from client startup on the first
visit and from just before opening Edit again on later visits. Reject ambiguous or oversized windows. Each Edit
observation records this `beforeProbe` array, ID and elapsed time at confirmation. Inspect it separately from the three
explicit probes. Its presence cannot prove the originating request or when the editor painted the answer.

Each `reopened` row records the generation, close and open offsets in milliseconds on the same clock as the probes,
document version, source hash, three replies and their IDs. A new document can restart at version 1. All observed Edit
tokens must move down one line on visit two and return exactly on visit three. Only the first delta-line value changes
in the encoded stream. The controller rejects missing events, a wrong source, any changed answer on either revisit or a
reused reply ID across the three pre-probe answers and 27 explicit probes. Initial probe drift is still recorded
separately. An ambiguous response fails even if another run succeeds. This is a same-path reopen check. Continuous
editing, cancellation and the delivery of individual outbound notifications need separate evidence.

#### Check an editor issue before and after a fix

1. **Identify the builds.** Reproduce on the reported package, then compare with an exact commit on `main` before
   proposing a fix. After a change, repeat on the candidate. Record the channel, commit, VS Code version, extension ID
   and version, installed path, and VSIX SHA-256. Check which server JAR the running process loaded and hash that file.
   If only the bundled JAR is known, say so. Different builds can share a version number.
2. **Isolate each run.** Use the reported VSIX for the original failure. For `main`,
   [get the exact CI package](#install-an-exact-main-commit-from-ci). For a local candidate,
   [build this checkout](#build-and-install-this-checkout) and record the commit and dirty state. Use `--package-only`
   for both workflows to avoid changing the regular installation. Use separate disposable `--user-data-dir` and
   `--extensions-dir` paths for installation and launch. Keep the fixture, starting bytes, settings and editor version
   constant. Confirm the active document URI and wait for a known working request on that document. See the
   [isolated release probe](#verify-the-stable-release-in-an-isolated-editor) for an example with a pinned release.
3. **Exercise the reported gesture.** Capture the first failure, a working control and a case that must stay unchanged.
   Repeat timing-sensitive steps. Distinguish a missing prerequisite or timeout from a provider refusal. If the issue no
   longer reproduces, report the tested builds and limits.
4. **Cover a fix.** Add a focused regression test and exercise the editor path in
   [the integration suite](client/src/test/integration/). Run `pnpm run test:integration` from `editors/code`. Record
   the visible action, provider response and saved file separately. Stop only the test instances you launched, keep a
   minimal reproduction and remove disposable profiles.

For **Rename**, try the same identifier with the caret at its start and just past its last character, then select it in
both directions. Record anchor and active positions. Compare preparation and edits at the active position with what F2
shows. Confirm the rename field is visible before typing. Save and compare the full file, including references in
interpolated strings and a matching literal that must stay unchanged.

For **diagnostics**, introduce an error, wait for its marker, correct it and verify that the stale marker clears. A
passing provider test alone cannot confirm a keyboard gesture or a visible widget.

### Code Quality

We enforce code quality through automated checks:

- **ESLint**: Code style and potential issues
- **TypeScript**: Type safety
- **Bundle size**: Must stay under 2MB

Run quality checks:

```bash
pnpm run lint
pnpm run check-types
```

## Making Changes

### Commit Guidelines

We use [Conventional Commits](https://www.conventionalcommits.org/) for automated version management:

- `feat:` - New feature (minor version bump)
- `fix:` - Bug fix (patch version bump)
- `feat!:` or `fix!:` - Breaking change (major version bump)
- `docs:` - Documentation changes
- `chore:` - Maintenance tasks
- `refactor:` - Code refactoring
- `test:` - Adding tests

**Examples:**

```bash
git commit -m "feat: add Gradle task provider integration"
git commit -m "fix: resolve Java detection on Windows"
git commit -m "docs: update configuration examples"
```

### Pull Request Process

1. **Create a feature branch**

   ```bash
   git checkout -b feature/your-feature-name
   ```

2. **Make your changes**
   - Follow existing code patterns
   - Add appropriate error handling
   - Update documentation if needed

3. **Test locally**

   ```bash
   pnpm run compile
   pnpm run lint
   pnpm run check-types
   ```

4. **Create a pull request**
   - Include a clear description
   - Reference any related issues
   - Ensure CI checks pass

### CI/CD Pipeline

Our automated pipeline includes:

- **PR Checks**: Lint, type check, build, bundle size validation
- **Multi-platform testing**: Linux, Windows, macOS
- **Automatic releases**: Via Release Please when PRs are merged

## Architecture Guidelines

The extension is a thin client: language features such as parsing, completion, navigation, hover, diagnostics,
formatting and refactoring belong in the language server ([`gls/`](https://github.com/albertocavalcante/gvy/tree/main/gls)). Add to the extension only what needs VS
Code APIs, is purely presentation, or manages the extension lifecycle.

### Extension Architecture

- **Modular design**: Separate concerns into focused modules
- **Error handling**: Graceful degradation with helpful error messages
- **Configuration**: Reactive to VS Code setting changes
- **Performance**: Minimal startup impact, efficient resource usage

### Language Server Integration

- **Robust connection handling**: Automatic restart capabilities
- **Java runtime detection**: Support multiple Java installations
- **Server lifecycle management**: Proper startup, shutdown, restart

### Adding New Features

1. **Commands**: Add to `client/src/commands/`
2. **Configuration**: Update `package.json` contributes section
3. **UI Elements**: Add to `client/src/ui/`
4. **Server Communication**: Extend `client/src/server/`

## Testing

### Automated Testing

We use automated tests to ensure the quality of the extension.

**Running All Tests** Build and prepare the server from the current checkout before running editor tests. From the
repository root:

```bash
./gradlew :gls:stageEditorServer
cd editors/code
gvy_test_jar="$(pwd)/../../gls/build/editor-server/gls.jar"
GLS_LOCAL_JAR="$gvy_test_jar" FORCE_DOWNLOAD=true pnpm install --frozen-lockfile
GVY_TEST_SERVER_JAR="$gvy_test_jar" pnpm run test:all
```

The editor suite checks that the bundled JAR has the same SHA-256 as this candidate and invokes VS Code's built-in
implementation provider. `GVY_TEST_SERVER_JAR` accepts an explicit candidate path; otherwise tests use the staged path
in this checkout. Rebuild and prepare the JAR after backend changes. Extension CI builds it once and uses that artifact
for Linux, macOS, Windows, and VSIX packaging whenever code changes.

CI also unpacks the VSIX and runs the implementation tests against its packaged bundle and JAR before uploading it. To
select an unpacked package locally, set `GVY_TEST_EXTENSION_ROOT` to its `extension` directory and run
`pnpm exec vscode-test --grep "Implementation navigation" --fail-zero --forbid-pending` with the candidate JAR
configured.

After preparing the current server, run both suites with:

```bash
pnpm run test:all
```

_Note: Integration tests on Linux require `xvfb`. Using the CI environment or a Docker container is recommended for
headless testing._

**Running Unit Tests** Unit tests cover individual components in isolation:

```bash
pnpm test
```

**Running Integration Tests** Integration tests run within a VS Code Extension Host instance:

```bash
pnpm run test:integration
```

On macOS, long checkout paths can exceed the editor's IPC socket path limit before tests start. Choose a short,
test-owned profile directory with `GVY_TEST_USER_DATA_DIR`:

```bash
GVY_TEST_USER_DATA_DIR="$HOME/.local/state/gvy/vscode-test" pnpm run test:integration
```

Use a separate directory for test settings. The
[shared Jenkins authoring fixtures](../../gls/src/test/resources/fixtures/jenkins-declarative/README.md) describe the
protocol, provider, widget-acceptance and private screenshot evidence paths.

**Debugging Tests** You can debug tests directly in VS Code:

1. Open the Debug view (`Cmd+Shift+D` / `Ctrl+Shift+D`).
2. Select **"Extension Tests"** from the configuration dropdown.
3. Press `F5` to start debugging.

### Manual Testing Checklist

- [ ] Extension activates without errors
- [ ] Groovy files are recognized and highlighted
- [ ] Language server starts successfully
- [ ] Code completion works
- [ ] Diagnostics appear for syntax errors
- [ ] Commands execute without errors
- [ ] Settings changes are applied
- [ ] Extension deactivates cleanly

### File Type Testing

Test with these file types:

- `.groovy` - General Groovy scripts
- `.gradle` - Gradle build files
- `Jenkinsfile` - Jenkins Pipeline files
- `.gvy`, `.gy`, `.gsh` - Alternative Groovy extensions

### Platform Testing

Verify functionality on:

- Linux (primary CI platform)
- Windows (path separator handling, Java detection)
- macOS (Java detection, file permissions)

## Troubleshooting Development Issues

### Extension Won't Start

1. Check VS Code Developer Console (`Help → Toggle Developer Tools`)
2. Verify Java 17+ is installed: `java -version`
3. Check Groovy Language Server JAR exists: `ls -la server/gls.jar`
4. Review extension output panel

### Build Issues

1. Clean build: `rm -rf node_modules client/node_modules && pnpm install`
2. Reset server: `rm server/*.jar && pnpm run prepare-server`
3. Check Node.js version: `node --version` (should be 22+)

### Language Server Issues

1. Check Java installation and PATH
2. Verify server JAR integrity
3. Review server logs in Output panel
4. Try manual server restart: `Groovy: Restart Server`

## Getting Help

- **Issues**: [GitHub Issues](https://github.com/albertocavalcante/gvy/issues)
- **Discussions**: [GitHub Discussions](https://github.com/albertocavalcante/gvy/discussions)
- **Documentation**: Check the [README](README.md) and
  [extension CI workflow](https://github.com/albertocavalcante/gvy/blob/main/.github/workflows/extension.yml)

## Release Process

Releases are automated through Release Please:

1. Make changes using conventional commits
2. Release Please creates/updates a release PR
3. Review the generated changelog
4. Merge the release PR
5. The VSIX is attached to the GitHub Release. Marketplace and Open VSX publication are not configured.

Thank you for contributing to making Groovy development in VS Code better!

## Run the latest green main

Releases lag `main`, so for daily use run `make ext-latest` from a gvy checkout. It installs the extension and server
jar built from the newest `origin/main` commit whose CI passed:

```bash
make ext-latest              # build + install the newest green main
make ext-latest DRY_RUN=1    # show the chosen commit and what would happen
make ext-rollback            # reinstall the previous kept VSIX
```

Then run **Developer: Reload Window**. The build runs in its own clone under `~/.cache/gvy/ext-latest/src`, never in
your worktrees; the clone is marked `.git/ext-latest-owned` and the script refuses any other directory. Only one run
happens at a time (a lock directory under the cache dir; a dead holder's lock is taken over).

A commit counts as green only when its builds actually ran and passed: `CI` needs a passing `Build and Test` job and
`Extension CI` a passing `Build current server` job. When path filters skip a build (the workflow still reports success)
or `Extension CI` did not run, the commit inherits that workflow's state from its parent, so an extension-only commit on
top of a red server commit is not green. Pending, failed and cancelled workflows are never green. The walk goes back up
to 20 commits (max 100) and fails clearly if it cannot establish a green commit.

The command exits early with "already up to date" when the installed server already reports that commit. Before
installing it checks that the built jar reports the target sha and a clean tree, that the VSIX holds that exact jar, and
afterwards that the installed jar is byte-identical. A kept VSIX is reused only after its own `.gls-version` record
matches the commit. The last 3 VSIX files are kept as `~/.local/share/gvy/vsix/gvy-<version>+g<sha7>.vsix` (the
installed one is never pruned; pruning happens after a verified install). Requires `gh` (authenticated), `jq`, `java`,
`pnpm` and `unzip`; Gradle runs through `build-slot` when it is on `PATH`.

| Variable                       | Default                                               | Meaning                                                           |
| ------------------------------ | ----------------------------------------------------- | ----------------------------------------------------------------- |
| `EXT_EDITORS`                  | `code`                                                | Comma list of `code`, `cursor`, `windsurf`, `agy`, `kiro`         |
| `EXT_LATEST_SHA`               | newest green                                          | Build this commit instead (its CI status is still reported)       |
| `EXT_LATEST_ALLOW_UNGREEN`     | `0`                                                   | `1` allows a forced or newest commit without green CI             |
| `EXT_LATEST_MAX_COMMITS`       | `20`                                                  | How many commits to walk back looking for green                   |
| `EXT_LATEST_REQUIRED`          | `CI`                                                  | Workflows (comma list) that must have succeeded                   |
| `EXT_LATEST_PROOF`             | `CI=Build and Test;Extension CI=Build current server` | Job-name prefix that must have run and passed per workflow        |
| `EXT_LATEST_BRANCH`            | `main`                                                | Branch whose history is walked                                    |
| `EXT_LATEST_REPO_URL`          | `origin` of this checkout                             | Clone URL for the build clone                                     |
| `EXT_LATEST_REPO`              | derived from the URL                                  | `owner/repo` used for `gh api` calls                              |
| `EXT_LATEST_SRC_DIR`           | `<cache dir>/src`                                     | Build clone; must be missing or empty, or a clone ext-latest made |
| `EXT_LATEST_OPTIONAL`          | `Extension CI`                                        | Workflows that must succeed only if they ran                      |
| `EXT_LATEST_KEEP`              | `3`                                                   | VSIX files kept for rollback                                      |
| `EXT_LATEST_CACHE_DIR`         | `${XDG_CACHE_HOME:-~/.cache}/gvy/ext-latest`          | Holds the build clone (`src/`)                                    |
| `EXT_LATEST_VSIX_DIR`          | `${XDG_DATA_HOME:-~/.local/share}/gvy/vsix`           | Kept VSIX files                                                   |
| `FORCE=1`                      | off                                                   | Rebuild and reinstall even when up to date                        |
| `ROLLBACK_SHA` (rollback only) | previous build                                        | Reinstall the kept VSIX for this sha prefix                       |

`make ext-rollback` steps back one build from what is installed: the next older kept VSIX in build order (run it again
to go further back; `ROLLBACK_SHA` picks a specific one). Run `make ext-latest` to return to the newest. Running this
periodically (launchd, cron, a login item) is up to you; the repository ships no scheduler. For a prebuilt daily
snapshot, use the
[nightly download instructions](https://github.com/albertocavalcante/gvy/blob/main/docs/installation.md#nightly-download).
An automatic nightly update channel in the extension remains follow-up work in
[#1736](https://github.com/albertocavalcante/gvy/issues/1736).

## Install an exact main commit from CI

For a current `main` snapshot, reuse its source-built server and VSIX without a local Gradle or extension build:

```sh
node editors/code/tools/gvy-install.js --ref main --wait 600 --json
# Equivalent direct entrypoint:
node editors/code/tools/install-extension.js --from-ci --ref main --wait 600 --json
```

This mode needs Node 24+, authenticated `gh`, Java 21+, and a compatible VS Code `code` command. It supports macOS and
Linux. Unlike a local source build, it does not need Gradle, pnpm dependencies, or a separate build checkout.

`--ref` accepts `main` or a lowercase, full 40-character commit SHA. The installer resolves `main` once. It selects both
artifacts from the same successful main-push Extension CI run for that SHA, verifies GitHub's artifact digests, verifies
the bundled server and its clean source identity, checks editor compatibility, and smoke-checks the server before
installation. It then verifies the actual installed server and client hashes and extension manifest. A cached no-op
rechecks the installed files and current editor compatibility. A matching package version alone does not make an
installation current.

The fixed wait limit bounds polling. If the selected run is pending, missing, canceled, or failed, the JSON result
records that state and the receipt needed to resume. Resume that receipt to keep the selected SHA; rerunning a fresh
`--ref main` selects a new snapshot. Use `--from-ci --resume <receipt> --wait 600 --json`, preserving a custom
`--state-root` and local configuration. An explicit `--ref <full-40-character-SHA>` also selects that exact commit. The
command never substitutes a release or an older green commit. Extension CI success does not establish that the broader
project CI has passed.

Resume keeps the original CI run attempt as well as the SHA. A failed or canceled run does not become successful by
waiting. If that run is rerun, start a fresh invocation with `--ref <saved-full-SHA>` to verify the new attempt without
following a newer `main` commit.

Use `--java-home` to select an installed JDK, `--installer code` to select VS Code, `--state-root` for artifact and
receipt storage, and `--bin-dir` for the standalone `gvy` command. The command preserves unrelated files and reports a
conflicting or shadowed command. `--package-only` downloads, verifies, and smoke-checks the pair without changing the
editor or standalone command. To install a previously verified package-only selection, resume its receipt without
`--package-only`. Capture stderr in a local log when using `--json`; normal stdout contains the result.

The installer keeps the verified runtime, paired VSIX, and receipt for resuming or recovery. The standalone command's
symlink changes atomically; the editor CLI's installation is a separate operation. Selecting another valid JDK for the
same commit creates a separate launcher before changing the active link. A partial failure must be resumed or recovered
before reporting success. A failure during final receipt or cleanup work does not imply rollback. After an update, run
**Developer: Reload Window** in an existing VS Code window; file verification does not establish which server that
window has loaded.

JSON failures report the primary error and, when available, stage and receipt path. `installed: true` means activation
was verified before a later failure; it does not turn `success: false` into success. `receiptError` and `cleanupError`,
when present, identify additional finalization failures. Preserve that evidence and inspect any retained lock before
retrying.

The macOS state root defaults to `~/Library/Application Support/gvy/source-installs`; Linux uses
`${XDG_STATE_HOME:-~/.local/state}/gvy/source-installs`. CI receipts and commit directories live in its `ci-v1`
subdirectory. Older manual installations are preserved and are not automatically adopted as tool-owned commands.

This CI path is for supported POSIX installations using VS Code. For a requested local checkout or local changes, use
the source-build command below. For a policy that chooses the newest fully green commit, use
[the green-main workflow](#run-the-latest-green-main).

## Build and install this checkout

From the repository root:

```sh
make ext-doctor
make ext-vscode-source
```

The source command builds and stages the current checkout's server, runs its CLI and LSP startup/shutdown smoke checks,
installs locked extension dependencies, runs helper checks and unit tests, and packages the extension. Before
installing, it verifies that the VSIX contains the exact staged server and compiled client. It never falls back to a
release, nightly, or another checkout. It does not fetch Git updates; select the desired revision first. Local changes
are allowed and reported as `dirty` in the receipt.

Prerequisites: JDK 21+, Node 24+, pnpm 12+, Git, and a compatible VS Code CLI. Set `JAVA_HOME` to the build JDK. Build
storage and the Gradle cache need at least 1 GiB free each; a cold build may need more. Choose another build location
when space is limited:

```sh
node editors/code/tools/install-extension.js --from-source \
  --build-root /path/with-space/build \
  --java-home /path/to/jdk21 --installer code --json 2>source-build.log
```

`GVY_BUILD_ROOT` is the environment equivalent of `--build-root`. The default is `editors/code/dist/source/`.
`GRADLE_USER_HOME` remains authoritative when set; otherwise the command keeps its Gradle cache inside the build root.
The command checks the requested editor before building and never substitutes another editor. It leaves Java and editor
settings unchanged.

The build root contains `artifacts/gvy-source.vsix` and `artifacts/install-result.json` with the checkout SHA, dirty
status, versions, artifact hashes, and final stage. `--json` emits one result object on stdout; command logs go to
stderr. For a failed build, inspect the reported stage and log. `--package-only` builds and verifies without installing.
`--doctor` checks prerequisites without building, although it may create build/cache directories.

A source installation holds guards in the extension directory and build root. Concurrent installs fail rather than
sharing intermediate files. If an interrupted process leaves `.source-install.lock`, inspect its `owner.json` and verify
the recorded process has stopped before removing that guard and retrying.

To reinstall an existing package without building:

```sh
node editors/code/tools/install-extension.js --vsix /path/to/gvy-source.vsix --installer code
```

This uses VS Code's normal extension replacement operation. Keep a previous VSIX if you need to roll back; build and
verification failures do not invoke the editor installer. The source command retains its build/cache for fast repeat
runs.

## Verify the stable release in an isolated editor

The release probe checks the published v0.5.4 VSIX in VS Code 1.146.0 on macOS or Linux with Java 17. It verifies the
installed client/server bytes and the running Java process, then requests the quickstart hover through the editor API.
It does not replace the exact-main installer or test Gradle, restricted repositories, Jenkins, Spock, or visual UI
behavior. The stable bundle still reports `0.4.8-SNAPSHOT`; keep
[#1751](https://github.com/albertocavalcante/gvy/issues/1751) visible.

Run from `editors/code`, with `JAVA_HOME` explicitly selecting Java 17 and a compatible `code` command on `PATH`:

```bash
export GVY_VERIFY_ROOT="$(mktemp -d /tmp/gvy-j17.XXXXXX)"
export GVY_VERIFY_JAVA_HOME="$JAVA_HOME"
export GVY_VERIFY_VSIX="$GVY_VERIFY_ROOT/gvy-0.5.4.vsix"
export GVY_VERIFY_RECEIPT="$GVY_VERIFY_ROOT/receipt.json"
export GVY_VERIFY_TOOL="$PWD/tools/verify-release-editor.js"
gh release download v0.5.4 --repo albertocavalcante/gvy \
  --pattern gvy-0.5.4.vsix --dir "$GVY_VERIFY_ROOT"
node <<'JS'
const fs = require('node:fs');
const path = require('node:path');
const root = process.env.GVY_VERIFY_ROOT;
for (const dir of ['profile/User', 'extensions', 'driver', 'project', 'tmp']) {
  fs.mkdirSync(path.join(root, dir), { recursive: true });
}
fs.writeFileSync(path.join(root, 'driver/package.json'), JSON.stringify({
  name: 'gvy-release-proof', publisher: 'local', version: '0.0.0',
  engines: { vscode: '^1.146.0' }
}));
fs.writeFileSync(path.join(root, 'project/Hello.groovy'), require(process.env.GVY_VERIFY_TOOL).fixture);
fs.writeFileSync(path.join(root, 'profile/User/settings.json'), JSON.stringify({
  'groovy.languageServer.javaHome': process.env.GVY_VERIFY_JAVA_HOME,
  'groovy.server.vmargs': ['-Xmx512m'], 'groovy.update.checkOnStartup': false,
  'update.mode': 'none', 'extensions.autoUpdate': false, 'extensions.autoCheckUpdates': false,
  'telemetry.telemetryLevel': 'off', 'security.workspace.trust.enabled': false,
  'workbench.startupEditor': 'none'
}));
JS
TMPDIR="$GVY_VERIFY_ROOT/tmp/" code --user-data-dir "$GVY_VERIFY_ROOT/profile" --extensions-dir "$GVY_VERIFY_ROOT/extensions" \
  --install-extension "$GVY_VERIFY_VSIX" --force
TMPDIR="$GVY_VERIFY_ROOT/tmp/" code --new-window --wait --disable-gpu --skip-welcome --skip-release-notes --disable-workspace-trust \
  --user-data-dir "$GVY_VERIFY_ROOT/profile" --extensions-dir "$GVY_VERIFY_ROOT/extensions" \
  --extensionDevelopmentPath="$GVY_VERIFY_ROOT/driver" \
  --extensionTestsPath="$GVY_VERIFY_TOOL" "$GVY_VERIFY_ROOT/project"
```

Run this procedure interactively. The internal editor operations have deadlines, but `code --wait` has no outer
startup/shutdown deadline. If the run has not completed after two minutes, stop it and close only its isolated window
and server. Do not treat a timeout or missing receipt as success.

Require both a zero editor exit and `success: true` in the receipt. Keep logs and the receipt privately: they contain
local paths and process details. This synthetic project disables workspace trust only inside its disposable profile.
Record `code --version`, the probe source revision, and complete diagnostics beside the receipt. The VSIX tag does not
establish the bundled server's source revision; report that limit rather than assigning the tag's commit to its JAR.

The released extension can leave its JVM running after the editor exits. After the test, verify that processes
referencing `GVY_VERIFY_ROOT` have stopped. Close any remaining owned test window and server before removing the
profile. Preserve the receipt and relevant logs outside the temporary directory, then remove only that owned directory.
Do not change the normal editor profile, standalone command, or extension directory.

When refreshing these pins, verify the release assets, editor compatibility, actual server version and quickstart
fixture together. Never turn the historical mismatch into an expected result for a newer release.
