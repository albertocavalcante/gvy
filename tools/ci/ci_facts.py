# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Pure CI fact parsers: strings and JSON values in, plain records out.

No network, process or file-system access happens here. Callers collect the evidence (GitHub jobs JSON, Gradle
``console.log``, JUnit XML) and pass the run identity as ``source``; the parsers never invent ``source`` values.
Record shapes are described by ``ci-facts.schema.json`` and checked by :func:`validate_fact`.

Log formats were checked against real failed lint runs (Gradle console logs of GitHub Actions runs 49587093877,
49646323740 and 48996726123, excerpted under ``tools/ci/fixtures/ci-facts``).

Trust and bounds:

* Console lines and test output are untrusted. Test code can print text that looks like ``> Task :x FAILED`` or a
  detekt finding, so records say what a log claims, not what Gradle did.
* The parsers bound their own work (``MAX_LINE``, ``MAX_LOG``, ``MAX_XML``, ``MAX_TAG``, ``MAX_RECORDS``) and their
  output (``MAX_FIELD`` per string, ``MAX_MESSAGE`` for test messages). The caller must also bound download size
  before the text reaches these functions.
* Every string field is stripped of control characters and ANSI escapes. Nothing is escaped for Markdown or HTML:
  rendering code must escape for its output format.
* ``file`` is a repository-relative label, never a capability. Consumers must never open it. A path that is
  absolute, has a drive letter, a ``..`` segment or empty segments is rejected: ``file`` is None and
  ``fileRejected`` is True; the raw value is not kept.
