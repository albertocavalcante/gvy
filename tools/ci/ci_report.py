# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Rank CI failures from collected fact records (``ci_observe.py report``).

:func:`build_report` is a pure function from validated records to a frozen :class:`Report`; :func:`render_text` and
:func:`render_json` turn it into output, and :func:`report_command` is the only code that touches files.

What the numbers mean, because the records limit what can be said:

* A run is *failed* when a job of its latest attempt failed or timed out, or a step of it failed. The latest attempt is
  the highest ``runAttempt`` among its job and step records, or of its run record when that attempt had no jobs. A job
  that never started or lost its runner has no failed step, so steps alone would miss it. A run that failed without
  any job is failed too. A job that is allowed to fail (``continue-on-error``) counts as failed, although GitHub calls
  its run a success. Runs are only those present in the file; ``collect`` keeps only the run and job records of green
  runs unless ``--all-runs``.
* Records carry no timestamps, so the order of steps across jobs is unknown. The *first failing step* of a failed job
  is its failing step with the lowest step ``number``; each failed job of a failed run counts once.
* The *cause* of a failed job is read from its failure annotations when they contain a message GitHub writes for a
  known runner or billing problem (``INFRASTRUCTURE_CAUSES``). Otherwise it is only "step failed", which does not say
  whether the code or the machine was at fault, or "cause not known". Annotations are untrusted: a step can print one.
  Failed jobs of one run that share a name are one job here, because records carry no job id.
  Records collected before annotations were read have none, so their jobs without a failed step stay "not known".
* Artifact-derived records (tests, Gradle tasks, detekt, Spotless) carry the job name in ``source.job`` when the
  collector could join the artifact to a job, else the artifact name; they are reported as they are and are not joined to step records. They count every attempt, not only
  the latest: a test that failed and then passed on a rerun is evidence worth keeping, so these rankings can include
  runs that are not *failed*.
* Flaky tests use ``ci_facts.flaky_tests``, which needs ``source.job`` to equal a step job name. When test failures
  exist and none matches, the report says so instead of guessing.
* Input is untrusted: lines over ``MAX_LINE_BYTES`` and invalid records are counted and skipped, at most
  ``MAX_RECORDS`` valid records are read, and text output replaces non-printable characters.
