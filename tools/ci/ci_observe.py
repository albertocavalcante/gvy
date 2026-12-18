# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Collect CI facts from GitHub Actions runs into NDJSON, feeding the pure parsers in ``ci_facts``.

``python tools/ci/ci_observe.py collect --repo OWNER/NAME --workflow ci.yml --limit 20 --out facts.ndjson``

Trust and bounds:

* Artifacts come from pull-request runs, including forks, so every byte is attacker-controlled. Archives are read in
  memory and never extracted; entry names are only matched, never used as paths. See :func:`read_artifact`.
* GitHub access goes through the :class:`GitHub` protocol. :class:`GhCli` is the only real implementation: it runs
  ``gh api`` with an argument list (no shell), a timeout per call, and validated repository, workflow and id values.
* Work is bounded: at most ``limit`` runs, ``MAX_ARTIFACTS_PER_RUN`` artifacts per run and ``MAX_DOWNLOAD_TOTAL``
  downloaded bytes per collection.
* GitHub does not say which job uploaded an artifact. An artifact may carry one ``observe-job.json`` with a
  ``checkRunId`` and ``runAttempt``; only when that pair matches a job fetched for the run do its records get that
  job's name (from the jobs response, never from the file) and attempt. Otherwise ``source.job`` is the artifact
  name and ``source.runAttempt`` the run's latest attempt. The schema has no field for the artifact name.
  The join proves only that the job ran in the same run: a job of that run (a fork's code included) can write
  another job's id, so a joined name says which job the artifact claims, not which job produced it.
* Every emitted record passes ``validate_fact``; one that does not is replaced by a ``parse-error`` record.
"""

import argparse
import io
import json
import os
import re
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib
from collections import Counter
from collections.abc import Callable, Iterable, Iterator, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import Literal, Protocol, cast, final

# Run as a script, sys.path[0] is tools/ci; the repository root makes ``tools.ci`` importable either way.
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from tools.ci import ci_facts, ci_report

MAX_COMPRESSED = 50 * 1024 * 1024
# Real ``test-results`` artifacts hold about 6,000 entries (measured on 2026-12-15), so the entry limit is 20,000.
MAX_ENTRIES = 20_000
# Central directories of three real artifacts of this repository (2026-12-15), count and bytes:
# test-results-ubuntu 3,275 / 664,448; e2e-test-results 46 / 7,995; gradle-evidence-lint 8 / 792.
# The cap is 4 MiB, six times the largest, and bounds the work ``ZipFile`` does before any entry is read.
MAX_DIRECTORY = 4 * 1024 * 1024
# Measured over 201 recent ci.yml artifacts (2026-12-15): largest console.log 5.8 MB, largest TEST-*.xml 2.1 MB,
# largest decoded total per artifact 15.2 MB. The log cap is 2.9x the largest log, the total 4.2x, and
# ``ci_facts.MAX_XML`` (8 MiB) is 3.8x the largest XML. Memory: reading one log of invalid UTF-8 peaks at about 4x its
# size, and the caller still holds the previous entry meanwhile. Measured worst case under these caps (three 16 MiB
# logs and one 8 MiB XML of incompressible invalid UTF-8): 163 MB when each text is dropped after use, 212 MB when
# the caller keeps all of them.
MAX_LOG_BYTES = 16 * 1024 * 1024
MAX_TOTAL_BYTES = 64 * 1024 * 1024
MAX_RATIO = 200
RATIO_FLOOR = 1024 * 1024  # The ratio guard applies once an entry is larger than this.
CHUNK = 64 * 1024
MAX_ARTIFACTS_PER_RUN = 20
MAX_DOWNLOAD_TOTAL = 512 * 1024 * 1024
MAX_RUNS = 100
MAX_ATTEMPTS = 10  # Latest attempts read per run; ``run_attempt`` comes from the API and is not trusted.
API_TIMEOUT = 60.0
DOWNLOAD_TIMEOUT = 300.0
LINT_PREFIX = "gradle-evidence-"
TEST_MARKER = "test-results"
FAILED_CONCLUSIONS = ("failure", "timed_out")

_REPO = re.compile(r"^[A-Za-z0-9_][A-Za-z0-9_.-]*/[A-Za-z0-9_][A-Za-z0-9_.-]*$")
_WORKFLOW = re.compile(r"^[A-Za-z0-9_][A-Za-z0-9_.-]*$")
_JUNIT_NAME = re.compile(r"^TEST-.+\.xml$")
_DRIVE = re.compile(r"^[A-Za-z]:")
_SYMLINK = 0o120000
_FILE_TYPE_MASK = 0o170000
_EOCD = b"PK\x05\x06"
_EOCD_SIZE = 22
_CENTRAL_RECORD_MIN = 46
_ZIP_ERRORS = (
    zipfile.BadZipFile,
    zlib.error,
    EOFError,
    RuntimeError,
    NotImplementedError,
    OSError,
    ValueError,
    OverflowError,
)
_LINE_SEPARATORS = {"\u2028": "\\u2028", "\u2029": "\\u2029", "\x85": "\\u0085"}


@dataclass(frozen=True)
class ArtifactLimits:
    compressed: int = MAX_COMPRESSED
    entries: int = MAX_ENTRIES
    directory: int = MAX_DIRECTORY
    log: int = MAX_LOG_BYTES  # Per ``console.log`` entry, raw bytes.
    xml: int = ci_facts.MAX_XML  # Per ``TEST-*.xml`` entry, raw bytes.
    total: int = MAX_TOTAL_BYTES  # Decoded characters over all entries read.
    ratio: int = MAX_RATIO
    ratio_floor: int = RATIO_FLOOR


DEFAULT_LIMITS = ArtifactLimits()


class _Skip(Exception):
    """One entry is unusable (its problem code is the argument); the archive is still readable."""


@dataclass(frozen=True)
class RunInfo:
    run_id: int
    attempt: int
    head_sha: str | None
    event: str | None
    conclusion: str | None
    name: str | None


@dataclass(frozen=True)
class ArtifactInfo:
    artifact_id: int
    name: str
    size: int
    expired: bool
    created_at: str = ""  # ISO 8601, so strings sort chronologically; ids do not.


@dataclass(frozen=True)
class ArtifactListing:
    items: list[ArtifactInfo]
    total: int  # GitHub's ``total_count``; more than ``len(items)`` means a page was not fetched.


class GitHubError(Exception):
    """A GitHub access failure with a one-line, operator-readable message."""


class GitHub(Protocol):
    def list_runs(self, workflow: str, limit: int) -> list[RunInfo]: ...

    def get_jobs(self, run_id: int, attempt: int) -> object: ...

    def list_artifacts(self, run_id: int) -> ArtifactListing: ...

    def download_artifact(self, artifact_id: int, max_bytes: int) -> bytes: ...


Runner = Callable[[Sequence[str], float], "subprocess.CompletedProcess[bytes]"]


def _subprocess_runner(
    args: Sequence[str], timeout: float
) -> "subprocess.CompletedProcess[bytes]":
    return subprocess.run(list(args), capture_output=True, timeout=timeout, check=False)


def _positive_int(value: object, what: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
        raise GitHubError(f"invalid {what}")
    return value


def _obj(value: object) -> dict[str, object] | None:
    return cast("dict[str, object]", value) if isinstance(value, dict) else None


def _arr(value: object) -> list[object] | None:
    return cast("list[object]", value) if isinstance(value, list) else None


def _opt_str(value: object) -> str | None:
    return value if isinstance(value, str) else None


@final
class GhCli:
    """:class:`GitHub` over the ``gh`` CLI. Counts downloads for reporting."""

    def __init__(self, repo: str, runner: Runner = _subprocess_runner) -> None:
        if not _REPO.fullmatch(repo):
            raise GitHubError("invalid repository, expected OWNER/NAME")
        self._repo: str = repo
        self._runner: Runner = runner
        self.downloads: int = 0
        self.downloaded_bytes: int = 0

    def _run(self, args: Sequence[str], timeout: float) -> bytes:
        try:
            done = self._runner(["gh", *args], timeout)
        except FileNotFoundError as exc:
            raise GitHubError("gh not found on PATH") from exc
        except subprocess.TimeoutExpired as exc:
            raise GitHubError(f"gh timed out after {timeout:.0f}s") from exc
        except OSError as exc:
            raise GitHubError(f"gh could not run: {exc.strerror or str(exc)}") from exc
        if done.returncode != 0:
            detail = done.stderr.decode("utf-8", "replace").strip().splitlines()
            first = "".join(c for c in (detail[0] if detail else "") if c.isprintable())
            raise GitHubError(
                f"gh failed (exit {done.returncode}): {first[:200] or 'no error output'}"
            )
        return done.stdout

    def _api_json(self, path: str, query: Mapping[str, int | str]) -> object:
        args = ["api", "--method", "GET", path]
        for key, value in query.items():
            args += ["-f", f"{key}={value}"]
        out = self._run(args, API_TIMEOUT)
        try:
            return cast("object", json.loads(out.decode("utf-8", "replace")))
        except (
            ValueError,
            RecursionError,
        ) as exc:  # Malformed, over-deep or over-long numbers.
            raise GitHubError("gh returned malformed JSON") from exc

    def check_auth(self) -> None:
        _ = self._run(["auth", "status"], API_TIMEOUT)

    def list_runs(self, workflow: str, limit: int) -> list[RunInfo]:
        if not _WORKFLOW.fullmatch(workflow):
            raise GitHubError("invalid workflow name")
        count = _positive_int(limit, "limit")
        path = f"repos/{self._repo}/actions/workflows/{workflow}/runs"
        data = self._api_json(
            path, {"per_page": min(count, MAX_RUNS), "status": "completed"}
        )
        root = _obj(data)
        raw = _arr(root.get("workflow_runs") if root is not None else None)
        if raw is None:
            raise GitHubError("unexpected runs response")
        runs: list[RunInfo] = []
        for item in raw[:count]:
            run = _obj(item)
            if run is None:
                continue
            run_id, attempt = run.get("id"), run.get("run_attempt")
            if (
                isinstance(run_id, bool)
                or not isinstance(run_id, int)
                or isinstance(attempt, bool)
                or not isinstance(attempt, int)
                or run_id <= 0
                or attempt <= 0
            ):
                continue
            runs.append(
                RunInfo(
                    run_id,
                    attempt,
                    _opt_str(run.get("head_sha")),
                    _opt_str(run.get("event")),
                    _opt_str(run.get("conclusion")),
                    _opt_str(run.get("name")),
                )
            )
        return runs

    def get_jobs(self, run_id: int, attempt: int) -> object:
        rid, att = _positive_int(run_id, "run id"), _positive_int(attempt, "attempt")
        path = f"repos/{self._repo}/actions/runs/{rid}/attempts/{att}/jobs"
        return self._api_json(path, {"per_page": 100})

    def list_artifacts(self, run_id: int) -> ArtifactListing:
        rid = _positive_int(run_id, "run id")
        data = self._api_json(
            f"repos/{self._repo}/actions/runs/{rid}/artifacts", {"per_page": 100}
        )
        root = _obj(data)
        raw = _arr(root.get("artifacts") if root is not None else None)
        if raw is None:
            raise GitHubError("unexpected artifacts response")
        found: list[ArtifactInfo] = []
        for item in raw:
            art = _obj(item)
            if art is None:
                continue
            art_id, name, size = (
                art.get("id"),
                art.get("name"),
                art.get("size_in_bytes"),
            )
            if (
                isinstance(art_id, bool)
                or not isinstance(art_id, int)
                or art_id <= 0
                or not isinstance(name, str)
                or isinstance(size, bool)
                or not isinstance(size, int)
                or size < 0
            ):
                continue
            created = _opt_str(art.get("created_at")) or ""
            found.append(
                ArtifactInfo(art_id, name, size, art.get("expired") is True, created)
            )
        total = root.get("total_count") if root is not None else None
        # Entries the API did not return, so a malformed entry is not mistaken for a missing page.
        missing = max(0, total - len(raw)) if isinstance(total, int) else 0
        return ArtifactListing(found, len(found) + missing)

    def download_artifact(self, artifact_id: int, max_bytes: int) -> bytes:
        aid = _positive_int(artifact_id, "artifact id")
        path = f"repos/{self._repo}/actions/artifacts/{aid}/zip"
        out = self._run(["api", "--method", "GET", path], DOWNLOAD_TIMEOUT)
        if len(out) > max_bytes:
            raise GitHubError("artifact larger than the size cap")
        self.downloads += 1
        self.downloaded_bytes += len(out)
        return out


def _safe_name(name: str) -> bool:
    if not name or "\x00" in name:
        return False
    flat = name.replace("\\", "/")
    if flat.startswith("/") or _DRIVE.match(flat):
        return False
    return ".." not in flat.split("/")


JOB_FILE = "observe-job.json"
JOB_FILE_CAP = 1024


def _entry_cap(info: zipfile.ZipInfo, limits: ArtifactLimits) -> int | None:
    """The size cap for a wanted entry, or None for entries that are never read."""
    mode = (info.external_attr >> 16) & _FILE_TYPE_MASK
    if info.is_dir() or mode == _SYMLINK or not _safe_name(info.filename):
        return None
    base = info.filename.replace("\\", "/").rsplit("/", 1)[-1]
    if base == JOB_FILE:
        return JOB_FILE_CAP
    if base == "console.log":
        return limits.log
    return limits.xml if _JUNIT_NAME.fullmatch(base) else None


def _precheck(data: bytes, limits: ArtifactLimits) -> str | None:
    """Check size, entry count and central directory size from the end record alone.

    ``ZipFile`` parses the whole central directory before it returns, which costs seconds and hundreds of MB for a
    crafted directory. Zip64 is rejected outright: none of 201 real artifacts has a locator, and an archive that
    needs it exceeds the caps anyway. ``zipfile`` applies a zip64 record whenever a locator precedes the end record,
    whatever the 32-bit fields say, so a locator alone is enough to reject.
    """
    if len(data) > limits.compressed:
        return "archive-too-large"
    at = data.rfind(_EOCD, max(0, len(data) - (0xFFFF + _EOCD_SIZE)))
    if at < 0 or at + _EOCD_SIZE > len(data):
        return "corrupt-archive"
    _, disk, cd_disk, n_disk, count, size, offset, comment = struct.unpack(
        "<4sHHHHIIH", data[at : at + _EOCD_SIZE]
    )
    if at + _EOCD_SIZE + comment > len(data):
        return "corrupt-archive"
    if at >= 20 and data[at - 20 : at - 16] == b"PK\x06\x07":
        return "zip64-unsupported"  # zipfile obeys a locator wherever it sits, so never look further.
    if 0xFFFF in (disk, cd_disk, n_disk, count) or 0xFFFFFFFF in (size, offset):
        return "zip64-unsupported"
    if disk or cd_disk or n_disk != count or offset + size > at:
        return "corrupt-archive"
    if count > limits.entries:
        return "too-many-entries"
    if count * _CENTRAL_RECORD_MIN > size:
        return "corrupt-archive"
    return "directory-too-large" if size > limits.directory else None


def _read_text(
    archive: zipfile.ZipFile, info: zipfile.ZipInfo, cap: int, limits: ArtifactLimits
) -> str:
    """Read one entry; raw bytes are bounded by ``cap`` as they arrive, the header's size is not trusted."""
    allowed = limits.ratio * max(info.compress_size, 1)
    raw = bytearray()
    with archive.open(info) as handle:
        while chunk := handle.read(CHUNK):
            raw += chunk
            if len(raw) > cap:
                raise _Skip("entry-too-large")
            if len(raw) > limits.ratio_floor and len(raw) > allowed:
                raise _Skip("ratio-exceeded")
    return raw.decode(
        "utf-8", "replace"
    )  # One decode: raw bytes plus text, no list of parts and no join.


def read_artifact(
    zip_bytes: bytes,
    *,
    limits: ArtifactLimits = DEFAULT_LIMITS,
    on_problem: Callable[[str], None] | None = None,
) -> Iterator[tuple[str, str]]:
    """Yield ``(entry_name, text)`` for ``console.log``, ``TEST-*.xml`` and ``observe-job.json`` entries of a zip.

    Nothing is extracted to disk and it never raises. Entries are yielded lazily, one at a time, in central
    directory order, so ``enumerate`` gives the entry index and duplicate names are all yielded. Entries with
    absolute or ``..`` names, directories, symlinks and every other file are skipped without being decompressed.
    Text is decoded as UTF-8 with replacement. Problems go to ``on_problem`` as short codes:

    * An entry over its cap (``entry-too-large``) or compression ratio (``ratio-exceeded``) is skipped and reading
      continues.
    * An archive problem (``archive-too-large``, ``zip64-unsupported``, ``too-many-entries``, ``directory-too-large``, ``total-too-large``,
      ``corrupt-archive``) stops the iteration. Entries already yielded stay valid. An entry whose real size exceeds
      its declared size, an encrypted entry and an unknown compression method surface as ``corrupt-archive``.
    """

    def report(problem: str) -> None:
        if on_problem is not None:
            on_problem(problem)

    problem = _precheck(zip_bytes, limits)
    if problem is not None:
        report(problem)
        return
    try:
        archive = zipfile.ZipFile(io.BytesIO(zip_bytes))
    except _ZIP_ERRORS:
        report("corrupt-archive")
        return
    with archive:
        infos = archive.infolist()
        if len(infos) > limits.entries:
            report("too-many-entries")
            return
        total = 0
        for info in infos:
            cap = _entry_cap(info, limits)
            if cap is None:
                continue
            try:
                text = _read_text(archive, info, cap, limits)
            except _Skip as skip:
                report(str(skip))
                continue
            except _ZIP_ERRORS:
                report("corrupt-archive")
                return
            total += len(text)
            if total > limits.total:
                report("total-too-large")
                return
            yield info.filename, text


def _error_record(src: ci_facts.Source, reason: str) -> Mapping[str, object]:
    return {"schemaVersion": 1, "kind": "parse-error", "source": src, "reason": reason}


def _checked(
    records: Iterable[Mapping[str, object]], src: ci_facts.Source
) -> Iterator[Mapping[str, object]]:
    for record in records:
        if ci_facts.validate_fact(record):
            yield _error_record(src, "invalid-record")
        else:
            yield record


def _has_failed_job(jobs_json: object) -> bool:
    root = _obj(jobs_json)
    jobs = _arr(root.get("jobs") if root is not None else None)
    if jobs is None:
        return False
    for raw in jobs:
        job = _obj(raw)
        if job is not None and job.get("conclusion") in FAILED_CONCLUSIONS:
            return True
    return False


ArtifactKind = Literal["lint", "test"]


def _artifact_kind(name: str) -> ArtifactKind | None:
    """The only place the artifact-name filter lives: ``lint`` (console logs), ``test`` (JUnit XML) or None."""
    if name.startswith(LINT_PREFIX):
        return "lint"
    return "test" if TEST_MARKER in name else None


def _wanted_artifacts(
    items: Iterable[ArtifactInfo],
) -> list[tuple[ArtifactInfo, ArtifactKind]]:
    """Newest artifact per name (reruns repeat names), of a known kind, unless it has expired."""
    newest: dict[str, tuple[ArtifactInfo, ArtifactKind]] = {}
    for art in items:
        kind = _artifact_kind(art.name)
        if kind is None:
            continue
        old = newest.get(art.name)
        if old is None or (art.created_at, art.artifact_id) > (
            old[0].created_at,
            old[0].artifact_id,
        ):
            newest[art.name] = (art, kind)
    return [pair for pair in newest.values() if not pair[0].expired]


def _is_truncated(jobs_json: object) -> bool:
    root = _obj(jobs_json)
    jobs = _arr(root.get("jobs") if root is not None else None)
    total = root.get("total_count") if root is not None else None
    return jobs is not None and isinstance(total, int) and total > len(jobs)


def _job_ids(jobs_json: object, attempt: int) -> dict[tuple[int, int], str]:
    """``(attempt, job id) -> job name`` for the well-formed jobs of one jobs response."""
    root = _obj(jobs_json)
    out: dict[tuple[int, int], str] = {}
    for raw in _arr(root.get("jobs") if root is not None else None) or []:
        job = _obj(raw)
        job_id = job.get("id") if job is not None else None
        name = job.get("name") if job is not None else None
        if (
            isinstance(job_id, int)
            and not isinstance(job_id, bool)
            and isinstance(name, str)
        ):
            out[(attempt, job_id)] = name
    return out


def _split_identity(
    entries: Sequence[tuple[str, str]],
) -> tuple[list[tuple[str, str]], list[str], tuple[int, int] | None]:
    """Split off ``observe-job.json``: the other entries, problem codes and ``(attempt, checkRunId)``.

    Exactly one file is accepted and it must be ``{"schemaVersion": 1, "checkRunId": n, "runAttempt": m}`` with
    positive integers; any other shape gives a problem and no identity.
    """
    rest: list[tuple[str, str]] = []
    files: list[str] = []
    for entry in entries:
        if entry[0].replace("\\", "/").rsplit("/", 1)[-1] == JOB_FILE:
            files.append(entry[1])
        else:
            rest.append(entry)
    if not files:
        return rest, [], None
    if len(files) > 1:
        return rest, ["job-identity-ambiguous"], None
    try:
        doc = _obj(cast("object", json.loads(files[0])))
    except ValueError:
        doc = None
    run_id = doc.get("checkRunId") if doc is not None else None
    attempt = doc.get("runAttempt") if doc is not None else None
    if (
        doc is None
        or doc.get("schemaVersion") != 1
        or type(doc["schemaVersion"]) is not int
        or not (type(run_id) is int and run_id > 0)
        or not (type(attempt) is int and attempt > 0)
    ):
        return rest, ["job-identity-invalid"], None
    return rest, [], (attempt, run_id)


def _artifact_records(
    kind: ArtifactKind, entries: Iterable[tuple[str, str]], source: Mapping[str, object]
) -> Iterator[Mapping[str, object]]:
    for entry, text in entries:
        is_log = entry.replace("\\", "/").rsplit("/", 1)[-1] == "console.log"
        if kind == "lint" and is_log:
            yield from ci_facts.gradle_task_failures(text, source)
            yield from ci_facts.detekt_findings(text, source)
            yield from ci_facts.spotless_violations(text, source)
        elif kind == "test" and not is_log:
            yield from ci_facts.junit_failures(text, source)


def collect(
    github: GitHub,
    *,
    workflow: str,
    limit: int,
    only_failed: bool = True,
    limits: ArtifactLimits = DEFAULT_LIMITS,
) -> Iterator[Mapping[str, object]]:
    """Yield fact records for the most recent ``limit`` completed runs of ``workflow``.

    Step and job (queue wait, runner) records come from every attempt's jobs JSON. When a run has a failed job in
    any attempt, the console logs of its ``gradle-evidence-*`` artifacts and the JUnit XML of its ``*test-results*``
    artifacts are parsed as well. With ``only_failed`` (the default) a run without any failed job yields only its job
    records. Artifact-derived records
    use the name and attempt of the job named by the artifact's ``observe-job.json`` when it matches a fetched job,
    else the artifact name as ``source.job``.
    """
    budget = MAX_DOWNLOAD_TOTAL
    budget_reported = False
    for run in github.list_runs(workflow, limit)[:limit]:
        base: dict[str, object] = {
            "runId": run.run_id,
            "workflow": run.name or workflow,
            "headSha": run.head_sha,
            "event": run.event,
        }
        run_src = ci_facts.make_source({**base, "runAttempt": run.attempt})
        failed = False
        step_records: list[Mapping[str, object]] = []
        job_records: list[Mapping[str, object]] = []
        job_names: dict[tuple[int, int], str] = {}
        if run.attempt > MAX_ATTEMPTS:
            yield _error_record(run_src, "attempts-truncated")
        for attempt in range(max(1, run.attempt - MAX_ATTEMPTS + 1), run.attempt + 1):
            src = ci_facts.make_source({**base, "runAttempt": attempt})
            try:
                jobs = github.get_jobs(run.run_id, attempt)
            except GitHubError:
                # Errors are never filtered out, whatever ``only_failed`` says.
                yield _error_record(src, "github-error")
                continue
            job_names.update(_job_ids(jobs, attempt))
            if _is_truncated(jobs):
                yield _error_record(src, "truncated")
            failed = failed or _has_failed_job(jobs)
            step_records.extend(_checked(ci_facts.step_facts(jobs, src), src))
            job_records.extend(_checked(ci_facts.job_facts(jobs, src), src))
        # Job records are kept for green runs too: queue waits matter most when nothing failed, and they cost no
        # extra API calls.
        yield from job_records
        if only_failed and not failed:
            continue
        yield from step_records
        if not failed:
            continue
        try:
            listing = github.list_artifacts(run.run_id)
        except GitHubError:
            yield _error_record(run_src, "github-error")
            continue
        if listing.total > len(listing.items):
            yield _error_record(run_src, "truncated")
        wanted = _wanted_artifacts(listing.items)
        for art, kind in wanted[:MAX_ARTIFACTS_PER_RUN]:
            art_src = ci_facts.make_source(
                {**base, "runAttempt": run.attempt, "job": art.name}
            )
            if art.size > limits.compressed or art.size > budget:
                if art.size <= limits.compressed and not budget_reported:
                    budget_reported = True
                    yield _error_record(art_src, "download-budget-exhausted")
                elif art.size > limits.compressed:
                    yield _error_record(art_src, "archive-too-large")
                continue
            try:
                data = github.download_artifact(art.artifact_id, limits.compressed)
            except GitHubError:
                yield _error_record(art_src, "github-error")
                continue
            budget -= len(data)
            problems: list[str] = []
            entries = list(
                read_artifact(data, limits=limits, on_problem=problems.append)
            )
            entries, id_problems, identity = _split_identity(entries)
            problems.extend(id_problems)
            for problem in problems:
                yield _error_record(art_src, problem)
            if identity is not None:
                if identity in job_names:
                    art_src = ci_facts.make_source(
                        {**base, "runAttempt": identity[0], "job": job_names[identity]}
                    )
                else:
                    yield _error_record(art_src, "job-identity-unmatched")
            yield from _checked(_artifact_records(kind, entries, art_src), art_src)


def write_ndjson(path: Path, records: Iterable[object]) -> Counter[str]:
    """Write one JSON object per line atomically: a temporary file in the same directory, then ``os.replace``.

    Every record must be a mapping with a non-empty string ``kind`` (``ValueError``, nothing written). NaN and
    infinity are rejected, and U+2028, U+2029 and U+0085 are escaped so ``str.splitlines`` cannot split a record.
    A symlink at ``path`` is replaced, not followed.
    """
    items: list[Mapping[str, object]] = []
    for record in records:
        kind = (
            cast("Mapping[str, object]", record).get("kind")
            if isinstance(record, Mapping)
            else None
        )
        if not isinstance(kind, str) or not kind:
            raise ValueError("every record needs a non-empty string kind")
        items.append(cast("Mapping[str, object]", record))
    counts: Counter[str] = Counter()
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            for item in items:
                line = json.dumps(item, ensure_ascii=False, allow_nan=False)
                for char, escaped in _LINE_SEPARATORS.items():
                    line = line.replace(char, escaped)
                _ = handle.write(line + "\n")
                counts[str(item["kind"])] += 1
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_name, path)
    except BaseException:
        Path(tmp_name).unlink(missing_ok=True)
        raise
    return counts