"""

import math
import re
import sys
from collections.abc import Iterator, Mapping, Sequence
from dataclasses import dataclass, field
from datetime import datetime
from typing import Literal, TypedDict, cast

SCHEMA_VERSION = 1
MAX_LINE = 8192
MAX_LOG = 64 * 1024 * 1024
MAX_XML = 8 * 1024 * 1024
MAX_TAG = 64 * 1024
MAX_RECORDS = 10_000
MAX_FIELD = 512
MAX_MESSAGE = 300
MAX_LABELS = 16
MAX_ANNOTATIONS = 50  # Per job.
SOURCE_KEYS = ("runId", "runAttempt", "workflow", "job", "headSha", "event")


class Source(TypedDict):
    runId: str | int | None
    runAttempt: int | None
    workflow: str | None
    job: str | None
    headSha: str | None
    event: str | None


class JobFact(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["job"]
    source: Source
    job: str
    conclusion: str | None
    queuedSeconds: float | None
    durationSeconds: float | None
    runnerLabels: list[str]
    runnerName: str | None
    runnerGroup: str | None


class StepFact(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["step"]
    source: Source
    job: str
    step: str
    number: int | None
    conclusion: str | None
    durationSeconds: float | None


class RunFact(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["run"]
    source: Source
    conclusion: str | None
    jobCount: int | None


class JobAnnotation(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["job-annotation"]
    source: Source
    job: str
    message: str


class GradleTaskFailure(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["gradle-task-failure"]
    source: Source
    taskPath: str
    module: str
    task: str


class LintFinding(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["lint-finding"]
    source: Source
    tool: Literal["detekt"]
    rule: str
    file: str | None
    fileRejected: bool
    line: int
    column: int
    message: str


class FormatViolation(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["format-violation"]
    source: Source
    tool: Literal["spotless"]
    task: str | None
    file: str | None
    fileRejected: bool


class TestCaseFailure(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["test-failure"]
    source: Source
    suite: str
    className: str
    name: str
    outcome: Literal["failure", "error"]
    type: str | None
    message: str


class ParseError(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["parse-error"]
    source: Source
    reason: str


class FlakyTest(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["flaky-test"]
    runId: str | None
    headSha: str | None
    job: str
    className: str
    name: str
    failedAttempts: list[int]
    passedAttempt: int


Fact = (
    StepFact
    | JobFact
    | RunFact
    | JobAnnotation
    | GradleTaskFailure
    | LintFinding
    | FormatViolation
    | TestCaseFailure
    | ParseError
    | FlakyTest
)

# Payload field types per kind; `?` marks a nullable field, `[]` an array. Mirrored by ci-facts.schema.json.
FIELD_TYPES: Mapping[str, Mapping[str, str]] = {
    "step": {
        "job": "string",
        "step": "string",
        "number": "integer?",
        "conclusion": "string?",
        "durationSeconds": "number?",
    },
    "job": {
        "job": "string",
        "conclusion": "string?",
        "queuedSeconds": "number?",
        "durationSeconds": "number?",
        "runnerLabels": "string[]",
        "runnerName": "string?",
        "runnerGroup": "string?",
    },
    "run": {"conclusion": "string?", "jobCount": "integer?"},
    "job-annotation": {"job": "string", "message": "string"},
    "gradle-task-failure": {"taskPath": "string", "module": "string", "task": "string"},
    "lint-finding": {
        "tool": "string",
        "rule": "string",
        "file": "string?",
        "fileRejected": "boolean",
        "line": "integer",
        "column": "integer",
        "message": "string",
    },
    "format-violation": {
        "tool": "string",
        "task": "string?",
        "file": "string?",
        "fileRejected": "boolean",
    },
    "test-failure": {
        "suite": "string",
        "className": "string",
        "name": "string",
        "outcome": "string",
        "type": "string?",
        "message": "string",
    },
    "parse-error": {"reason": "string"},
    "flaky-test": {
        "runId": "string?",
        "headSha": "string?",
        "job": "string",
        "className": "string",
        "name": "string",
        "failedAttempts": "integer[]",
        "passedAttempt": "integer",
    },
}
ENUMS: Mapping[str, Sequence[str]] = {
    "lint-finding.tool": ("detekt",),
    "format-violation.tool": ("spotless",),
    "test-failure.outcome": ("failure", "error"),
}
# Kinds that are derived from several records and therefore carry no `source`.
NO_SOURCE_KINDS = ("flaky-test",)
# Longest allowed string per field; `kind.field` overrides the MAX_FIELD default.
MAX_LENGTHS: Mapping[str, int] = {"test-failure.message": MAX_MESSAGE}
SOURCE_TYPES: Mapping[str, str] = {
    "runId": "string|integer?",
    "runAttempt": "integer?",
    "workflow": "string?",
    "job": "string?",
    "headSha": "string?",
    "event": "string?",
}


def _obj(value: object) -> dict[str, object] | None:
    """Narrow a JSON value to an object; the only place an untyped dict is cast."""
    return cast("dict[str, object]", value) if isinstance(value, dict) else None


def _arr(value: object) -> list[object] | None:
    return cast("list[object]", value) if isinstance(value, list) else None


def _int(value: object) -> int | None:
    return value if isinstance(value, int) and not isinstance(value, bool) else None


_CSI = r"\x1b\[[0-?]*[ -/]*[@-~]"
_OSC = r"\x1b\][^\x07\x1b\r\n]*(?:\x07|\x1b\\)"
# An unterminated OSC loses only its two-character introducer, so the rest of the line stays parseable.
_ANSI = re.compile(f"{_CSI}|{_OSC}|\x1b\\]")
# C0, DEL, C1, and invisible or bidirectional formatting characters that would change how a report renders; and lone
# surrogates, which JSON can carry but UTF-8 cannot encode.
_CONTROL = re.compile(
    "[\x00-\x1f\x7f-\x9f\u200b-\u200f\u2028-\u202e\u2066-\u2069\ufeff\ud800-\udfff]"
)


def _clean(text: str, limit: int = MAX_FIELD, *, ellipsis: bool = True) -> str:
    """Remove ANSI CSI/OSC sequences and C0, C1 and DEL controls, then bound the length (ordinary spaces stay)."""
    # Bound the work first: a hostile value is cut before any regex sees it.
    text = _CONTROL.sub("", _ANSI.sub("", text[: 4 * limit]))
    if len(text) <= limit:
        return text
    return text[: limit - 1] + "…" if ellipsis else text[:limit]


def _clean_opt(value: object) -> str | None:
    return _clean(value) if isinstance(value, str) else None


def make_source(source: Mapping[str, object] | None) -> Source:
    """Copy the six known identity fields; anything missing or mistyped becomes None."""
    data: Mapping[str, object] = source if source is not None else {}
    run_id = data.get("runId")
    return Source(
        runId=_clean(run_id) if isinstance(run_id, str) else _int(run_id),
        runAttempt=_int(data.get("runAttempt")),
        workflow=_clean_opt(data.get("workflow")),
        job=_clean_opt(data.get("job")),
        headSha=_clean_opt(data.get("headSha")),
        event=_clean_opt(data.get("event")),
    )


def _parse_error(src: Source, reason: str) -> ParseError:
    return ParseError(schemaVersion=1, kind="parse-error", source=src, reason=reason)


_TIMESTAMP = re.compile(
    r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]+)?Z "
)
_LINE_END = re.compile(r"\r\n|\r|\n")


def _log_text(text: object) -> tuple[str, bool]:
    """The bounded log text and whether it was cut at MAX_LOG; non-strings count as empty."""
    if not isinstance(text, str):
        return "", False
    return (text[:MAX_LOG], True) if len(text) > MAX_LOG else (text, False)


def _log_lines(text: str) -> Iterator[str]:
    """Lazily yield lines (any line ending), each bounded, with ANSI escapes and a GitHub timestamp removed."""
    if text == "":
        return
    pos = 0
    while True:
        match = _LINE_END.search(text, pos)
        end = match.start() if match else len(text)
        yield _TIMESTAMP.sub("", _ANSI.sub("", text[pos : min(end, pos + MAX_LINE)]))
        if match is None:
            return
        pos = match.end()


def _duration(start: object, end: object) -> float | None:
    if not isinstance(start, str) or not isinstance(end, str):
        return None
    try:
        seconds = (
            datetime.fromisoformat(end) - datetime.fromisoformat(start)
        ).total_seconds()
    except (ValueError, TypeError):
        return None
    return seconds if seconds >= 0 else None


_UTC_TIME = re.compile(
    r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:Z|\+00:00)"
)


def seconds_between(start: object, end: object) -> float | None:
    """Seconds from ``start`` to ``end``; both must be ``YYYY-MM-DDTHH:MM:SS`` UTC (``Z`` or ``+00:00``).

    None when either is missing, malformed, in another form or zone, or when ``end`` is before ``start``.
    """
    if not isinstance(start, str) or not isinstance(end, str):
        return None
    if not _UTC_TIME.fullmatch(start) or not _UTC_TIME.fullmatch(end):
        return None
    try:
        first = datetime.fromisoformat(start)
        last = datetime.fromisoformat(end)
    except ValueError:
        return None
    seconds = (last - first).total_seconds()
    return seconds if seconds >= 0 else None


def job_facts(
    jobs_json: object, source: Mapping[str, object] | None
) -> list[JobFact | ParseError]:
    """One ``job`` record per job of a "list jobs for a workflow run" response: queue wait and runner identity."""
    src = make_source(source)
    root = _obj(jobs_json)
    jobs = _arr(root.get("jobs")) if root is not None else None
    out: list[JobFact | ParseError] = []
    for index, raw_job in enumerate(jobs or []):
        job = _obj(raw_job)
        name = job.get("name") if job is not None else None
        if job is None or not isinstance(name, str):
            continue
        if index >= MAX_RECORDS:
            out.append(_parse_error(src, "too-many-records"))
            return out
        labels = _arr(job.get("labels")) or []
        out.append(
            JobFact(
                schemaVersion=1,
                kind="job",
                source=src,
                job=_clean(name),
                conclusion=_clean_opt(job.get("conclusion")),
                queuedSeconds=seconds_between(
                    job.get("created_at"), job.get("started_at")
                ),
                durationSeconds=seconds_between(
                    job.get("started_at"), job.get("completed_at")
                ),
                runnerLabels=[
                    _clean(label) for label in labels if isinstance(label, str)
                ][:MAX_LABELS],
                runnerName=_clean_opt(job.get("runner_name")),
                runnerGroup=_clean_opt(job.get("runner_group_name")),
            )
        )
    return out


def run_fact(
    jobs_json: object, source: Mapping[str, object] | None, *, conclusion: str | None
) -> RunFact:
    """The run itself, so a run without any job still leaves a record.

    ``jobs_json`` is the latest attempt's jobs response; ``jobCount`` is None when it could not be read.
    """
    root = _obj(jobs_json)
    jobs = _arr(root.get("jobs")) if root is not None else None
    total = _int(root.get("total_count")) if root is not None else None
    return RunFact(
        schemaVersion=1,
        kind="run",
        source=make_source(source),
        conclusion=_clean_opt(conclusion),
        jobCount=None if jobs is None else max(len(jobs), total or 0),
    )


def annotation_facts(
    annotations_json: object, source: Mapping[str, object] | None, *, job: str
) -> list[JobAnnotation | ParseError]:
    """One ``job-annotation`` record per failure annotation of ``job`` ("list check run annotations" response).

    Only the first non-blank line is kept: runner crashes put a stack trace below it. The text is untrusted: a
    workflow step can print any annotation it likes, so a record says what the job claims.
    """
    src = make_source(source)
    items = _arr(annotations_json)
    if items is None:
        return [_parse_error(src, "annotations-invalid")]
    out: list[JobAnnotation | ParseError] = []
    for raw in items[:MAX_ANNOTATIONS]:
        item = _obj(raw)
        message = item.get("message") if item is not None else None
        if (
            item is None
            or item.get("annotation_level") != "failure"
            or not isinstance(message, str)
        ):
            continue
        lines = map(_clean, _LINE_END.split(message[: 4 * MAX_FIELD]))
        first = next((line for line in lines if line.strip()), None)
        if first is not None:
            out.append(
                JobAnnotation(
                    schemaVersion=1,
                    kind="job-annotation",
                    source=src,
                    job=_clean(job),
                    message=first,
                )
            )
    if len(items) > MAX_ANNOTATIONS:
        out.append(_parse_error(src, "annotations-truncated"))
    return out


def step_facts(
    jobs_json: object, source: Mapping[str, object] | None
) -> list[StepFact | ParseError]:
    """One ``step`` record per step of every job in a "list jobs for a workflow run" response."""
    src = make_source(source)
    root = _obj(jobs_json)
    jobs = _arr(root.get("jobs")) if root is not None else None
    out: list[StepFact | ParseError] = []
    steps_seen = 0
    for job_index, raw_job in enumerate(jobs or []):
        job = _obj(raw_job)
        job_name = job.get("name") if job is not None else None
        steps = _arr(job.get("steps")) if job is not None else None
        if not isinstance(job_name, str) or steps is None:
            continue
        if job_index >= MAX_RECORDS:
            out.append(_parse_error(src, "too-many-records"))
            return out
        clean_job = _clean(job_name)  # Once per job, not once per step.
        for raw_step in steps:
            steps_seen += 1  # Every step examined counts, valid or not.
            if steps_seen > MAX_RECORDS:
                out.append(_parse_error(src, "too-many-records"))
                return out
            step = _obj(raw_step)
            step_name = step.get("name") if step is not None else None
            if step is None or not isinstance(step_name, str):
                continue
            out.append(
                StepFact(
                    schemaVersion=1,
                    kind="step",
                    source=src,
                    job=clean_job,
                    step=_clean(step_name),
                    number=_int(step.get("number")),
                    conclusion=_clean_opt(step.get("conclusion")),
                    durationSeconds=_duration(
                        step.get("started_at"), step.get("completed_at")
                    ),
                )
            )
    return out


def split_task_path(task_path: str) -> tuple[str, str]:
    """Split ``:parser:native:detekt`` into module ``parser:native`` and task ``detekt``; root tasks have module ""."""
    parts = [part for part in task_path.split(":") if part]
    task = parts.pop() if parts else ""
    return ":".join(parts), task


# A Gradle task path: `:name` segments with no whitespace and no empty segment.
_PATH = r":[^\s:']+(?::[^\s:']+)*"
_TASK_FAILED = re.compile(rf"^> Task ({_PATH}) FAILED\s*$")
_EXECUTION_FAILED = re.compile(rf"Execution failed for task '({_PATH})'")


def gradle_task_failures(
    console_text: object, source: Mapping[str, object] | None
) -> list[GradleTaskFailure | ParseError]:
    """One ``gradle-task-failure`` record per ``> Task <path> FAILED`` line.

    Console lines are untrusted: test output can print a forged ``> Task :x FAILED`` line.
    """
    src = make_source(source)
    text, cut = _log_text(console_text)
    out: list[GradleTaskFailure | ParseError] = []
    for line in _log_lines(text):
        match = _TASK_FAILED.match(line)
        if not match:
            continue
        if len(out) >= MAX_RECORDS:
            out.append(_parse_error(src, "too-many-records"))
            break
        module, task = split_task_path(match.group(1))
        out.append(
            GradleTaskFailure(
                schemaVersion=1,
                kind="gradle-task-failure",
                source=src,
                taskPath=_clean(match.group(1)),
                module=_clean(module),
                task=_clean(task),
            )
        )
    if cut:
        out.append(_parse_error(src, "input-truncated"))
    return out


_WORKSPACE = re.compile(r"^(?:[A-Za-z]:)?/(?:.*?/)?(?:work|a)/([^/]+)/\1/(.+)$")
_DRIVE = re.compile(r"^[A-Za-z]:")


def _is_absolute(path: str) -> bool:
    return path.startswith("/") or _DRIVE.match(path) is not None


def normalize_path(raw: str) -> str | None:
    """A safe repository-relative label for a path printed in a log, or None when it is not one.

    Backslashes become slashes. A recognised CI workspace prefix (``/home/runner/work/<repo>/<repo>/`` or
    ``D:\\a\\<repo>\\<repo>\\``) is removed. Anything still absolute or with a drive letter, a ``..`` or ``.``
    segment, an empty segment or more than MAX_FIELD characters is rejected. Never open the result.
    """
    if _CONTROL.search(raw):
        return None  # Cleaning would turn it into a different, valid-looking path.
    path = raw[: MAX_FIELD + 1].replace("\\", "/")
    match = _WORKSPACE.match(path)
    if match:
        path = match.group(2)
    if path == "" or _is_absolute(path) or len(path) > MAX_FIELD:
        return None
    if any(segment in ("", ".", "..") for segment in path.split("/")):
        return None
    return path


# detekt 1.x console line: /abs/File.kt:12:5: message [RuleId]. The rule is the last bracket pair, so messages may
# contain brackets themselves. detekt-formatting findings (Wrapping, ArgumentListWrapping) share the format.
_DETEKT = re.compile(
    r"^(.+?\.kts?):([0-9]{1,9}):([0-9]{1,9}): (.*) \[([A-Za-z][A-Za-z0-9]*)\]\s*$"
)


def detekt_findings(
    console_text: object, source: Mapping[str, object] | None
) -> list[LintFinding | ParseError]:
    """One ``lint-finding`` record per detekt console line; each finding is printed once in real logs."""
    src = make_source(source)
    text, cut = _log_text(console_text)
    out: list[LintFinding | ParseError] = []
    for line in _log_lines(text):
        match = _DETEKT.match(line)
        if not match:
            continue
        if len(out) >= MAX_RECORDS:
            out.append(_parse_error(src, "too-many-records"))
            break
        file = normalize_path(match.group(1))
        out.append(
            LintFinding(
                schemaVersion=1,
                kind="lint-finding",
                source=src,
                tool="detekt",
                rule=_clean(match.group(5)),
                file=file,
                fileRejected=file is None,
                line=int(match.group(2)),
                column=int(match.group(3)),
                message=_clean(match.group(4).strip()),
            )
        )
    if cut:
        out.append(_parse_error(src, "input-truncated"))
    return out


_SPOTLESS_HEADER = re.compile(r"The following files had format violations:\s*$")
_SPOTLESS_END = re.compile(r"^\s*Run '.*' to fix (?:all|these) violations\.?\s*$")


@dataclass
class _Block:
    header_indent: int
    task: str | None
    duplicate_candidate: bool
    file_indent: int | None = None
    files: list[str] = field(default_factory=list)


def _indent(line: str) -> int:
    expanded = line.replace("\t", "    ")
    return len(expanded) - len(expanded.lstrip())


def _repo_file(task: str | None, raw: str) -> str | None:
    """Spotless prints paths relative to the failing task's module directory; prefix it with the module path."""
    unified = raw.replace("\\", "/")
    file = normalize_path(raw)
    if file is None or task is None or _is_absolute(unified):
        return file
    module, _ = split_task_path(task)
    return normalize_path(f"{module.replace(':', '/')}/{file}") if module else file


