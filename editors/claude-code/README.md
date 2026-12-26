# gvy for Claude Code

Use Claude Code's native LSP tool with gvy for Groovy, Gradle and Jenkins Pipeline navigation.

## Install

On macOS or Linux, install Java 17 or newer, `jq`, `unzip`, a SHA-256 utility (`sha256sum` or `shasum`), and the
authenticated GitHub CLI. This development plugin pins a verified main CI server artifact. GitHub Actions artifacts
expire, so install while the pinned artifact is available or use a previously saved archive matching both hashes in
[pin.json](pin.json). The current pin is main commit `b2fe86ef`, with a successful server producer in
[Extension CI](https://github.com/albertocavalcante/gvy/actions/runs/50690286665). Full workflow validation was pending
when the artifact was pinned. The archive expires December 21, 2026 at 23:04 UTC. Exact current-main qualification is
tracked in [#3052](https://github.com/albertocavalcante/gvy/issues/3052).

From a gvy checkout, install the server before enabling the plugin:

```sh
./editors/claude-code/scripts/gvy-server install
claude plugin marketplace add "$PWD"
claude plugin install gvy-lsp@gvy
```

For a GitHub-hosted marketplace, use `claude plugin marketplace add albertocavalcante/gvy`. Install the pinned server
from the same checkout revision as the catalog. Restart Claude Code, open a Groovy project, and ask for a definition or
document outline using the LSP tool.

To test the plugin without persistent installation:

```sh
claude --plugin-dir /absolute/path/to/gvy/editors/claude-code
```

The launcher selects `GVY_CLAUDE_JAVA`, then `$JAVA_HOME/bin/java`, then `java` on PATH. It verifies the cached JAR
before launching with a 1 GiB heap and `--trust-from-client`. The manifest denies execution authority, so build import
requiring project execution is disabled. The launcher reserves stdout for protocol messages.

| Environment variable | Purpose                                                                       |
| -------------------- | ----------------------------------------------------------------------------- |
| `GVY_CLAUDE_JAVA`    | Java executable path                                                          |
| `JAVA_HOME`          | Java home used when the explicit executable is absent                         |
| `GVY_CLAUDE_CACHE`   | Server cache, defaulting to `${XDG_CACHE_HOME:-$HOME/.cache}/gvy/claude-code` |

Extensions include `.groovy`, `.gvy`, `.gy`, `.gsh`, `.gradle`, `.gdsl`, `.jenkinsfile` and `.Jenkinsfile`. The native
client's routing does not cover extensionless Jenkinsfile
([#3045](https://github.com/albertocavalcante/gvy/issues/3045)). The Claude LSP tool has no rename operation. Known
client limitations include [diagnostic context delivery](https://github.com/albertocavalcante/gvy/issues/3046) and
[additional workspace directories](https://github.com/albertocavalcante/gvy/issues/3047). See
[Claude Code's code intelligence guide](https://code.claude.com/docs/en/plugins/code-intelligence).

## Update

Update the checkout and install its server first. Refresh and update the installed plugin, then restart the session:

```sh
./editors/claude-code/scripts/gvy-server install
claude plugin marketplace update gvy
claude plugin update gvy-lsp@gvy
```

A cache entry remains usable after artifact expiry. To install the original build from a saved archive:

```sh
./editors/claude-code/scripts/gvy-server install /absolute/path/to/verified-artifact.zip
```

The installer validates the archive digest, extracted JAR digest and (for an online install) GitHub's artifact metadata
including the source commit and run. It installs atomically in a commit-specific cache. Server startup never performs
network installation or substitutes a moving build.

## Maintain the pin

Use a successful `Build current server` job in Extension CI on the intended main revision, and record whether the full
workflow has passed. Verify the ZIP against GitHub's artifact digest, compute the extracted JAR hash, and check the
JAR's `version.properties` for the full commit, clean main build, and CI run URL. Update `pin.json`, bump the plugin
manifest version, and validate both manifests. See [the replay harness](../../tools/claude-code/README.md) for
reproducible qualification and pin evidence.
