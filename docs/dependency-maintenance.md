# Temporary dependency maintenance

Temporary forks, patches and resolver escapes require owned retirement work on the
[gvy issue board](https://github.com/albertocavalcante/gvy/issues). A successful cached build does not show that a
workaround is still necessary. The `Dependency Maintenance` workflow checks the checked-out declarations and review
dates on every PR, main push and daily schedule, without a JVM build or dependency resolution. Review expiry is a
scheduled check; it blocks a pull request only when that pull request is affected (see [Review expiry](#review-expiry)).

Run it locally:

```bash
node --test tools/ci/dependency-maintenance.test.mts
node tools/ci/dependency-maintenance.mts
node tools/ci/dependency-maintenance.mts --inventory
```

`--inventory` prints source identifiers and fingerprints for inspection; it does not approve debt or rewrite the ledger.
The normal check fails for missing, changed, duplicate or stale source records, incomplete accountability and overdue
reviews (scoped as below on pull requests). It reports every record even when dependency caches emit no warnings.

## Review expiry

An overdue review must not block unrelated work, so expiry is enforced differently by run type. A review is overdue the
UTC day after `reviewDue`.

| Run                                                                    | Overdue review                                                                                                                                                   |
| ---------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Daily schedule and manual run of `Dependency Maintenance`              | Fails. Opens or updates the one open issue labeled `dependency-maintenance-overdue`, and closes it only when the evaluation was complete and nothing is overdue. |
| Push to `main` in `Dependency Maintenance`, local run, manual `CI` run | Fails.                                                                                                                                                           |
| Push to `main` in `CI` (`check-paths`)                                 | Warns (`--warn-overdue`), so a lapsed review cannot turn all of main's CI red. The strict gates above still fail.                                                |
| Pull request, record **touched**                                       | Fails. See [what a record covers](#what-a-record-covers).                                                                                                        |
| Pull request, record **not touched**                                   | Passes with a warning in the check summary (and a workflow annotation) listing the overdue records.                                                              |
| Pull request, **renewal only**                                         | Passes. A renewal changes only `lastVerified`, `reviewDue` and `history` (prepending a new entry); any other field change touches the record.                    |
| Pull request, **more than 30 days** overdue                            | Fails, touched or not.                                                                                                                                           |

Pull requests into `main` are gated by `CI`'s `check-paths` job; the `Dependency Maintenance` workflow covers stacked
pull requests and pushes.

The 30-day escalation is the constant `OVERDUE_ESCALATION_DAYS` in `tools/ci/dependency-maintenance.mts`. It stops a
review from lapsing forever once the warning has been ignored; renewing the record clears it.

### What a record covers

Coverage is **path-level**. A pull request touches an overdue record when it:

- changes a file named by one of the record's source ids (`MODULE.bazel`, a patch, a `.bzl` file), or the path of a
  `manualSources` entry the record lists;
- changes a file in the record's optional `coverPaths`: repository files that select the covered dependency version
  without appearing in a source id. Each must exist, and wildcards, absolute paths and `..` are rejected, so a typo
  fails the check instead of narrowing coverage. Current entries are `gradle/libs.versions.toml` (OpenRewrite, CodeNarc,
  JUnit, kotlin-logging and Wire records) and `MODULE.bazel` (the OpenRewrite and CodeNarc records, which it also
  declares, the rules_jvm_external patch records and Wire);
- edits the record beyond renewal, adds it, or edits the path, anchor or scope of a `manualSources` entry it lists.

### How the pull-request scope is read

Changed files and the base ledger come from the event payload (`pull_request.base.sha` and `head.sha`) and git history.
When the checkout is GitHub's merge commit, the diff and the base ledger use its first parent, the base the checked-out
ledger was merged onto. Otherwise they use the merge base of the payload SHAs. The check fails closed: a missing
payload, unreadable git range, malformed or missing date, unknown manual source, invalid cover path or unreadable base
ledger fails the run instead of passing.

Scheduled runs use `--report-dir DIR` to write `overdue.json` (`ok`, `complete`, `overdue`, `errors`) and `overdue.md`
for the issue step. `complete` is false when a date could not be evaluated, so an empty overdue list is never read as
"all current".

## Release-age policy

Dependency updates wait **14 days** after publication unless they fix a security vulnerability or are releases of
[`basevsc`](#first-party-exception-basevsc). The cooling-off period lets the ecosystem catch broken or compromised
releases before gvy adopts them.

| Update                                        | When it is proposed       | Enforced by                                                                                                                        |
| --------------------------------------------- | ------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| Feature, fix or enhancement release           | 14 days after publication | `minimumReleaseAge` in `renovate.json`; pnpm `minimumReleaseAge` (20160 minutes) in `editors/code/pnpm-workspace.yaml`             |
| Release that fixes a known vulnerability      | Immediately               | `vulnerabilityAlerts` (no minimum age) with `osvVulnerabilityAlerts`, so osv.dev advisories count even while GitHub alerts are off |
| `bazel` (BCR) and `docker` (GHCR) datasources | Without an age check      | They publish no release timestamps. Renovate would otherwise hold them forever, so review these PRs by hand                        |
| `basevsc`, from its GitHub releases           | By hand, without a wait   | `minimumReleaseAgeExclude` in `editors/code/pnpm-workspace.yaml` records the exception; see below                                  |

`internalChecksFilter: strict` means Renovate creates no branch until the release is old enough. Pending updates appear
under **Pending Status Checks** on the Dependency Dashboard (#8), where a maintainer can force one early with a recorded
reason.

pnpm enforces its own release age when updating the lockfile. A security fix younger than 14 days therefore fails the
lockfile update until the exact fixed version is exempted:

```yaml
minimumReleaseAgeExclude:
  # GHSA-xxxx-xxxx-xxxx: <one-line reason>. Remove once the version is 14 days old.
  - "some-package@1.2.3"
```

Exempt the exact version (`name@version`, or several joined with `||`), never the whole package, and cite the advisory.
`basevsc` is a standing exception to this rule.

### First-party exception: basevsc

[`basevsc`](https://github.com/albertocavalcante/basevsc), the shared library for VS Code extensions, is exempt as a
whole package. The maintainer approved this on 2026-12-22. gvy's maintainer also publishes it, each update here goes
through a reviewed gvy pull request, and its GitHub releases are immutable from `v0.1.0-alpha.3` on.

- **Scope:** only the tarballs on its GitHub releases page. The name `basevsc` is not registered on npm, so never
  replace the URL with an npm version under this exception.
- **What still protects gvy:** the lockfile pins each tarball's SHA-512, and pnpm refuses a file that does not match.
- **Remaining risk:** a compromised publisher account could release a bad version, and no waiting period would give
  anyone time to notice. The review of an update must therefore cover the changes between the two releases.
- **Updates are manual:** Renovate skips tarball URLs, so `renovate.json` has no rule for it. Change the URL in
  `editors/code/package.json` and run `pnpm install --lockfile-only`. pnpm does not check the age of a URL dependency
  either; the entry in `pnpm-workspace.yaml` records the decision.

## Review and retirement

`tools/ci/dependency-maintenance/` stores one JSON record per file (`<id>.json`) alongside `manual-sources.json`,
pairing each exact source with a record containing:

- A gvy issue URL and responsible maintenance scope.
- The original reason and current upstream status, including the release or other trigger to evaluate.
- The last verification date, evidence links and a newest-first `history` array (`date`, optional `pr`, `kind`, and
  wrapped `summary` lines) recording what was actually checked. Distinguish source/metadata inspection from an executed
  candidate test; a released fix does not mean gvy has adopted it.
- A review due date, next action and observable removal criteria.

Review dates use UTC calendar days and remain valid through that day. A review is due within 90 days of verification;
current records use a one-week follow-up. Do not extend a date or replace a fingerprint just to pass CI. Recheck
releases, run the relevant candidate/repro, update the existing tracker with results and remaining uncertainty, then
obtain independent review of the revised record. A metadata-only review must say that integration remains pending.

Prefer removing a verified obsolete workaround. Delete its exact source pairing when removal lands; delete a whole
record only when all its sources and acceptance criteria are resolved. Keep regressions, immutable historical artifacts
needed by old commits and a documented rollback. No upstream post is authorized by the ledger; follow the
[dependency bug policy](dependency-bugs.md).

## Inventory boundaries

The gate lexically scans checked-in and nonignored new Bazel/Starlark files, including `MODULE.bazel`, `WORKSPACE`,
`*.bazel` and `*.bzl`. It finds module overrides, Maven target overrides, custom `http_file`/`http_archive`/Git
repository calls (including imported aliases), and custom Starlark `download`/`download_and_extract` calls. Every
checked-in `*.patch` is inventoried, including dormant patches. Maven GMM options, missing lock enforcement, disabled
source fetching and missing-checksum tolerance are also explicit sources. Lock enforcement is considered enabled only
with a nonempty literal lock path and literal `fail_if_repin_required = True`; absent, disabled or unknown values remain
inventoried. Triple-quoted, raw and escaped lock strings are treated as unknown. Checksum enforcement uses the
documented rules_jvm_external 6.10 safe default when omitted; any present value other than literal `True` remains
inventoried by its exact tokens. Official toolchain extension calls such as `go_sdk.download` in `MODULE.bazel` are
ordinary toolchain declarations, outside the custom-download inventory.

Override fingerprints cover their canonical argument tokens and the affected module's declared version. Comments and
formatting do not change those fingerprints. Patch contents are hashed individually. Custom download files are hashed in
full so changes to URL templates, versions, hashes or loop data outside a repository call require review. Lock, checksum
and source-fetch settings are fingerprinted separately from the artifact list. Active GMM evidence is scoped to its
resolver and GMM attributes (`additional_coursier_options`, `resolver`, `version_conflict_policy` and
`duplicate_version_warning`), so unrelated `artifacts`, `excluded_artifacts` or `repositories` edits do not invalidate
it while resolver or variant-option changes require fresh review. This does not evaluate the graph or cover every
external contribution.

`manualSources` registers explicit first-party workaround paths and anchors. OpenRewrite examples include whitespace,
declarations, literal values, shebangs, enum braces, operators and
[closure layout](https://github.com/albertocavalcante/gvy/issues/393). By default the check hashes each full source file
and fails on a missing anchor or changed file. Entries in `manual-sources.json` may also set `scope: "anchor-line"`
(hash only the matching anchor line(s)) or `scope: "markers"` (hash only lines between
`# dependency-maintenance:start <id>` and `# dependency-maintenance:end <id>` markers, failing closed if markers are
missing or unbalanced). Add new dependency API workarounds there during review. The scanner does not infer the reason
for arbitrary application code, evaluate Starlark, discover dynamically constructed/indirect calls, or inspect arbitrary
network access in shell/Gradle programs. New source forms require scanner tests before claiming coverage. Each exemption
covers one exact source. Changes to scanner policy and the ledger require independent review.

## Current evidence and limits

The issue board remains the follow-up system:
[resolver/GMM and Wire](https://github.com/albertocavalcante/gvy/issues/1029),
[Kotlin logging](https://github.com/albertocavalcante/gvy/issues/1620),
[JUnit](https://github.com/albertocavalcante/gvy/issues/1621),
[landed formatter literal/comment safety fix](https://github.com/albertocavalcante/gvy/pull/1593),
[released spacing fixes](https://github.com/albertocavalcante/gvy/issues/1598), and
[shebang compensation](https://github.com/albertocavalcante/gvy/issues/1623). The former logging/JUnit links to
#1031/#1032 were unrelated and are corrected. Four unused duplicate/speculative Gradle resolver patches were removed;
the active patch cases retain individual removal criteria.

The temporary rules_kotlin fork was retired in [#1642](https://github.com/albertocavalcante/gvy/pull/1642), adopting
official 2.3.0 and its required rules_jvm_external 6.10. The repeated-option patch context was refreshed and a confirmed
first-party Jackson dependency skip was fixed with isolated Kotlin/YAML runtime regressions. Current Jackson 2.21.2
evidence is bounded to the eight inspected modules; other KMP/BOM filters still need isolated checks. The separate pnpm
inspection and Bazel provenance gaps remain in [#1644](https://github.com/albertocavalcante/gvy/issues/1644) and
[#1563](https://github.com/albertocavalcante/gvy/issues/1563).

The 2026-11-11 stable-resolver audit checked upstream release metadata and exact source, not a 7.2/stable-Coursier
replacement experiment. Released rules_jvm_external 7.2 preserves repeated Coursier options but still bundles Coursier
2.1.24; stable Coursier 2.1.26 exists. The old assertion that GMM requires a milestone-only release is obsolete.
Fileless-artifact guards and cache changes cover some paths, so they do not prove every local file-key/path/cycle patch
obsolete. The existing Google Maven checksum claim also needs an exact failing artifact: one current annotation jar
sidecar returned HTTP 200.

The 8.79.0 formatter integration adopts a released as-cast fix while retaining scoped declaration/parameter
compatibility and literal-value restoration. Independent dependency-only probes reproduce triple-double literal
corruption in 8.79.0 with both declared and gvy Groovy runtimes; a newer fixed release has not been established. The
local parameter-separator adaptation is not independently attributed to raw upstream.

Stable-resolver replacement, fresh Linux/macOS graph comparison, remaining exact patch regressions and Maven repinning
remain pending in those trackers. A passing static maintenance check proves accountability and inventory consistency,
not that a workaround remains necessary or that a candidate works. Build diagnostics remain separately enforced by the
[CI diagnostic gate](ci-diagnostics.md).

Custom `.bzl` source edits, including comments, also change Bazel extension digests. Regenerate the committed module
lock with the affected repositories in update mode, then replay them in error mode. Do not copy digest values manually
or call a failed eager module inspection successful.