def spotless_violations(
    console_text: object, source: Mapping[str, object] | None
) -> list[FormatViolation | ParseError]:
    """One ``format-violation`` record per file in Spotless "The following files had format violations:" blocks.

    Real Gradle output (runs 49587093877, 49646323740, 48996726123) prints the block twice per failing task: under
    "* What went wrong:" (``> The following ...``, files indented, closed by ``  Run './gradlew spotlessApply' to fix
    all violations.``) and again in the stack trace after ``Caused by: org.gradle.api.GradleException:``. Records are
    de-duplicated as described below. File lines are the first file line's indentation; deeper lines are the diff, whose
    spaces are printed as middle dots. Paths are module-relative, so ``file`` is rebuilt from the failing task.

    The task of a "What went wrong" block is the nearest preceding ``Execution failed for task '<path>'`` line
    (consumed by the block that uses it), falling back to the last ``> Task <path> FAILED`` line only when there is
    none, and is kept only when its name contains "spotless"; otherwise ``task`` is None and the path is as printed.
    A block introduced by a ``Caused by:`` line is a duplicate candidate: each file whose printed path was already
    recorded from an earlier block is skipped, any other file is recorded with ``task`` None, and it never uses the
    fallback. Both
    task lines can be forged by test output.
    """
    src = make_source(source)
    text, cut = _log_text(console_text)
    out: list[FormatViolation | ParseError] = []
    seen: set[tuple[str | None, str]] = set()
    recorded: set[str] = set()
    executed: str | None = None
    failed_task: str | None = None
    block: _Block | None = None
    full = False

    def flush(done: _Block) -> None:
        nonlocal full
        for raw in done.files:
            if done.duplicate_candidate and raw in recorded:
                continue  # The stack-trace copy of a file that was already recorded.
            recorded.add(raw)
            file = _repo_file(done.task, raw)
            key = (done.task, file if file is not None else raw)
            if key in seen:
                continue
            if len(out) >= MAX_RECORDS:
                out.append(_parse_error(src, "too-many-records"))
                full = True
                return
            seen.add(key)
            out.append(
                FormatViolation(
                    schemaVersion=1,
                    kind="format-violation",
                    source=src,
                    tool="spotless",
                    task=_clean_opt(done.task),
                    file=file,
                    fileRejected=file is None,
                )
            )

    for line in _log_lines(text):
        if full:
            break
        if block is not None:
            if _SPOTLESS_END.match(line):
                flush(block)
                block = None
                continue
            if line.strip() == "":
                continue
            indent = _indent(line)
            if indent <= block.header_indent or (
                block.file_indent is not None and indent < block.file_indent
            ):
                flush(block)  # The block ended without its closing line.
                block = None
            else:
                if block.file_indent is None:
                    block.file_indent = indent
                raw = line.strip()
                if indent == block.file_indent and not raw.startswith("@@"):
                    block.files.append(raw)
                continue
        found = _EXECUTION_FAILED.search(line)
        if found:
            executed = found.group(1)
        else:
            failed = _TASK_FAILED.match(line)
            if failed:
                failed_task = failed.group(1)
        if _SPOTLESS_HEADER.search(line):
            candidate = line.lstrip().startswith("Caused by:")
            chosen = executed if executed is not None else failed_task
            executed = None
            task = (
                chosen
                if not candidate and chosen is not None and "spotless" in chosen.lower()
                else None
            )
            block = _Block(
                header_indent=_indent(line), task=task, duplicate_candidate=candidate
            )
    if block is not None and not full:
        flush(block)
    if cut:
        out.append(_parse_error(src, "input-truncated"))
    return out