@final
class Arguments(argparse.Namespace):
    """The parsed command line; ``argparse`` fills these typed attributes."""

    def __init__(self) -> None:
        super().__init__()
        self.command: str = ""
        self.repo: str = ""
        self.workflow: str = ""
        self.limit: int = 20
        self.out: Path = Path()
        self.all_runs: bool = False
        self.in_file: Path = Path()
        self.format: str = "text"
        self.top: int = 10
        self.aggregate_job: list[str] = []


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=__doc__.splitlines()[0] if __doc__ else ""
    )
    sub = parser.add_subparsers(dest="command", required=True)
    cmd = sub.add_parser("collect", help="collect facts from recent workflow runs")
    _ = cmd.add_argument("--repo", required=True, help="OWNER/NAME")
    _ = cmd.add_argument(
        "--workflow", required=True, help="workflow file name, e.g. ci.yml"
    )
    _ = cmd.add_argument(
        "--limit", type=int, default=20, help=f"runs to read (1-{MAX_RUNS})"
    )
    _ = cmd.add_argument("--out", required=True, type=Path, help="NDJSON output file")
    _ = cmd.add_argument(
        "--all-runs", action="store_true", help="include runs without a failed job"
    )
    rep = sub.add_parser("report", help="rank failures in a collected NDJSON file")
    _ = rep.add_argument(
        "--in", dest="in_file", required=True, type=Path, help="facts file"
    )
    _ = rep.add_argument("--format", choices=("text", "json"), default="text")
    _ = rep.add_argument("--top", type=int, default=10, help="rows per section (1-100)")
    _ = rep.add_argument(
        "--aggregate-job",
        action="append",
        default=[],
        metavar="NAME",
        help="job that only aggregates other jobs; repeatable, adds to the built-in set",
    )
    return parser


