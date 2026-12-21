# VS Code native-client matrix runner

The runner exercises the genuine packaged gvy extension through VS Code's extension test host and registered editor
providers. It needs the installed VS Code executable, a CI-produced VSIX, the verified SHA-256 of that VSIX and its
embedded server JAR, Java 17+, Node 22+, `unzip`, and source-only scenario workspaces. From `editors/code`, build the
small strict-TypeScript runner using the existing pinned development dependencies. On Linux provide a running X display,
for example with `xvfb-run -a`. The runner requires no Groovy project compiler or extension compilation. Its CommonJS
output is produced by the TypeScript compiler and runs inside the installed editor.

```sh
pnpm exec tsc -p tools/client-matrix/tsconfig.json
node tools/client-matrix/out/run.cjs "$CODE_EXECUTABLE" "$VSIX" "$VSIX_SHA256" \
  "$JAR_SHA256" "$JAVA_HOME" ../../tools/client-matrix/scenarios.json "$SOURCE_ROOT"
```

`SOURCE_ROOT/<project.id>/<project.file>` is the materialized shared scenario source. An optional trailing project ID
selects one test project. The runner copies each source into a separate private, disposable workspace, verifies package
identity and embedded JAR hash, accepts only simple `.groovy` file names and unique project IDs, uses a fresh user-data
and extensions directory with autosave disabled, and disables the built-in Groovy extension to avoid ambiguous
providers. Build files, build wrappers, settings, Git metadata and associated executables are excluded. The language
server's Java heap is capped at 512 MiB and its `user.home` is private. These restrictions deliberately exercise
syntax/source behavior on real-world Groovy text without trusting or importing third-party builds. The VS Code client
trust-protocol adoption is tracked in [gvy#2637](https://github.com/albertocavalcante/gvy/issues/2637).

The host probes the automatic activation path, then checks editor hover, definition, exact reference ranges (including
declarations), rename preview and application, formatting idempotence and diagnostics. It reconstructs a fresh text-only
rename from the exact expected unique ranges, applies it in memory, checks the independently constructed renamed source,
and restores the original. It checks the raw rename response for other-file or resource operations and verifies any
document version against the version captured before the request. Formatting must preserve all non-whitespace characters
in these samples. Diagnostics must report the injected `Unclosed '('` error and clear it on restoration. It never saves
the fixture and verifies on-disk byte hashes and receipt identity. The trace gate requires successful
`textDocument/formatting` responses for both requests. VS Code's API may return `undefined` when the server responds
with no edits. The runner accepts this no-op only when the provider trace confirms successful replies and the second
application leaves the text unchanged.

The runner emits a JSON receipt with all capabilities and statuses. Exit code 1 means any failed or blocked capability
or runtime error. It bounds host duration and records initialization, graceful LSP shutdown, editor exit status and any
forced cleanup. An expected test failure can return editor exit code 1. An unexplained exit, signal, forced cleanup or
missing lifecycle trace is reported as an error. It stops the language server and cleans the owned editor process group.
If process-group exit cannot be verified, the runner records the retained scratch directory and stops starting new
editors.

## CI integration and current coverage

`editors/code/.vscode-test.mjs` already uses the official extension test harness and extensions CI's `Package` job runs
tests against the unpacked VSIX, verifying the embedded JAR checksum. The current runner uses that same extension host
mechanism with test code with no additional package dependencies. The native matrix workflow uses the existing VS Code
test-electron dependency, version 1.144.0, and `Xvfb` on `ubuntu-24.04`. The extension CI uploads `vsix` only from the
Linux package job. Run this cross-client matrix nightly or explicitly on a successful published main artifact, with no
additional pull-request matrix. Share the artifact with all clients. The three isolated editor runs took approximately
40–55 seconds wall-clock on the Mini, excluding CI artifact generation, download and machine setup. Budget 2–3 hosted
Linux job minutes per nightly matrix row (cold editor download may add time). Record the actual hosted duration before
optimizing.

The initial verified runtime was VS Code 1.148.0 arm64 (`661626d0e72f97806550790a98fb87116c9db825`), gvy 0.5.5 VSIX from
[Extension CI 50685161255](https://github.com/albertocavalcante/gvy/actions/runs/50685161255), head
`045174392b7ca0aa6c79f337c4ece9a83df146ab`, JDK 21.0.13.1. The frozen requested main
`4acd64bab7a5363990c30048b34c01eede8ecc09` had a cancelled Extension CI run `50691135934` with no jobs and no artifact.
Results on the older verified artifact are provisional.

| Project                | Hover | Definition | References | Rename | Format | Diagnostics |
| ---------------------- | ----- | ---------- | ---------- | ------ | ------ | ----------- |
| Greeter fixture        | Pass  | Pass       | Pass       | Pass   | Pass   | Pass        |
| Spock DataDrivenSpec   | Pass  | Pass       | Fail       | Fail   | Pass   | Pass        |
| Jenkins externalMethod | Pass  | Pass       | Pass       | Pass   | Pass   | Pass        |

The Spock reference and rename previews omit `Person(name: ...)` named argument keys at zero-based 46:15 and 47:15. Only
field declaration 51:11 and use 53:6 were returned. The actual rename would leave those constructor calls using the old
property name. This also reproduces in Neovim and is a shared server behavior. See
[#3044](https://github.com/albertocavalcante/gvy/issues/3044). The unsafe Spock edit was withheld; validated fixture and
Jenkins edits were applied in memory and restored.

The original equivalent JavaScript runner and the converted TypeScript runner use the same native APIs. The default
managed shell sandbox prevented Code from starting (`SIGABRT` before the extension host). An authorized isolated native
launch completed the suite. No real workspace, account or existing editor profile was modified, and no builds ran on the
Mini.