_ENTITY = re.compile(r"&(#x[0-9a-fA-F]{1,8}|#[0-9]{1,9}|lt|gt|amp|quot|apos);")
_NAMED_ENTITIES = {"lt": "<", "gt": ">", "amp": "&", "quot": '"', "apos": "'"}
_NAME = re.compile(r"[A-Za-z_][\w.:-]*")
_STOP = re.compile(r"[>\"']")


def _decode_entity(match: re.Match[str]) -> str:
    body = match.group(1)
    if not body.startswith("#"):
        return _NAMED_ENTITIES[body]
    code = int(body.removeprefix("#x"), 16) if body.startswith("#x") else int(body[1:])
    # Characters XML 1.0 does not allow (NUL, most controls, surrogates, out of range) are dropped.
    allowed = (
        code in (9, 10, 13)
        or 0x20 <= code <= 0x7E
        or 0xA0 <= code <= 0x10FFFF
        and not 0xD800 <= code <= 0xDFFF
    )
    return chr(code) if allowed else ""


def _decode(text: str) -> str:
    return _ENTITY.sub(_decode_entity, text)


def _skip_space(text: str, pos: int) -> int:
    while pos < len(text) and text[pos].isspace():
        pos += 1
    return pos


def _attributes(body: str, pos: int) -> dict[str, str]:
    """Single-pass attribute scanner: every step consumes input, so the cost is linear in the tag length."""
    attributes: dict[str, str] = {}
    while pos < len(body):
        pos = _skip_space(body, pos)
        name = _NAME.match(body, pos)
        if name is None:
            pos += 1
            continue
        pos = _skip_space(body, name.end())
        if pos >= len(body) or body[pos] != "=":
            continue
        pos = _skip_space(body, pos + 1)
        if pos >= len(body) or body[pos] not in "\"'":
            continue
        close = body.find(body[pos], pos + 1)
        if close == -1:
            break
        attributes[name.group()] = _decode(body[pos + 1 : close])
        pos = close + 1
    return attributes