def main(argv: Sequence[str] | None = None, runner: Runner = _subprocess_runner) -> int:
    args = _build_parser().parse_args(argv, namespace=Arguments())
    if args.command == "report":
        if not 1 <= args.top <= MAX_RUNS:
            print(
                f"ci_observe: --top must be between 1 and {MAX_RUNS}", file=sys.stderr
            )
            return 2
        return ci_report.report_command(
            args.in_file,
            args.format,
            args.top,
            ci_report.AGGREGATE_JOBS
            | frozenset(n for n in args.aggregate_job if n.strip()),
        )
    repo, workflow, limit, out = args.repo, args.workflow, args.limit, args.out
    if not 1 <= limit <= MAX_RUNS:
        print(f"ci_observe: --limit must be between 1 and {MAX_RUNS}", file=sys.stderr)
        return 2
    try:
        github = GhCli(repo, runner)
        github.check_auth()
        counts = write_ndjson(
            out,
            collect(
                github, workflow=workflow, limit=limit, only_failed=not args.all_runs
            ),
        )
    except GitHubError as exc:
        print(f"ci_observe: {exc}", file=sys.stderr)
        return 1
    except OSError as exc:
        print(f"ci_observe: cannot write {out}: {exc.strerror}", file=sys.stderr)
        return 1
    summary = (
        ", ".join(f"{kind}={n}" for kind, n in sorted(counts.items())) or "no records"
    )
    downloads = (
        f"artifacts downloaded={github.downloads} bytes={github.downloaded_bytes}"
    )
    print(f"ci_observe: {summary}; {downloads}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
