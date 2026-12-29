<!--
Scale this description to the change: a small fix may only need a short paragraph and verification lines.
Delete these comments and omit any optional section that does not apply.
Write so both maintainers and readers unfamiliar with this module can understand what broke, why it matters,
and why this approach was chosen. See CONTRIBUTING.md and docs/visual-writing.md for conventions.
Keep private host aliases, local machine paths, and raw logs out of public PR descriptions.
-->

## Problem & motivation

<!--
Start with 1-3 sentences of plain-language context: which part of gvy is affected, what breaks or degrades
today (concrete trigger and user/protocol impact), why fixing it matters, and what this PR solves.
Include a minimal Groovy/LSP/config example or a compact Problem -> Fix -> Test table when it clarifies
the scope. Link issues (`Fixes #123`, `Part of #123`) or note if this is a standalone fix.
-->

## Design & tradeoffs

<!--
Optional for trivial fixes; include for behavioral, architectural, concurrency, or multi-file changes.
Summarize how the solution works so a reviewer is oriented before opening the diff. Note alternatives
considered, why this approach was chosen, and any deliberate non-goals or tradeoffs.
-->

## Verification

<!--
List exact commands, environment (OS/arch and compile/test JDKs; note that JDK 21 runs do not verify the
minimum JDK 17 runtime), pass/skip counts, and which regression test(s) failed before the fix.
State clearly what was NOT run locally (e.g., full suite, `:tests:e2eTest`, Bazel, REUSE, or CI).
For `perf(...)` changes, include Before/After measurements with caveats, or state that no wall-time
speedup is claimed.
-->

-

## Risks, compatibility & known gaps

<!--
Optional; omit if none. Call out behavior/API/LSP/CLI/cache-format changes, concurrency or performance
risks, rollback considerations, and any deferred work (`FIXME(#n)` / `TODO(#n)`). Do not hide failures or
gaps inside `<details>`.
-->