@dataclass(frozen=True)
class _Token:
    kind: Literal["open", "close", "text"]
    name: str = ""
    attributes: Mapping[str, str] | None = None
    self_closing: bool = False
    text: str = ""


@dataclass
class _Scan:
    complete: bool = True
    oversized_tags: int = 0


def _find_tag_end(xml: str, start: int) -> int:
    pos = start
    while True:
        stop = _STOP.search(xml, pos)
        if stop is None:
            return -1
        if stop.group() == ">":
            return stop.start()
        close = xml.find(stop.group(), stop.end())
        if close == -1:
            return -1
        pos = close + 1


def _tokenize(xml: str, scan: _Scan) -> Iterator[_Token]:
    """Tolerant tokenizer. Sets ``scan.complete`` False when the input ends inside a construct and counts tags
    longer than MAX_TAG, which are skipped without being parsed."""
    pos = 0
    while pos < len(xml):
        lt = xml.find("<", pos)
        if lt == -1:
            yield _Token("text", text=_decode(xml[pos:]))
            return
        if lt > pos:
            yield _Token("text", text=_decode(xml[pos:lt]))
        special = next(
            (p for p in ("<![CDATA[", "<!--", "<?", "<!") if xml.startswith(p, lt)),
            None,
        )
        if special is not None:
            closer = {"<![CDATA[": "]]>", "<!--": "-->", "<?": "?>", "<!": ">"}[special]
            end = xml.find(closer, lt + len(special))
            if end == -1:
                scan.complete = False
                return
            if special == "<![CDATA[":
                yield _Token("text", text=xml[lt + len(special) : end])
            pos = end + len(closer)
            continue
        end = _find_tag_end(xml, lt + 1)
        if end == -1:
            scan.complete = False
            return
        pos = end + 1
        if end - lt > MAX_TAG:
            scan.oversized_tags += 1
            continue
        inner = xml[lt + 1 : end]
        closing = inner.startswith("/")
        self_closing = inner.endswith("/")
        body = inner[1 if closing else 0 : len(inner) - (1 if self_closing else 0)]
        name = _NAME.match(body, len(body) - len(body.lstrip()))
        if name is None:
            continue
        yield _Token(
            "close" if closing else "open",
            name=name.group(),
            attributes={} if closing else _attributes(body, name.end()),
            self_closing=self_closing,
        )


