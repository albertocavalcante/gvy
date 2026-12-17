# Groovy highlighting capture receipts

A missing editor result can make a comparison look better simply by reducing the number of targets.
[The capture module](highlight_capture.py) fixes the list of attempts before invoking the observer. `verify` accepts
only a matching terminal index and the exact set of receipts and payloads. A structurally complete run can still contain
wrong tokens or identical colors for different roles.

## Run the controls

From the repository root, using the pinned Python dependencies, run

```bash
uv sync --locked --project .reuse
uv run --offline --locked --project .reuse python -m unittest tools.quality.test_highlight_capture
```

The [tests](test_highlight_capture.py) use synthetic observations. They exercise the real writer in private temporary
directories and inject failures before receipt and index publication. They launch no editor or server.

## What the controller supplies

Use a fresh 128-bit lowercase hex nonce per experiment, including after a failed run. Select
[the reviewed corpus](../perf/bench/corpus/highlighting.json) from the protected revision and verify its SHA-256 before
running. The corpus digest, case ID and document version select the exact source. Only Edit has versions 2 and 3.
Version 3 restores the initial bytes while retaining a distinct identity.

| Input              | Required identity                                                                                                                                                                             |
| ------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Base and candidate | Each has its own 40-digit commit and tree IDs plus SHA-256 of the product artifact or artifact manifest. Start from clean builds.                                                             |
| Tools and rubric   | Independent SHA-256 digests of the protected measurement bundle and reviewed expectations. Keep the underlying manifests with the run.                                                        |
| Cell               | Case, version, variant, observation stage, theme digest or explicit absence, profile digest and replicate. Both revisions run every cell.                                                     |
| Profile            | Hash a frozen manifest including platform, runtime and editor identities where applicable, language, classpath, settings, locale, font, scale, cache state, clock policy and deadlines.       |
| Theme              | Hash the resolved theme manifest including contribution ID, extension version and content, inherited sources, user overrides and semantic settings. Identical display names are insufficient. |
| Observer           | Bind the job attempt to the invocation. Compute `context_digest` from the observed build, cell and tools. Echoing expected fields cannot establish actual identity.                           |

For isolated syntax use A (stock) or B (gvy) with stage `syntax` and no theme. A raw server cell uses `lsp` and no
theme. Rendered A and B are settled lexical controls. C through F and `live` represent separately pinned overlay
variants, with first and settled observations kept distinct. Store each intervention definition in the tools manifest.
Give each additional theme its own cells on both sides. Compare revisions within a single theme. Report coverage changes
when the inventory changes.

## Writing and checking evidence

1. Create one private, controller-owned directory outside Git on a POSIX filesystem. Pass an absolute, resolved path
   with owner-only permissions. Keep the directory and its ancestors protected from concurrent writers.
2. Call `record(plan, root, observe)`. It reserves `highlight-<nonce>` exclusively, writes the plan and incomplete
   index, and writes an interrupted receipt before each observer call. It publishes each private payload before its
   receipt and replaces the index last. A write failure leaves the run unverified. The guarantee covers process
   interruption on a filesystem with atomic replacement. It does not establish durability after power loss.
3. Read only bounded files from the private run. For each expected attempt supply the original receipt bytes and payload
   bytes as an `Evidence` object, using empty bytes for an absent failure payload. Supply the trusted plan, original
   index bytes and tuple of rows to `verify`. Reject missing files, extra attempts, symlinks or a mismatch. Do not
   reconstruct a missing index from the remaining files. `terminal_index` is a producer operation.
4. `Invalid` means the evidence cannot be verified. A valid audit with `complete=False` identifies blocked attempts.
   Preserve these, including timeouts. Only a separate evaluation of a healthy observer's private trace can establish a
   product delivery failure. A positive audit says all requested payloads were recorded.

A controller using `schedule` and `seal` directly may preserve one diagnostic child after an independently confirmed
prelaunch `runner-lost` outcome. Use `job.retry()` with the same context and the same monotonic clock origin. Include
the original attempt. The retry cannot clear the original failure. The sequential writer never retries automatically.

