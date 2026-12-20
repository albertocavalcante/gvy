# Native Claude Code regression replay

Replays five bounded interactive LSP cases against exact public fixture revisions (Jenkins, Gradle, Spock and Grails).
Only the disposable fixture copies are edited. The launcher denies project execution. The harness records wire messages
with monotonic timestamps, redacted model transcripts and tool outcomes in a caller-selected directory.

Dependencies are Claude Code, Java 17+, Bash, Python 3, jq, rg, unzip, shasum, GNU timeout, gh and Git. The default
configuration and home are temporary. Authenticate using environment-based authentication (for example, an API key
provided privately to the process). A real run makes model calls. Keep output private until reviewed.

If you use a login-based test configuration, initialize a dedicated directory with Claude Code using
`CLAUDE_CONFIG_DIR=/absolute/path/to/test-config`, authenticate there, and create an empty `.gvy-claude-replay` marker
inside it. Set `GVY_CLAUDE_TEST_CONFIG` to that directory for the replay. Claude Code may mutate this dedicated
configuration. The runner rejects the normal active configuration and its subdirectories. Do not supply an owner
profile.

Use the regular `claude` CLI. `GVY_CLAUDE_BIN` may select an alternative executable or dedicated wrapper; the wrapper
must honor the runner's temporary HOME and CLAUDE_CONFIG_DIR, avoid loading other credentials or state, and pass through
CLI arguments. Calling `claude-as` directly overrides configuration isolation and is rejected. A custom profile launcher
needs its own separately verified isolation setup.

```sh
# Resolve exact current main, fail before model calls if its server artifact is unavailable
commit=$(gh api repos/albertocavalcante/gvy/commits/main --jq .sha)
GVY_PREPARE_ONLY=1 tools/claude-code/run.sh "$commit" /absolute/path/to/empty-output
# Use a NEW empty output directory for the live replay
tools/claude-code/run.sh "$commit" /absolute/path/to/empty-replay-output
```

To run only selected cases, set `GVY_CASES=jenkins,spock` (allowed names: jenkins, gradle, spock, unopened, grails). The
default executes all five in their fixed order.

For an archived exact-main artifact, set `GVY_CI_ARCHIVE` and `GVY_CI_METADATA` to the ZIP and its original GitHub
artifact JSON. The runner verifies the digest, commit and embedded version stamp before running Claude. Keep the
artifact metadata from the producer workflow and record its job and workflow conclusions. The artifact pin in the plugin
records an independently verified server build, and is intentionally updated only through review.

The first run probes extensionless Jenkinsfile routing and definition/hover/reference/symbol calls, plus Gradle hover
and a second workspace directory. The following two probe opened and unopened Spock edit diagnostics. The last probes
cross-file Grails definitions and references. Agent tool selection varies, so inspect actual LSP responses and
timestamps as well as the model summary; a successful transcript exit does not certify semantic correctness.