@dataclass
class _Failure:
    outcome: Literal["failure", "error"]
    type: str | None
    message: str | None
    text: str = ""


@dataclass
class _Case:
    suite: str
    class_name: str
    name: str
    failure: _Failure | None = None
    emitted: bool = False


def junit_failures(
    xml_text: object, source: Mapping[str, object] | None
) -> list[TestCaseFailure | ParseError]:
    """One ``test-failure`` record per ``<testcase>`` with a ``<failure>`` or ``<error>`` child; never raises.

    Malformed input yields the records parsed so far plus ``parse-error`` records: ``truncated-xml``,
    ``unclosed-elements``, ``no-xml-elements``, ``not-a-string``, ``input-too-large`` (above MAX_XML),
    ``tag-too-long`` (a tag above MAX_TAG was skipped) and ``too-many-records``.
    """
    src = make_source(source)
    if not isinstance(xml_text, str):
        return [_parse_error(src, "not-a-string")]
    if xml_text.strip() == "":
        return []
    if len(xml_text) > MAX_XML:
        return [_parse_error(src, "input-too-large")]
    scan = _Scan()
    out: list[TestCaseFailure | ParseError] = []
    suites: list[str] = []
    case: _Case | None = None
    failure: _Failure | None = None
    saw_element = False
    full = False

    def finish() -> None:
        nonlocal full
        if case is None or case.failure is None or case.emitted or full:
            return
        found = case.failure
        if len(out) >= MAX_RECORDS:
            out.append(_parse_error(src, "too-many-records"))
            full = True
            return
        raw = found.message if found.message is not None else found.text
        out.append(
            TestCaseFailure(
                schemaVersion=1,
                kind="test-failure",
                source=src,
                suite=_clean(case.suite),
                className=_clean(case.class_name),
                name=_clean(case.name),
                outcome=found.outcome,
                type=_clean_opt(found.type),
                message=_clean(
                    " ".join(raw.split()), MAX_MESSAGE, ellipsis=False
                ).strip(),
            )
        )
        case.emitted = True

    for token in _tokenize(xml_text, scan):
        attributes = token.attributes or {}
        if token.kind == "open":
            saw_element = True
            if token.name == "testsuite":
                if not token.self_closing:
                    suites.append(attributes.get("name", ""))
            elif token.name == "testcase":
                finish()
                case = (
                    None
                    if token.self_closing
                    else _Case(
                        suites[-1] if suites else "",
                        attributes.get("classname", ""),
                        attributes.get("name", ""),
                    )
                )
            elif (
                case is not None
                and failure is None
                and token.name in ("failure", "error")
            ):
                failure = _Failure(
                    "failure" if token.name == "failure" else "error",
                    attributes.get("type"),
                    attributes.get("message"),
                )
                if case.failure is None:
                    case.failure = failure
                if token.self_closing:
                    failure = None
        elif token.kind == "close":
            if token.name == "testsuite" and suites:
                del suites[-1]
            elif token.name == "testcase":
                finish()
                case = None
                failure = None
            elif failure is not None and token.name == failure.outcome:
                failure = None
        elif failure is not None and len(failure.text) < 4 * MAX_FIELD:
            failure.text += token.text
    finish()
    if scan.oversized_tags:
        out.append(_parse_error(src, "tag-too-long"))
    if not scan.complete:
        out.append(_parse_error(src, "truncated-xml"))
    elif not saw_element and not scan.oversized_tags:
        out.append(_parse_error(src, "no-xml-elements"))
    elif case is not None or suites:
        out.append(_parse_error(src, "unclosed-elements"))
    return out


