# Cross-client behavior matrix

One scenario defines comparable editor-native checks for hover, definition, references, rename, formatting and
diagnostics. It uses zero-based UTF-16 positions and pins public source snapshots. The Spock field oracle covers four
required property positions and names the separate interpolation issue. The shared format is intentionally smaller than
the gvy E2E and lspeak protocol scenario DSLs. Both existing tools address server messages; this matrix drives the
actual editor APIs.

## Neovim

Requires Neovim 0.12.6, Java 17+, `gh`, `jq`, Bash, Git, `unzip` and `shasum`. From the repository root:

```sh
set -e
scratch=$(mktemp -d)
printf '%s\n' "${scratch}"
# Use a CI-published main SHA, not an unverified local JAR.
tools/client-matrix/download-ci.sh albertocavalcante/gvy "$MAIN_SHA" "$scratch/artifact"
tools/client-matrix/prepare.sh tools/client-matrix/scenarios.json "$scratch/workspaces"
mkdir -p "$scratch/home" "$scratch/data" "$scratch/state" "$scratch/cache"
GVY_SCENARIO="$PWD/tools/client-matrix/scenarios.json" \
GVY_WORKSPACES="$scratch/workspaces" GVY_JAR="$scratch/artifact/gls.jar" \
GVY_SERVER_HOME="$scratch/home" GVY_RESULTS="$scratch/neovim.json" \
XDG_DATA_HOME="$scratch/data" XDG_STATE_HOME="$scratch/state" XDG_CACHE_HOME="$scratch/cache" \
  nvim --headless -u NONE -i NONE -l tools/client-matrix/neovim/run.lua
```

The downloader verifies successful Extension CI run identity, archive digest and embedded server commit. Missing or
mismatched artifacts fail closed. The source preparer uses shallow pinned fetches and copies only selected Groovy files
into private workspaces. The runner starts a new built-in Neovim LSP session per project, with server execution
explicitly denied and a private JVM home. It uses the native client request, diagnostics and edit utilities. No source
changes are saved. Preserve the JSON receipt, versions and hashes, then remove the task-owned scratch directory.

Each project reports startup, shutdown and six provider checks. Exit code 1 means a failed or blocked check. The two
Spock references/rename expectations currently fail against CI main `045174392b7ca0aa6c79f337c4ece9a83df146ab`
([#3044](https://github.com/albertocavalcante/gvy/issues/3044)); the cases remain executable. The automated schedule
intentionally reports failures. A missing exact main artifact is blocked, never silently replaced by an older JAR. The
initial two real-source projects exercise source behavior without importing their builds. A separate full-workspace
performance control can use the pinned clones with explicit denied execution; see
[#1564](https://github.com/albertocavalcante/gvy/issues/1564) and
[#2232](https://github.com/albertocavalcante/gvy/issues/2232).

The GitHub Actions workflow runs native Neovim and VS Code daily or when explicitly dispatched on main, using one
verified artifact pair. It publishes a combined JSON matrix with per-client startup, shutdown, and provider results.
Only matrix-path PRs get the lightweight scenario/shell validation and standalone VS Code driver tests. The
[CI rollout issue #3048](https://github.com/albertocavalcante/gvy/issues/3048) tracks VS Code, Zed and JetBrains
native-client integration, artifact availability, and resource budgets.
