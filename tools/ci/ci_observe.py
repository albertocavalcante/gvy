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
* Every collected run leaves one ``run`` record, so a run without jobs stays visible. Failure annotations are read for
  the failed jobs of the latest attempt only (``MAX_ANNOTATED_JOBS`` jobs per run); they carry the reason GitHub
  gives when a job never started or lost its runner, but a workflow step can print annotations too.
* Every emitted record passes ``validate_fact``; one that does not is replaced by a ``parse-error`` record.
"""

import argparse
import datetime as dt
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
from datetime import date, timedelta
from pathlib import Path
from typing import Literal, Protocol, TypeAlias, cast, final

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
# Failed jobs per run whose annotations are read, one request each (two after an error).
MAX_ANNOTATED_JOBS = 20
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
    created_at: str = ""  # ISO 8601 UTC; decides the store day.
    status: str = "completed"
    updated_at: str = ""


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

    def get_annotations(self, job_id: int) -> object: ...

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
                    _opt_str(run.get("created_at")) or "",
                    _opt_str(run.get("status")) or "",
                    _opt_str(run.get("updated_at")) or "",
                )
            )
        return runs

    def get_jobs(self, run_id: int, attempt: int) -> object:
        rid, att = _positive_int(run_id, "run id"), _positive_int(attempt, "attempt")
        path = f"repos/{self._repo}/actions/runs/{rid}/attempts/{att}/jobs"
        return self._api_json(path, {"per_page": 100})

    def get_annotations(self, job_id: int) -> object:
        """Annotations of one job; the id of an Actions job is also the id of its check run."""
        jid = _positive_int(job_id, "job id")
        path = f"repos/{self._repo}/check-runs/{jid}/annotations"
        # One more than is kept, so a cut list is noticed.
        return self._api_json(path, {"per_page": ci_facts.MAX_ANNOTATIONS + 1})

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


def _failed_jobs(jobs_json: object) -> list[dict[str, object]]:
    root = _obj(jobs_json)
    jobs = _arr(root.get("jobs") if root is not None else None) or []
    return [
        job
        for raw in jobs
        if (job := _obj(raw)) is not None
        and job.get("conclusion") in FAILED_CONCLUSIONS
    ]


def _try_annotations(github: GitHub, job_id: int) -> object | None:
    """The annotations response, after one immediate retry for a transient error; None when both requests fail."""
    for _ in range(2):
        try:
            return github.get_annotations(job_id)
        except GitHubError:
            continue
    return None


def _annotation_records(
    github: GitHub, jobs_json: object, src: ci_facts.Source
) -> Iterator[Mapping[str, object]]:
    """Failure annotations of the failed jobs in one jobs response, for at most ``MAX_ANNOTATED_JOBS`` jobs."""
    jobs = _failed_jobs(jobs_json)
    if len(jobs) > MAX_ANNOTATED_JOBS:
        yield _error_record(src, "annotations-truncated")
    for job in jobs[:MAX_ANNOTATED_JOBS]:
        job_id, name = job.get("id"), job.get("name")
        if type(job_id) is not int or not isinstance(name, str):
            continue
        annotations = _try_annotations(github, job_id)
        if annotations is None:
            # Not a retryable reason: annotations only explain a failure, so a token that may not read them must not
            # keep the run's other facts out of the store.
            yield _error_record(src, "annotations-unavailable")
            continue
        yield from ci_facts.annotation_facts(annotations, src, job=name)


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
    accept: Callable[[RunInfo], bool] | None = None,
    done: list[RunInfo] | None = None,
) -> Iterator[Mapping[str, object]]:
    """Yield fact records for the most recent ``limit`` completed runs of ``workflow``.

    Every run yields one ``run`` record. Step and job (queue wait, runner) records come from every attempt's jobs
    JSON. When a run has a failed job in any attempt, the console logs of its ``gradle-evidence-*`` artifacts and the
    JUnit XML of its ``*test-results*`` artifacts are parsed as well. Failed jobs of the latest attempt also yield
    their failure annotations. With ``only_failed`` (the default) a run without any failed job yields only its run
    and job records. Artifact-derived records use the name and attempt of the job named by the artifact's ``observe-job.json`` when it matches a fetched job,
    else the artifact name as ``source.job``.

    Runs that are not completed, or that ``accept`` rejects, are skipped. Each run that is collected is appended to
    ``done`` before its records are yielded.
    """
    budget = MAX_DOWNLOAD_TOTAL
    for run in github.list_runs(workflow, limit)[:limit]:
        if run.status != "completed":
            continue
        if accept is not None and not accept(run):
            continue
        if done is not None:
            done.append(run)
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
        latest_jobs: object = None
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
            if attempt == run.attempt:
                latest_jobs = jobs
            job_names.update(_job_ids(jobs, attempt))
            if _is_truncated(jobs):
                yield _error_record(src, "truncated")
            failed = failed or bool(_failed_jobs(jobs))
            step_records.extend(_checked(ci_facts.step_facts(jobs, src), src))
            job_records.extend(_checked(ci_facts.job_facts(jobs, src), src))
        run_record = ci_facts.run_fact(latest_jobs, run_src, conclusion=run.conclusion)
        yield from _checked([run_record], run_src)
        # Job records are kept for green runs too: queue waits matter most when nothing failed, and they cost no
        # extra API calls.
        # TODO(#2888): Record collection mode in state.json so a later --all-runs pass can backfill green steps.
        #   See: https://github.com/albertocavalcante/gvy/issues/2888
        yield from job_records
        yield from _checked(_annotation_records(github, latest_jobs, run_src), run_src)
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
        budget_reported = False
        wanted = _wanted_artifacts(listing.items)
        if len(wanted) > MAX_ARTIFACTS_PER_RUN:
            yield _error_record(run_src, "truncated")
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
    lines, counts = _encode(records)
    _atomic_write(path, lines)
    return counts


def _encode(records: Iterable[object]) -> tuple[list[str], Counter[str]]:
    """The NDJSON lines of ``records`` and their kind counts; the validation ``write_ndjson`` documents."""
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
    lines: list[str] = []
    for item in items:
        line = json.dumps(item, ensure_ascii=False, allow_nan=False)
        for char, escaped in _LINE_SEPARATORS.items():
            line = line.replace(char, escaped)
        lines.append(line + "\n")
    return lines, Counter(str(item["kind"]) for item in items)


def _fsync_dir(directory: Path) -> None:
    """Flush directory entry changes (such as ``os.replace``) to durable storage on POSIX."""
    dir_fd = os.open(directory, os.O_RDONLY)
    try:
        os.fsync(dir_fd)
    finally:
        os.close(dir_fd)


def _atomic_write(path: Path, chunks: Iterable[str]) -> None:
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            for chunk in chunks:
                _ = handle.write(chunk)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_name, path)
    except BaseException:
        Path(tmp_name).unlink(missing_ok=True)
        raise
    _fsync_dir(path.parent)


StoreError = ci_report.StoreError
read_regular = ci_report.read_regular

STATE_FILE = "state.json"
# Errors another collection can cure. The rest (truncation, oversized or corrupt artifacts) repeat identically on
# an immutable run, so such a run is recorded as collected, error records included, instead of being refetched forever.
RETRYABLE_REASONS = frozenset({"github-error", "download-budget-exhausted"})
MAX_STATE_BYTES = 1024 * 1024
MAX_STATE_RUNS = 10_000
MAX_DAY_BYTES = 64 * 1024 * 1024
RETENTION = timedelta(days=120)
_MAX_ATTEMPT = 1_000
_DAY = re.compile(r"^\d{4}-\d{2}-\d{2}$")
State: TypeAlias = dict[
    int, tuple[int, str]
]  # run id -> (latest attempt, UTC day of creation)
Pending: TypeAlias = dict[
    int, set[str]
]  # run id -> days that may hold uncommitted facts


def _valid_day(text: str) -> date | None:
    try:
        return date.fromisoformat(text) if _DAY.fullmatch(text) else None
    except ValueError:
        return None


def _no_duplicates(pairs: list[tuple[str, object]]) -> dict[str, object]:
    keys = [key for key, _ in pairs]
    if len(set(keys)) != len(keys):
        raise ValueError("duplicate key")
    return dict(pairs)


def load_state(path: Path, today: date) -> tuple[State, Pending]:
    """Read successful watermarks and optional pending day locations (legacy stores omit pending)."""
    data = read_regular(path, MAX_STATE_BYTES)
    if data is None:
        return {}, {}
    try:
        loaded = cast("object", json.loads(data, object_pairs_hook=_no_duplicates))
    except (ValueError, RecursionError) as exc:
        raise StoreError(f"{path} is unreadable: not valid JSON") from exc
    root = _obj(loaded)
    runs = _obj(root.get("runs")) if root is not None else None
    version = root.get("version") if root is not None else None
    if root is None or runs is None or set(root) - {"version", "runs", "pending"}:
        raise StoreError(f"{path} is malformed")
    if type(version) is not int or version != 1 or len(runs) > MAX_STATE_RUNS:
        raise StoreError(f"{path} has an unsupported version or too many runs")
    raw_pending = _obj(root.get("pending", {}))
    if raw_pending is None or len(runs.keys() | raw_pending.keys()) > MAX_STATE_RUNS:
        raise StoreError(f"{path} has malformed pending locations or too many runs")
    for key in runs.keys() | raw_pending.keys():
        if not (key.isascii() and key.isdigit() and len(key) <= 16) or key.startswith(
            "0"
        ):
            raise StoreError(f"{path} has a malformed run id")
    state: State = {}
    for key, value in runs.items():
        entry = _arr(value)
        if entry is None or len(entry) != 2:
            raise StoreError(f"{path} has a malformed entry for run {key}")
        attempt, day = entry
        parsed = _valid_day(day) if isinstance(day, str) else None
        if (
            type(attempt) is not int
            or not 0 < attempt <= _MAX_ATTEMPT
            or parsed is None
        ):
            raise StoreError(f"{path} has a malformed entry for run {key}")
        if parsed > today + timedelta(days=1):
            raise StoreError(f"{path} has a future date for run {key}")
        state[int(key)] = (attempt, cast("str", day))
    pending: Pending = {}
    for key, value in raw_pending.items():
        entries = _arr(value)
        locations: set[str] = set()
        if not entries:
            raise StoreError(f"{path} has malformed pending locations for run {key}")
        for day in entries:
            parsed = _valid_day(day) if isinstance(day, str) else None
            if parsed is None or parsed > today + timedelta(days=1):
                raise StoreError(f"{path} has malformed pending day for run {key}")
            locations.add(cast("str", day))
        pending[int(key)] = locations
    return state, pending


def _encode_state(path: Path, state: State, pending: Pending) -> list[str]:
    runs = {str(k): [a, d] for k, (a, d) in sorted(state.items())}
    locations = {str(k): sorted(days) for k, days in sorted(pending.items())}
    payload: dict[str, object] = {"version": 1, "runs": runs}
    if locations:
        payload["pending"] = locations
    line = json.dumps(payload) + "\n"
    if len(runs.keys() | locations.keys()) > MAX_STATE_RUNS:
        raise StoreError(f"{path} would exceed {MAX_STATE_RUNS} runs")
    if len(line.encode("utf-8")) > MAX_STATE_BYTES:
        raise StoreError(f"{path} would exceed {MAX_STATE_BYTES} bytes")
    return [line]


def _record_run(record: Mapping[str, object]) -> int | None:
    source = _obj(record.get("source"))
    run_id = source.get("runId") if source is not None else None
    return run_id if type(run_id) is int else None


def _is_retryable_error(record: Mapping[str, object]) -> bool:
    return (
        record.get("kind") == "parse-error"
        and record.get("reason") in RETRYABLE_REASONS
    )


def _read_day(
    path: Path,
    replaced: set[int],
    strip_retryable_errors: set[int] | None = None,
) -> list[Mapping[str, object]]:
    """Valid records of one day file without those of ``replaced`` runs; anything unreadable fails closed."""
    data = read_regular(path, MAX_DAY_BYTES)
    kept: list[Mapping[str, object]] = []
    for seen, line in enumerate((data or b"").splitlines(), start=1):
        if seen > ci_report.MAX_RECORDS:
            raise StoreError(f"{path} has more than {ci_report.MAX_RECORDS} records")
        try:
            parsed = (
                cast("object", json.loads(line))
                if len(line) <= ci_report.MAX_LINE_BYTES
                else None
            )
        except (ValueError, RecursionError):
            parsed = None
        record = _obj(parsed)
        if record is None or ci_facts.validate_fact(record):
            raise StoreError(f"{path} has an invalid record")
        run_id = _record_run(record)
        if run_id in replaced:
            continue
        if (
            strip_retryable_errors
            and run_id in strip_retryable_errors
            and _is_retryable_error(record)
        ):
            continue
        kept.append(record)
    return kept


def _run_day(run: RunInfo, known: str) -> str | None:
    """UTC day of the run's creation: its ``created_at``, else the day the store recorded, else ``updated_at``."""
    for text in (run.created_at, known, run.updated_at):
        if _valid_day(text[:10]) is not None:
            return text[:10]
    return None