def _is_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


_PASSING = ("success", "skipped")


def flaky_tests(records: object) -> list[FlakyTest]:
    """Tests that failed in one attempt and whose job passed in a later attempt of the same run and headSha.

    Inputs are ``test-failure`` and ``step`` records from several attempts. A job "passed" in an attempt only when
    step records for it exist there, every conclusion is ``success`` or ``skipped`` and at least one is ``success``;
    a missing conclusion, ``startup_failure``, ``action_required``, ``cancelled``, ``timed_out`` or ``neutral``
    means unknown and never yields a record. A test record is matched to a job by ``source.job == step.job``, so
    callers must set ``source.job`` to the GitHub job name and must make matrix legs distinct through it (legs
    sharing a name are merged). ``runId`` is normalised with ``str()``. A test that fails in attempts 1 and 3 and
    whose job passes in 2 is reported with ``failedAttempts`` [1, 3] and ``passedAttempt`` 2. Other limits: attempts
    without step records are unknown; a pass because the test did not run still counts; flakiness, infrastructure
    retries and a fix pushed to the same head are not told apart.
    """
    items = _arr(records)
    if items is None:
        return []
    # (run, head, job) -> attempt -> (every step passing, some step succeeded)
    job_attempts: dict[
        tuple[str | None, object, str], dict[int, tuple[bool, bool]]
    ] = {}
    failures: dict[tuple[str | None, object, str, str, str], set[int]] = {}
    for item in items:
        rec = _obj(item)
        src = _obj(rec.get("source")) if rec is not None else None
        if rec is None or src is None:
            continue
        attempt = src.get("runAttempt")
        if not isinstance(attempt, int) or isinstance(attempt, bool):
            continue
        run = src.get("runId")
        group = (None if run is None else str(run), src.get("headSha"))
        job = rec.get("job")
        if rec.get("kind") == "step" and isinstance(job, str):
            attempts = job_attempts.setdefault((*group, job), {})
            clean, success = attempts.get(attempt, (True, False))
            conclusion = rec.get("conclusion")
            attempts[attempt] = (
                clean and conclusion in _PASSING,
                success or conclusion == "success",
            )
        elif rec.get("kind") == "test-failure" and isinstance(src.get("job"), str):
            key = (
                *group,
                cast("str", src["job"]),
                str(rec.get("className")),
                str(rec.get("name")),
            )
            failures.setdefault(key, set()).add(attempt)
    out: list[FlakyTest] = []
    for (run, head, job, class_name, name), attempt_set in failures.items():
        failed = sorted(attempt_set)
        passes = sorted(
            attempt
            for attempt, (clean, success) in job_attempts.get(
                (run, head, job), {}
            ).items()
            if clean and success and attempt > failed[0] and attempt not in attempt_set
        )
        if passes:
            out.append(
                FlakyTest(
                    schemaVersion=1,
                    kind="flaky-test",
                    runId=_clean_opt(run),
                    headSha=_clean_opt(head),
                    job=_clean(job),
                    className=_clean(class_name),
                    name=_clean(name),
                    failedAttempts=failed,
                    passedAttempt=passes[0],
                )
            )
        if len(out) >= MAX_RECORDS:
            break
    return out