"""

import errno
import io
import json
import os
import re
import stat
import statistics
import sys
from collections import defaultdict
from collections.abc import Iterable, Iterator, Mapping
from dataclasses import asdict, dataclass
from datetime import date
from pathlib import Path
from typing import IO, cast

from tools.ci import ci_facts

MAX_LINE_BYTES = 64 * 1024
MAX_RECORDS = 200_000
# Jobs that only inspect other jobs' results, so they fail exactly when something else did. In .github/workflows/ci.yml
# the `validate` job (name "Validation Check") has `needs:` on every other job, runs `if: always()`, and its steps only
# check runner diagnostics and `toJSON(needs)` readiness; it checks out the repo but builds and tests nothing. Every
# other job builds, tests or lints, or (launcher) calls a reusable workflow that does. Extend with --aggregate-job.
AGGREGATE_JOBS = frozenset({"Validation Check"})
FAILED_CONCLUSIONS = frozenset({"failure", "timed_out", "startup_failure"})
# Cause name and a text of the annotation GitHub or its runner writes for it, compared without case. Each was seen in
# a real failed run (December 2026).
INFRASTRUCTURE_CAUSES = (
    ("Actions budget reached", "an actions budget is preventing further use"),
    (
        "payment failed or spending limit reached",
        "recent account payments have failed or your spending limit",
    ),
    ("runner disk full", "no space left on device"),
    (
        "runner lost contact",
        "the self-hosted runner lost communication with the server",
    ),
)
STEP_FAILED = "step failed"
CAUSE_UNKNOWN = "cause not known, no failed step"
NO_JOB_FAILURE = "run failed before any job"
NO_FAILED_STEP = "(no failed step)"
STORE_GLOB = "facts-????-??-??.ndjson"
MAX_FILE_BYTES = 64 * 1024 * 1024
_CHUNK = 64 * 1024
FLAKY_GAP = "not computable: test-failure source.job is an artifact name, so tests cannot be matched to a job"


@dataclass(frozen=True)
class Ranked:
    name: str
    runs: int  # Distinct runs.
    count: int  # Raw records.


@dataclass(frozen=True)
class RuleRanked:
    name: str
    runs: int
    count: int
    files: tuple[Ranked, ...]


@dataclass(frozen=True)
class StepTiming:
    name: str
    median_seconds: float
    samples: int


@dataclass(frozen=True)
class RunnerWait:
    labels: str  # Sorted runner labels joined by ", "; "(none)" when the job record had none.
    jobs: str  # Job names in the group, sorted and joined by ", ".
    median_seconds: float
    max_seconds: float
    samples: int


@dataclass(frozen=True)
class Report:
    runs: int
    failed_runs: int
    # Latest attempt has a cancelled job or step and no failed work job; not counted as failed.
    cancelled_runs: int
    # Failed runs (counted in failed_runs) whose latest attempt also has a cancelled job or step.
    cancelled_with_failures: int
    runs_without_jobs: tuple[Ranked, ...]  # By run conclusion.
    # Failed work jobs of failed runs; a run can have several causes.
    failure_causes: tuple[Ranked, ...]
    parse_errors: int
    invalid_lines: int
    dropped_records: int
    first_failures: tuple[
        Ranked, ...
    ]  # Jobs that do work; aggregate jobs are excluded.
    aggregate_jobs: tuple[
        str, ...
    ]  # The aggregate job names that were excluded, sorted.
    aggregate_failed_runs: int  # Failed runs in which an aggregate job failed.
    aggregate_only_runs: int  # Failed runs whose only failing jobs are aggregate jobs.
    aggregate_only_steps: tuple[
        Ranked, ...
    ]  # In those runs, the aggregate jobs' own failing steps.
    gradle_tasks: tuple[Ranked, ...]
    detekt_rules: tuple[RuleRanked, ...]
    spotless_files: tuple[Ranked, ...]
    tests: tuple[Ranked, ...]
    flaky: tuple[Ranked, ...]
    flaky_gap: str | None
    slowest_steps: tuple[StepTiming, ...]
    longest_waits: tuple[RunnerWait, ...]


Records = list[Mapping[str, object]]


def bounded_lines(handle: IO[bytes]) -> Iterator[bytes | None]:
    """Yield lines of at most ``MAX_LINE_BYTES``; an over-long line is consumed and yielded as None."""
    while line := handle.readline(MAX_LINE_BYTES + 1):
        if len(line) > MAX_LINE_BYTES and not line.endswith(b"\n"):
            while (rest := handle.readline(MAX_LINE_BYTES)) and not rest.endswith(
                b"\n"
            ):
                pass
            yield None
        else:
            yield line


def load_records(lines: Iterable[bytes | None]) -> tuple[Records, int, int]:
    """Return (valid records, invalid line count, dropped record count); never raises."""
    records: Records = []
    invalid = dropped = 0
    for line in lines:
        if line is None:
            invalid += 1
            continue
        if not line.strip():
            continue
        try:
            record = cast("object", json.loads(line.decode("utf-8", "replace")))
        except (ValueError, RecursionError):
            invalid += 1
            continue
        if ci_facts.validate_fact(record):
            invalid += 1
        elif len(records) >= MAX_RECORDS:
            dropped += 1
        else:
            records.append(cast("Mapping[str, object]", record))
    return records, invalid, dropped


def _source(record: Mapping[str, object]) -> Mapping[str, object]:
    return cast("Mapping[str, object]", record.get("source") or {})


def _run_of(record: Mapping[str, object]) -> str:
    return str(_source(record).get("runId"))


def _attempt_of(record: Mapping[str, object]) -> int:
    attempt = _source(record).get("runAttempt")
    return attempt if isinstance(attempt, int) else 0


def _ranked(groups: Mapping[str, Iterable[str]], top: int) -> tuple[Ranked, ...]:
    """Rank by distinct runs, then raw count, then name; ``groups`` maps a name to the run id of each record."""
    rows: list[Ranked] = []
    for name, ids in groups.items():
        listed = list(ids)
        rows.append(Ranked(name, len(set(listed)), len(listed)))
    rows.sort(key=lambda r: (-r.runs, -r.count, r.name))
    return tuple(rows[:top])


def _step_key(record: Mapping[str, object]) -> tuple[int, str]:
    number = record.get("number")
    return (number if isinstance(number, int) else sys.maxsize, str(record["step"]))


def _is_jobless(record: Mapping[str, object]) -> bool:
    return record["kind"] == "run" and record.get("jobCount") == 0


@dataclass(frozen=True)
class _Outcomes:
    """What the latest attempt of each run says."""

    failed_jobs: dict[str, set[str]]  # Failed run -> its failed jobs.
    failed_steps: dict[str, list[Mapping[str, object]]]  # Failed run -> failing steps.
    messages: dict[tuple[str, str], list[str]]  # (run, job) -> failure annotations.
    stopped: dict[str, bool]  # Cancelled run -> whether a work job failed as well.
    without_jobs: dict[str, str]  # Run -> its conclusion, when the attempt had no jobs.


def _latest_outcomes(
    records: Records, aggregate_jobs: frozenset[str] = AGGREGATE_JOBS
) -> _Outcomes:
    """Failed and cancelled runs, judged by the job and step records of each run's latest attempt.

    A run whose latest attempt has a ``cancelled`` job or step was stopped (usually superseded by a newer push,
    sometimes a timeout or a manual cancel). Unless a work (non-aggregate) job failed, it is not counted as failed:
    the aggregate gate fails on the cancelled jobs, which is not a fault in the code. A run with a failed work job
    stays failed, so a real failure is never hidden; ``stopped`` says which cancelled runs those are.
    """
    latest: dict[str, int] = {}
    for r in records:
        if r["kind"] in ("step", "job") or _is_jobless(r):
            run = _run_of(r)
            latest[run] = max(latest.get(run, 0), _attempt_of(r))
    jobs: dict[str, set[str]] = defaultdict(set)
    steps: dict[str, list[Mapping[str, object]]] = defaultdict(list)
    messages: dict[tuple[str, str], list[str]] = defaultdict(list)
    cancelled: set[str] = set()
    without_jobs: dict[str, str] = {}
    for r in records:
        run, kind = _run_of(r), r["kind"]
        if _attempt_of(r) != latest.get(run):
            continue
        if _is_jobless(r):
            without_jobs[run] = str(r.get("conclusion") or "(none)")
        elif kind == "job-annotation":
            messages[run, str(r["job"])].append(str(r["message"]))
        elif kind in ("step", "job"):
            if r.get("conclusion") in FAILED_CONCLUSIONS:
                jobs[run].add(str(r["job"]))
                if kind == "step":
                    steps[run].append(r)
            elif r.get("conclusion") == "cancelled":
                cancelled.add(run)
    stopped = {run: bool(jobs.get(run, set()) - aggregate_jobs) for run in cancelled}
    for run, had_work_failure in stopped.items():
        if not had_work_failure:
            _ = jobs.pop(run, None)
            _ = steps.pop(run, None)
    return _Outcomes(jobs, steps, messages, stopped, without_jobs)


def _cause(messages: Iterable[str], has_failed_step: bool) -> str:
    text = "\n".join(messages).casefold()
    for name, marker in INFRASTRUCTURE_CAUSES:
        if marker in text:
            return name
    return STEP_FAILED if has_failed_step else CAUSE_UNKNOWN


def _longest_waits(records: Records, top: int) -> tuple[RunnerWait, ...]:
    """Queue wait (``queuedSeconds``) per runner label set, longest median first.

    Jobs without a wait are skipped, and so are skipped jobs: GitHub stamps them started when created, so their zero
    wait would dilute the median of real ones.
    """
    waits: dict[str, list[float]] = defaultdict(list)
    names: dict[str, set[str]] = defaultdict(set)
    for r in records:
        if r["kind"] != "job" or r.get("conclusion") == "skipped":
            continue
        queued = r.get("queuedSeconds")
        if isinstance(queued, (int, float)):
            labels = ", ".join(
                sorted(map(str, cast("list[object]", r["runnerLabels"])))
            )
            waits[labels or "(none)"].append(float(queued))
            names[labels or "(none)"].add(str(r["job"]))
    rows = [
        RunnerWait(k, ", ".join(sorted(names[k])), statistics.median(v), max(v), len(v))
        for k, v in waits.items()
    ]
    rows.sort(key=lambda w: (-w.median_seconds, -w.max_seconds, w.labels))
    return tuple(rows[:top])


def build_report(
    records: Records,
    *,
    top: int = 10,
    invalid_lines: int = 0,
    dropped: int = 0,
    aggregate_jobs: frozenset[str] = AGGREGATE_JOBS,
) -> Report:
    """Aggregate validated records into a :class:`Report`; ordering is by runs, count, then name."""
    outcomes = _latest_outcomes(records, aggregate_jobs)
    runs = {_run_of(r) for r in records if _source(r).get("runId") is not None}
    stopped = outcomes.stopped
    first: dict[str, list[str]] = defaultdict(list)
    gate_steps: dict[str, list[str]] = defaultdict(list)
    causes: dict[str, list[str]] = defaultdict(list)
    aggregate_runs = aggregate_only = 0
    for run, failed_jobs in outcomes.failed_jobs.items():
        failing = outcomes.failed_steps.get(run, [])
        by_job: dict[str, Mapping[str, object]] = {}
        for r in failing:
            job = str(r["job"])
            if job not in by_job or _step_key(r) < _step_key(by_job[job]):
                by_job[job] = r
        work_jobs = failed_jobs - aggregate_jobs
        aggregate_runs += work_jobs != failed_jobs
        if not work_jobs:
            # The gate failed on its own checks (for example unaccounted annotations), not because a job failed.
            aggregate_only += 1
            for r in failing:
                gate_steps[f"{r['job']} / {r['step']}"].append(run)
        for job in sorted(work_jobs):
            step = by_job.get(job)
            first[f"{job} / {step['step'] if step else NO_FAILED_STEP}"].append(run)
            messages = outcomes.messages.get((run, job), [])
            causes[_cause(messages, step is not None)].append(run)
    jobless: dict[str, list[str]] = defaultdict(list)
    for run, conclusion in outcomes.without_jobs.items():
        jobless[conclusion].append(run)
        if conclusion in FAILED_CONCLUSIONS:
            causes[NO_JOB_FAILURE].append(run)
    tasks: dict[str, list[str]] = defaultdict(list)
    rules: dict[str, list[str]] = defaultdict(list)
    rule_files: dict[str, dict[str, list[str]]] = defaultdict(lambda: defaultdict(list))
    spotless: dict[str, list[str]] = defaultdict(list)
    tests: dict[str, list[str]] = defaultdict(list)
    durations: dict[str, list[float]] = defaultdict(list)
    for r in records:
        kind, run = r["kind"], _run_of(r)
        if kind == "gradle-task-failure":
            tasks[str(r["taskPath"])].append(run)
        elif kind == "lint-finding":
            rules[str(r["rule"])].append(run)
            rule_files[str(r["rule"])][str(r.get("file") or "(rejected path)")].append(
                run
            )
        elif kind == "format-violation":
            spotless[str(r.get("file") or "(rejected path)")].append(run)
        elif kind == "test-failure":
            tests[f"{r['className']} > {r['name']}"].append(run)
        elif kind == "step" and isinstance(r.get("durationSeconds"), (int, float)):
            durations[f"{r['job']} / {r['step']}"].append(
                float(cast("float", r["durationSeconds"]))
            )
    timings = [
        StepTiming(n, statistics.median(d), len(d)) for n, d in durations.items()
    ]
    timings.sort(key=lambda t: (-t.median_seconds, t.name))
    step_jobs = {str(r["job"]) for r in records if r["kind"] == "step"}
    test_records = [r for r in records if r["kind"] == "test-failure"]
    matchable = any(_source(r).get("job") in step_jobs for r in test_records)
    gap = FLAKY_GAP if test_records and not matchable else None
    flaky: dict[str, list[str]] = defaultdict(list)
    if gap is None:
        for item in ci_facts.flaky_tests(records):
            flaky[f"{item['className']} > {item['name']}"].append(str(item["runId"]))
    return Report(
        runs=len(runs),
        failed_runs=len(outcomes.failed_jobs) + len(causes.get(NO_JOB_FAILURE, ())),
        cancelled_runs=len(stopped) - sum(stopped.values()),
        cancelled_with_failures=sum(stopped.values()),
        runs_without_jobs=_ranked(jobless, top),
        failure_causes=_ranked(causes, top),
        parse_errors=sum(1 for r in records if r["kind"] == "parse-error"),
        invalid_lines=invalid_lines,
        dropped_records=dropped,
        first_failures=_ranked(first, top),
        aggregate_jobs=tuple(sorted(aggregate_jobs)),
        aggregate_failed_runs=aggregate_runs,
        aggregate_only_runs=aggregate_only,
        aggregate_only_steps=_ranked(gate_steps, top),
        gradle_tasks=_ranked(tasks, top),
        detekt_rules=tuple(
            RuleRanked(r.name, r.runs, r.count, _ranked(rule_files[r.name], top))
            for r in _ranked(rules, top)
        ),
        spotless_files=_ranked(spotless, top),
        tests=_ranked(tests, top),
        flaky=_ranked(flaky, top),
        flaky_gap=gap,
        slowest_steps=tuple(timings[:top]),
        longest_waits=_longest_waits(records, top),
    )


def _safe(text: str) -> str:
    return "".join(c if c.isprintable() else "?" for c in text)


def _section(title: str, rows: Iterable[Ranked], empty: str = "none") -> list[str]:
    lines = [f"{title}:"]
    body = [f"  {r.runs:>4} runs {r.count:>5} records  {_safe(r.name)}" for r in rows]
    return lines + (body or [f"  {empty}"]) + [""]


def render_text(report: Report) -> str:
    out = [
        f"runs: {report.runs}, failed: {report.failed_runs} (latest attempt has a failed job or step; "
        + f"{report.cancelled_with_failures} also cancelled), cancelled without a work failure: {report.cancelled_runs}",
        f"parse-error records: {report.parse_errors}, invalid lines skipped: {report.invalid_lines}, records "
        + f"dropped over the cap: {report.dropped_records}",
        "tests, Gradle tasks, detekt and Spotless count every attempt, including attempts a rerun later fixed",
        "",
    ]
    out += _section(
        "causes of failed jobs, from GitHub's annotations (a run can have several; aggregate jobs excluded)",
        report.failure_causes,
    )
    out += _section("runs without any job, by conclusion", report.runs_without_jobs)
    out += _section(
        "first failing step per failed job (lowest step number; aggregate jobs excluded)",
        report.first_failures,
    )[:-1]
    out += [
        f"  aggregate jobs ({_safe(', '.join(report.aggregate_jobs)) or 'none'}) failed in "
        + f"{report.aggregate_failed_runs} runs; {report.aggregate_only_runs} runs failed only there",
        "",
    ]
    out += _section(
        "runs where only aggregate jobs failed, by their own failing step",
        report.aggregate_only_steps,
    )
    out += _section("failed Gradle tasks", report.gradle_tasks)
    out += ["detekt rules (top files):"]
    for rule in report.detekt_rules:
        out.append(f"  {rule.runs:>4} runs {rule.count:>5} records  {_safe(rule.name)}")
        out += [f"        {f.count:>5}  {_safe(f.name)}" for f in rule.files]
    out += ["" if report.detekt_rules else "  none\n"]
    out += _section("Spotless files", report.spotless_files)
    out += _section("failed tests (distinct runs, raw records)", report.tests)
    out += _section("flaky tests", report.flaky, report.flaky_gap or "none")
    out += ["slowest steps by median seconds:"]
    out += [
        f"  {t.median_seconds:>8.1f}s  n={t.samples:<4} {_safe(t.name)}"
        for t in report.slowest_steps
    ]
    out += ["", "longest runner waits by median queued seconds (runner labels; jobs):"]
    out += [
        f"  {w.median_seconds:>8.1f}s  max={w.max_seconds:.1f}s n={w.samples:<4} {_safe(w.labels)}; {_safe(w.jobs)}"
        for w in report.longest_waits
    ] or ["  none"]
    return "\n".join(out).rstrip("\n") + "\n"


def render_json(report: Report) -> str:
    return json.dumps(asdict(report), indent=2, sort_keys=True) + "\n"


class StoreError(Exception):
    """The store holds something this tool will not trust; nothing was changed."""


def read_regular(path: Path, cap: int) -> bytes | None:
    """Read at most ``cap`` bytes of a regular file opened without following a symlink; None when absent.

    The type check is on the open descriptor, so a device, FIFO or symlink swapped in later cannot hang or
    redirect the read, and the size cap applies to what is actually read.
    """
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    except OSError as exc:
        raise StoreError(f"{path} cannot be opened safely: {exc.strerror}") from exc
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise StoreError(f"{path} is not a regular file")
        chunks: list[bytes] = []
        size = 0
        while chunk := os.read(fd, min(_CHUNK, cap + 1 - size)):
            chunks.append(chunk)
            size += len(chunk)
            if size > cap:
                raise StoreError(f"{path} is larger than {cap} bytes")
    except OSError as exc:
        raise StoreError(f"{path} is unreadable: {exc.strerror}") from exc
    finally:
        os.close(fd)
    return b"".join(chunks)


_DAY_FILE = re.compile(r"facts-\d{4}-\d{2}-\d{2}\.ndjson")


def _is_day_name(name: str) -> bool:
    """True for ``facts-YYYY-MM-DD.ndjson`` naming a real calendar day."""
    if not _DAY_FILE.fullmatch(name):
        return False
    try:
        _ = date.fromisoformat(name[6:16])
    except ValueError:
        return False
    return True


def day_files(store: Path, days: int) -> tuple[list[Path], int]:
    """The newest ``days`` regular ``facts-YYYY-MM-DD.ndjson`` files, oldest first, and how many older ones exist."""
    found = sorted(
        f
        for f in store.glob(STORE_GLOB)
        if _is_day_name(f.name) and not f.is_symlink() and f.is_file()
    )
    kept = found[-days:] if days > 0 else []
    return kept, len(found) - len(kept)


def _store_lines(files: Iterable[Path]) -> Iterator[bytes | None]:
    """Lines of each file in turn, reading a file only when the previous one is exhausted."""
    for file in files:
        data = read_regular(file, MAX_FILE_BYTES)
        if data is None:
            raise FileNotFoundError(errno.ENOENT, "No such file or directory")
        yield from bounded_lines(io.BytesIO(data))


def report_command(
    path: Path,
    fmt: str,
    top: int,
    aggregate_jobs: frozenset[str] = AGGREGATE_JOBS,
    days: int = 30,
) -> int:
    """Read ``path`` (a file, or a store directory's newest ``days`` day files), print the report to stdout.

    Returns 1 with one stderr line when the input cannot be read. Each file is read through a descriptor that
    refuses symlinks and non-regular files and is capped at ``MAX_FILE_BYTES``; records beyond ``MAX_RECORDS``
    in total are counted as dropped in the report, and the count of files left out by ``days`` is reported on stderr.
    """
    try:
        # TODO(#2888): Consider streaming legacy single-file reports above MAX_FILE_BYTES while keeping O_NOFOLLOW/S_ISREG.
        #   See: https://github.com/albertocavalcante/gvy/issues/2888
        files, older = day_files(path, days) if path.is_dir() else ([path], 0)
        records, invalid, dropped = load_records(_store_lines(files))
    except (OSError, StoreError) as exc:
        reason = (exc.strerror if isinstance(exc, OSError) else None) or exc
        print(f"ci_observe: cannot read {path}: {reason}", file=sys.stderr)
        return 1
    if older:
        print(
            f"ci_observe: {older} older day files skipped (--days {days})",
            file=sys.stderr,
        )
    report = build_report(
        records,
        top=top,
        invalid_lines=invalid,
        dropped=dropped,
        aggregate_jobs=aggregate_jobs,
    )
    _ = sys.stdout.write(render_json(report) if fmt == "json" else render_text(report))
    return 0