def collect_to_store(
    github: GitHub,
    store: Path,
    *,
    workflow: str,
    limit: int,
    today: date,
    only_failed: bool = True,
) -> tuple[Counter[str], int]:
    """Collect runs the store has not seen into ``store/facts-YYYY-MM-DD.ndjson`` (UTC day of run creation).

    Returns the record counts and the number of runs skipped as already collected. A day file is rewritten whole
    with ``write_ndjson`` (temporary file, fsync, ``os.replace``) after every touched day file has been read and
    validated, so a ``StoreError`` changes nothing: replacing a run's earlier records needs a
    rewrite, and a rewrite cannot be torn. Pending locations are recorded before day writes; successful
    watermarks are advanced only after them. A crash or retryable error therefore leaves all known day locations
    available for the next collection, which replaces facts by run id. A run with a retryable error record is
    not marked done so the next collection retries it (preserving previously collected facts when an earlier
    attempt is already recorded); a run with
    only permanent parse errors is recorded so immutable runs are not refetched forever; a run without a usable
    day or older than the retention window is neither collected nor marked.
    """
    store.mkdir(parents=True, exist_ok=True)
    state_path = store / STATE_FILE
    state, locations = load_state(state_path, today)
    loaded_state_count = len(state)
    loaded_locations = locations.copy()
    cutoff = (today - RETENTION).isoformat()
    latest = (today + timedelta(days=1)).isoformat()
    days: dict[int, str] = {}
    done: list[RunInfo] = []
    skipped = 0

    def accept(run: RunInfo) -> bool:
        nonlocal skipped
        if run.run_id in days:
            return False  # The same run listed twice (a page shifted mid-fetch).
        # A creation timestamp may predate the updated-at fallback recorded before a crash.
        known = state.get(run.run_id, (0, min(locations.get(run.run_id, {""}))))[1]
        day = _run_day(run, known)
        if day is not None and day > latest:
            day = None  # A date load_state would refuse next time.
        if day is None:
            print(
                f"ci_observe: run {run.run_id} has no usable date; skipped",
                file=sys.stderr,
            )
        elif day >= cutoff and state.get(run.run_id, (0, ""))[0] >= run.attempt:
            skipped += 1
        elif day >= cutoff:
            days[run.run_id] = day
            return True
        return False

    fresh = list(
        collect(
            github,
            workflow=workflow,
            limit=limit,
            only_failed=only_failed,
            accept=accept,
            done=done,
        )
    )
    failed = {
        _record_run(r)
        for r in fresh
        if r["kind"] == "parse-error" and r.get("reason") in RETRYABLE_REASONS
    }
    for run in done:
        if (
            run.run_id <= 0
            or len(str(run.run_id)) > 16
            or not 0 < run.attempt <= _MAX_ATTEMPT
        ):
            raise StoreError(
                f"run {run.run_id} attempt {run.attempt} is outside state limits"
            )
    # A retryable failure on a run that already has complete prior facts preserves those facts
    # while recording only the retryable error so the next collection retries the new attempt.
    preserved_retry = {
        run.run_id for run in done if run.run_id in failed and run.run_id in state
    }
    touched: dict[str, set[int]] = {}
    for run in done:
        old = state.get(run.run_id)
        known_days = {days[run.run_id], *locations.get(run.run_id, ())}
        if old:
            known_days.add(old[1])
        for day in known_days:
            ids = touched.setdefault(day, set())
            if run.run_id not in preserved_retry:
                ids.add(run.run_id)
        locations[run.run_id] = known_days
    pending: list[tuple[Path, list[str]]] = []
    written_counts: Counter[str] = Counter()
    for day, ids in sorted(touched.items()):
        path = store / f"facts-{day}.ndjson"
        added = [
            r
            for r in fresh
            if days.get(_record_run(r) or 0) == day
            and (_record_run(r) not in preserved_retry or _is_retryable_error(r))
        ]
        written_counts.update(str(record["kind"]) for record in added)
        records = [*_read_day(path, ids, preserved_retry), *added]
        lines, _ = _encode(records)
        # The readers refuse what exceeds these caps, so refuse to write it, before anything changes.
        if (
            len(lines) > ci_report.MAX_RECORDS
            or sum(len(line.encode("utf-8")) for line in lines) > MAX_DAY_BYTES
            or any(
                len(line.encode("utf-8")) > ci_report.MAX_LINE_BYTES for line in lines
            )
        ):
            raise StoreError(f"{path} would exceed the day file size limits")
        pending.append((path, lines))
    state = {k: value for k, value in state.items() if value[1] >= cutoff}
    locations = {
        k: retained
        for k, values in locations.items()
        if (retained := {day for day in values if day >= cutoff})
    }
    journal = _encode_state(state_path, state, locations)
    for run in done:
        if run.run_id not in failed:
            state[run.run_id] = (run.attempt, days[run.run_id])
            _ = locations.pop(run.run_id, None)
        elif run.run_id not in preserved_retry:
            locations[run.run_id] = {days[run.run_id]}
    committed = _encode_state(state_path, state, locations)
    if done:
        _atomic_write(state_path, journal)
    for path, lines in pending:
        _atomic_write(path, lines)
    if done or len(state) != loaded_state_count or locations != loaded_locations:
        _atomic_write(state_path, committed)
    return written_counts, skipped