def _is_finite_number(value: float) -> bool:
    """Finite and representable as a float: ``math.isfinite`` raises ``OverflowError`` on an int beyond float range."""
    if isinstance(value, int):
        return abs(value) <= sys.float_info.max
    return math.isfinite(value)


def _type_matches(value: object, spec: str, limit: int = MAX_FIELD) -> bool:
    nullable = spec.endswith("?")
    base = spec[:-1] if nullable else spec
    if value is None:
        return nullable
    if base == "integer[]":
        items = _arr(value)
        return items is not None and all(_is_int(item) for item in items)
    if base == "string[]":
        items = _arr(value)
        return (
            items is not None
            and len(items) <= MAX_LABELS
            and all(isinstance(i, str) and len(i) <= limit for i in items)
        )
    for kind in base.split("|"):
        if kind == "integer" and _is_int(value):
            return True
        if (
            kind == "number"
            and isinstance(value, int | float)
            and not isinstance(value, bool)
            and _is_finite_number(value)
        ):
            return True
        if kind == "boolean" and isinstance(value, bool):
            return True
        if kind == "string" and isinstance(value, str) and len(value) <= limit:
            return True
    return False


def validate_fact(record: object) -> list[str]:
    """Hand-written mirror of ci-facts.schema.json. Returns the list of problems; empty means valid. Never raises."""
    rec = _obj(record)
    if rec is None:
        return ["record must be an object"]
    errors: list[str] = []
    if rec.get("schemaVersion") != SCHEMA_VERSION or isinstance(
        rec.get("schemaVersion"), bool
    ):
        errors.append("schemaVersion must be 1")
    kind = rec.get("kind")
    fields = FIELD_TYPES.get(kind) if isinstance(kind, str) else None
    if fields is None:
        # Never repr an arbitrary value: a huge int raises ValueError and a long string bloats the message.
        shown = repr(kind[:64]) if isinstance(kind, str) else type(kind).__name__
        errors.append(f"unknown kind: {shown}")
    src = _obj(rec.get("source"))
    if kind in NO_SOURCE_KINDS:
        if "source" in rec:
            errors.append("source is not allowed")
    elif src is None:
        errors.append("source must be an object")
    else:
        for key in SOURCE_KEYS:
            if key not in src:
                errors.append(f"source.{key} is required")
            elif not _type_matches(src[key], SOURCE_TYPES[key]):
                errors.append(f"source.{key} has the wrong type")
        errors.extend(
            f"source.{key} is not allowed" for key in src if key not in SOURCE_KEYS
        )
    if fields is not None:
        for key, spec in fields.items():
            allowed = ENUMS.get(f"{kind}.{key}")
            limit = MAX_LENGTHS.get(f"{kind}.{key}", MAX_FIELD)
            if key not in rec:
                errors.append(f"{key} is required")
            elif not _type_matches(rec[key], spec, limit):
                errors.append(f"{key} has the wrong type")
            elif allowed is not None and rec[key] not in allowed:
                errors.append(f"{key} is not an allowed value")
        envelope = ("schemaVersion", "kind", "source")
        errors.extend(
            f"{key} is not allowed"
            for key in rec
            if key not in envelope and key not in fields
        )
    return errors
