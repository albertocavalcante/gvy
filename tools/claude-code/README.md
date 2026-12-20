# Native Claude Code regression replay

Replays five bounded interactive LSP cases against exact public fixture revisions (Jenkins, Gradle, Spock and Grails).
Only the disposable fixture copies are edited. The launcher denies project execution. The harness records wire messages
with monotonic timestamps, redacted model transcripts and tool outcomes in a caller-selected directory.

Dependencies are Claude Code, Java 17+, Bash, Python 3, jq, rg, unzip, shasum, GNU timeout, gh and Git. Use an
authenticated test configuration via `GVY_CLAUDE_TEST_CONFIG` or environment-based authentication; the default
configuration and home are temporary. A real run makes model calls. Keep output private until reviewed.

```sh
# Resolve exact current main, fail before model calls if its server artifact is unavailable
commit=$(gh api repos/albertocavalcante/gvy/commits/main --jq .sha)
GVY_PREPARE_ONLY=1 tools/claude-code/run.sh "$commit" /absolute/path/to/empty-output
# Use a NEW empty output directory for the live replay
tools/claude-code/run.sh "$commit" /absolute/path/to/empty-replay-output
```

For an archived exact-main artifact, set `GVY_CI_ARCHIVE` and `GVY_CI_METADATA` to the ZIP and its original GitHub
artifact JSON. The runner verifies the digest, commit and embedded version stamp before running Claude. Keep the
artifact metadata from the producer workflow and record its job and workflow conclusions. The artifact pin in the plugin
records an independently verified server build, and is intentionally updated only through review.

The first run probes extensionless Jenkinsfile routing and definition/hover/reference/symbol calls, plus Gradle hover
and a second workspace directory. The following two probe opened and unopened Spock edit diagnostics. The last probes
cross-file Grails definitions and references. Agent tool selection varies, so inspect actual LSP responses and
timestamps as well as the model summary; a successful transcript exit does not certify semantic correctness.