@final
class Arguments(argparse.Namespace):
    """The parsed command line; ``argparse`` fills these typed attributes."""

    def __init__(self) -> None:
        super().__init__()
        self.command: str = ""
        self.repo: str = ""
        self.workflow: str = ""
        self.limit: int = 20
        self.out: Path | None = None
        self.store: Path | None = None
        self.all_runs: bool = False
        self.in_file: Path = Path()
        self.format: str = "text"
        self.top: int = 10
        self.aggregate_job: list[str] = []
        self.days: int = 30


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
    target = cmd.add_mutually_exclusive_group(required=True)
    _ = target.add_argument("--out", type=Path, help="NDJSON output file")
    _ = target.add_argument(
        "--store", type=Path, help="incremental daily fact store directory"
    )
    _ = cmd.add_argument(
        "--all-runs", action="store_true", help="include runs without a failed job"
    )
    rep = sub.add_parser("report", help="rank failures in a collected NDJSON file")
    _ = rep.add_argument(
        "--in",
        dest="in_file",
        required=True,
        type=Path,
        help="facts file or store directory",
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
    _ = rep.add_argument(
        "--days", type=int, default=30, help="newest day files of a store (1-400)"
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
        if not 1 <= args.days <= 400:
            print("ci_observe: --days must be between 1 and 400", file=sys.stderr)
            return 2
        return ci_report.report_command(
            args.in_file,
            args.format,
            args.top,
            ci_report.AGGREGATE_JOBS
            | frozenset(n for n in args.aggregate_job if n.strip()),
            args.days,
        )
    repo, workflow, limit, out = args.repo, args.workflow, args.limit, args.out
    if not 1 <= limit <= MAX_RUNS:
        print(f"ci_observe: --limit must be between 1 and {MAX_RUNS}", file=sys.stderr)
        return 2
    already = 0
    try:
        github = GhCli(repo, runner)
        github.check_auth()
        if args.store is not None:
            out = args.store
            counts, already = collect_to_store(
                github,
                args.store,
                workflow=workflow,
                limit=limit,
                today=dt.datetime.now(dt.UTC).date(),
                only_failed=not args.all_runs,
            )
        else:
            counts = write_ndjson(
                cast("Path", out),
                collect(
                    github,
                    workflow=workflow,
                    limit=limit,
                    only_failed=not args.all_runs,
                ),
            )
    except (GitHubError, StoreError) as exc:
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
    if args.store is not None:
        summary += f"; runs skipped={already}"
    print(f"ci_observe: {summary}; {downloads}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