Limits are 4,096 unique cells, two primary attempts per cell, 1,024 receipt bytes, 2 MiB of index data, 4 MiB per
payload, 64 MiB total payload and one day of relative nanoseconds. Bound observation and file reads before allocating
data. The audit checks supplied bytes in memory. The trusted observer owns process isolation, timeout enforcement,
payload schema and collection limits.

Keep the whole run private. Receipts contain only fixed metadata and digests. Payloads may include sensitive data. Never
execute them or attach them to public reports. Unsigned hashes detect mismatches but cannot authenticate a replacement
of both the observations and their index. A trusted observer and protected evidence transport are required before using
these results as a product gate.

## Compare normalized measurements

Run the [comparison controls](test_highlight_compare.py) with
`uv run --offline --locked --project .reuse python -m unittest tools.quality.test_highlight_compare`. The Ubuntu smoke
job exercises both modules. Its synthetic controls are independent of the editor and server.

The [evaluator](highlight_compare.py) accepts typed synthetic observations. Use its `RUBRIC` for the plan and keep the
reviewed corpus bytes unchanged. The tools digest must bind the evaluator and adapter versions. For each job, preserve
`Trace.encode()` as the private payload. Pass the original index, trusted plan and corpus to `compare`, together with a
tuple of `Sample` objects pairing each original receipt and payload with its trace. Use `None` when no trace exists. A
changed payload, unknown plan or lost receipt cannot earn an improvement. A bad observer on one side leaves the other
side's verified facts visible.

| Probe                    | Meaning                                                                                                                                                                                                                                                                                                                                      |
| ------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| A and B                  | Check every reviewed syntax ID against its measured lexical category. Use `plain` for an observed absence of classification. A missing observation remains unknown. These controls cannot contain semantic tokens.                                                                                                                           |
| LSP and overlay variants | Supply sorted, nonoverlapping, whole-document tokens using half-open UTF-8 byte offsets on scalar boundaries. Check exact roles, required modifiers and all intersections with forbidden regions. Unlabelled spans are unscored.                                                                                                             |
| Parameter style          | Supply three SHA-256 digests of the full style at the reviewed declaration, reference and method, in that order. Only run this rubric where the theme should distinguish the roles. Require a separate positive discriminator and a distinct use and method. No decision depends on a particular hue.                                        |
| Edit version 2           | Require both retained declarations. After deleting `trim()`, only punctuation and whitespace follow the use of `who`. Reject semantic overlays there. Score all four roles again on undo. This alone cannot prove binding or full fresh-open parity.                                                                                         |
| Delivery                 | Require a healthy observer, positive control and witnessed dispatch. A timeout needs both the matching receipt status and observed deadline. Require the same failure signature in at least two matched trials with candidate delivery each time before reporting a delivery improvement. Missing dependent comparisons still block the run. |

A timeout signature must identify a reviewed failure condition, including the deadline policy and phase. Exclude
incidental timestamps, attempts and replicate numbers. The evaluator assumes the trusted adapter checked these facts
against the original trace. It cannot deduce observer health or the failure cause from a missing payload.

`Report.json()` preserves per-cell counts, byte ranges, source and attempt identities, decisions and the independent
facts. `Report.markdown()` groups rows by cell and abbreviates theme and profile hashes. Neither aggregates themes into
extra independent cases. Keep the index, plan and private trace for replay.

For example, moving the missing `BigDecimal` from a property to a return type leaves the hit count unchanged.

| Invoice target | Base    | Candidate | Decision  |
| -------------- | ------- | --------- | --------- |
| Property type  | Missing | Class     | Improved  |
| Return type    | Class   | Missing   | Regressed |

The report blocks this synthetic pair. It also blocks a changed failure, an existing deficit or unknown evidence. A pure
paint change is reported separately. This version has no exceptions or admission policy for known failures, no raw
editor or protocol decoder, and no assertion of human preference.
