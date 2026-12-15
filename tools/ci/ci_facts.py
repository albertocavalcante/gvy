# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Pure CI fact parsers: strings and JSON values in, plain records out.

No network, process or file-system access happens here. Callers collect the evidence (GitHub jobs JSON, Gradle
``console.log``, JUnit XML) and pass the run identity as ``source``; the parsers never invent ``source`` values.
Record shapes are described by ``ci-facts.schema.json`` and checked by :func:`validate_fact`.

Log formats were checked against real failed lint runs (Gradle console logs of GitHub Actions runs 49587093877,
49646323740 and 48996726123, excerpted under ``tools/ci/fixtures/ci-facts``).
"""

import math
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from datetime import datetime
from typing import Literal, TypedDict, cast

SCHEMA_VERSION = 1
MAX_LINE = 8192
MAX_XML = 8 * 1024 * 1024
MAX_MESSAGE = 300
SOURCE_KEYS = ("runId", "runAttempt", "workflow", "job", "headSha", "event")


class Source(TypedDict):
    runId: str | int | None
    runAttempt: int | None
    workflow: str | None
    job: str | None
    headSha: str | None
    event: str | None


class StepFact(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["step"]
    source: Source
    job: str
    step: str
    number: int | None
    conclusion: str | None
    durationSeconds: float | None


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
    file: str
    line: int
    column: int
    message: str


class FormatViolation(TypedDict):
    schemaVersion: Literal[1]
    kind: Literal["format-violation"]
    source: Source
    tool: Literal["spotless"]
    task: str | None
    file: str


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
    runId: str | int | None
    headSha: str | None
    className: str
    name: str
    failedAttempts: list[int]
    passedAttempt: int


Fact = (
    StepFact
    | GradleTaskFailure
    | LintFinding
    | FormatViolation
    | TestCaseFailure
    | ParseError
)

# Payload field types per kind; `?` marks a nullable field. Mirrored by ci-facts.schema.json.
FIELD_TYPES: Mapping[str, Mapping[str, str]] = {
    "step": {
        "job": "string",
        "step": "string",
        "number": "integer?",
        "conclusion": "string?",
        "durationSeconds": "number?",
    },
    "gradle-task-failure": {"taskPath": "string", "module": "string", "task": "string"},
    "lint-finding": {
        "tool": "string",
        "rule": "string",
        "file": "string",
        "line": "integer",
        "column": "integer",
        "message": "string",
    },
    "format-violation": {"tool": "string", "task": "string?", "file": "string"},
    "test-failure": {
        "suite": "string",
        "className": "string",
        "name": "string",
        "outcome": "string",
        "type": "string?",
        "message": "string",
    },
    "parse-error": {"reason": "string"},
}
ENUMS: Mapping[str, Sequence[str]] = {
    "lint-finding.tool": ("detekt",),
    "format-violation.tool": ("spotless",),
    "test-failure.outcome": ("failure", "error"),
}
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


def _str(value: object) -> str | None:
    return value if isinstance(value, str) else None


def make_source(source: Mapping[str, object] | None) -> Source:
    """Copy the six known identity fields; anything missing or mistyped becomes None."""
    data: Mapping[str, object] = source if source is not None else {}
    run_id = data.get("runId")
    return Source(
        runId=run_id if isinstance(run_id, str) else _int(run_id),
        runAttempt=_int(data.get("runAttempt")),
        workflow=_str(data.get("workflow")),
        job=_str(data.get("job")),
        headSha=_str(data.get("headSha")),
        event=_str(data.get("event")),
    )


_ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")
_TIMESTAMP = re.compile(
    r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]+)?Z "
)
_LINE_END = re.compile(r"\r\n|\r|\n")


def log_lines(text: object) -> list[str]:
    """Strip ANSI escapes and a GitHub per-line timestamp, split on any line ending and bound each line."""
    if not isinstance(text, str) or text == "":
        return []
    return [
        _TIMESTAMP.sub("", line[:MAX_LINE])
        for line in _LINE_END.split(_ANSI.sub("", text))
    ]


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


def step_facts(
    jobs_json: object, source: Mapping[str, object] | None
) -> list[StepFact]:
    """One ``step`` record per step of every job in a "list jobs for a workflow run" response."""
    src = make_source(source)
    root = _obj(jobs_json)
    jobs = _arr(root.get("jobs")) if root is not None else None
    out: list[StepFact] = []
    for raw_job in jobs or []:
        job = _obj(raw_job)
        job_name = _str(job.get("name")) if job is not None else None
        steps = _arr(job.get("steps")) if job is not None else None
        if job_name is None or steps is None:
            continue
        for raw_step in steps:
            step = _obj(raw_step)
            step_name = _str(step.get("name")) if step is not None else None
            if step is None or step_name is None:
                continue
            out.append(
                StepFact(
                    schemaVersion=1,
                    kind="step",
                    source=src,
                    job=job_name,
                    step=step_name,
                    number=_int(step.get("number")),
                    conclusion=_str(step.get("conclusion")),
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


_TASK_FAILED = re.compile(r"^> Task (:\S*) FAILED\s*$")
_EXECUTION_FAILED = re.compile(r"Execution failed for task '(:[^']*)'")


def gradle_task_failures(
    console_text: object, source: Mapping[str, object] | None
) -> list[GradleTaskFailure]:
    """One ``gradle-task-failure`` record per ``> Task <path> FAILED`` line."""
    src = make_source(source)
    out: list[GradleTaskFailure] = []
    for line in log_lines(console_text):
        match = _TASK_FAILED.match(line)
        if match:
            module, task = split_task_path(match.group(1))
            out.append(
                GradleTaskFailure(
                    schemaVersion=1,
                    kind="gradle-task-failure",
                    source=src,
                    taskPath=match.group(1),
                    module=module,
                    task=task,
                )
            )
    return out


_WORKSPACE = re.compile(
    r"^(?:[A-Za-z]:)?[/\\](?:.*?[/\\])?(?:work|a)[/\\]([^/\\]+)[/\\]\1[/\\](.+)$"
)


def repo_relative(path: str) -> str:
    """Make a CI workspace path repository-relative: /home/runner/work/<repo>/<repo>/x -> x. Others stay as printed."""
    match = _WORKSPACE.match(path)
    return match.group(2).replace("\\", "/") if match else path


# detekt 1.x console line: /abs/File.kt:12:5: message [RuleId]. The rule is the last bracket pair, so messages may
# contain brackets themselves. detekt-formatting findings (Wrapping, ArgumentListWrapping) share the format.
_DETEKT = re.compile(
    r"^(.+?\.kts?):([0-9]{1,9}):([0-9]{1,9}): (.*) \[([A-Za-z][A-Za-z0-9]*)\]\s*$"
)


def detekt_findings(
    console_text: object, source: Mapping[str, object] | None
) -> list[LintFinding]:
    """One ``lint-finding`` record per detekt console line; each finding is printed once in real logs."""
    src = make_source(source)
    out: list[LintFinding] = []
    for line in log_lines(console_text):
        match = _DETEKT.match(line)
        if match:
            out.append(
                LintFinding(
                    schemaVersion=1,
                    kind="lint-finding",
                    source=src,
                    tool="detekt",
                    rule=match.group(5),
                    file=repo_relative(match.group(1)),
                    line=int(match.group(2)),
                    column=int(match.group(3)),
                    message=match.group(4).strip(),
                )
            )
    return out


_SPOTLESS_HEADER = re.compile(r"The following files had format violations:\s*$")
_SPOTLESS_END = re.compile(r"^\s*Run '.*' to fix (?:all|these) violations\.?\s*$")


@dataclass
class _Block:
    header_indent: int
    task: str | None
    file_indent: int | None = None


def _indent(line: str) -> int:
    expanded = line.replace("\t", "    ")
    return len(expanded) - len(expanded.lstrip())


def _module_relative_to_repo(task: str | None, file: str) -> str:
    """Spotless prints paths relative to the failing task's module directory; prefix it with the module path."""
    if task is None:
        return file
    module, _ = split_task_path(task)
    return f"{module.replace(':', '/')}/{file}" if module else file


def spotless_violations(
    console_text: object, source: Mapping[str, object] | None
) -> list[FormatViolation]:
    """One ``format-violation`` record per file in Spotless "The following files had format violations:" blocks.

    Real Gradle output (runs 49587093877, 49646323740, 48996726123) prints the block twice per failing task: under
    "* What went wrong:" (``> The following ...``, files indented, closed by ``  Run './gradlew spotlessApply' to fix
    all violations.``) and again in the stack trace after ``Caused by: org.gradle.api.GradleException:``. Records are
    de-duplicated by (task, file). File lines are the first file line's indentation; deeper lines are the diff, whose
    spaces are printed as middle dots. Paths are module-relative, so ``file`` is rebuilt from the failing task named by
    the nearest preceding ``Execution failed for task ':module:spotlessXCheck'`` (or ``> Task ... FAILED``) line; the
    task is associated only when its name contains "spotless", otherwise ``task`` is None and the path is as printed.
    """
    src = make_source(source)
    out: list[FormatViolation] = []
    seen: set[tuple[str | None, str]] = set()
    last_task: str | None = None
    block: _Block | None = None
    for line in log_lines(console_text):
        if block is not None:
            if _SPOTLESS_END.match(line):
                block = None
                continue
            if line.strip() == "":
                continue
            indent = _indent(line)
            if indent <= block.header_indent or (
                block.file_indent is not None and indent < block.file_indent
            ):
                block = None  # The block ended without its closing line.
            else:
                if block.file_indent is None:
                    block.file_indent = indent
                if indent == block.file_indent and not line.strip().startswith("@@"):
                    file = _module_relative_to_repo(block.task, line.strip())
                    if (block.task, file) not in seen:
                        seen.add((block.task, file))
                        out.append(
                            FormatViolation(
                                schemaVersion=1,
                                kind="format-violation",
                                source=src,
                                tool="spotless",
                                task=block.task,
                                file=file,
                            )
                        )
                continue
        failed = _TASK_FAILED.match(line) or _EXECUTION_FAILED.search(line)
        if failed:
            last_task = failed.group(1)
        if _SPOTLESS_HEADER.search(line):
            task = (
                last_task
                if last_task is not None and "spotless" in last_task.lower()
                else None
            )
            block = _Block(header_indent=_indent(line), task=task)
    return out


_ENTITY = re.compile(r"&(#x[0-9a-fA-F]{1,8}|#[0-9]{1,9}|lt|gt|amp|quot|apos);")
_NAMED_ENTITIES = {"lt": "<", "gt": ">", "amp": "&", "quot": '"', "apos": "'"}
_ATTRIBUTE = re.compile(r"""([A-Za-z_][\w.:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
_TAG = re.compile(r"^/?\s*([A-Za-z_][\w.:-]*)(.*?)(/?)\Z", re.DOTALL)


def _decode_entity(match: re.Match[str]) -> str:
    body = match.group(1)
    if not body.startswith("#"):
        return _NAMED_ENTITIES[body]
    code = int(body.removeprefix("#x"), 16) if body.startswith("#x") else int(body[1:])
    return (
        chr(code)
        if code <= 0x10FFFF and not 0xD800 <= code <= 0xDFFF
        else match.group(0)
    )


def _decode(text: str) -> str:
    return _ENTITY.sub(_decode_entity, text)


@dataclass(frozen=True)
class _Token:
    kind: Literal["open", "close", "text"]
    name: str = ""
    attributes: Mapping[str, str] | None = None
    self_closing: bool = False
    text: str = ""


def _find_tag_end(xml: str, start: int) -> int:
    quote = ""
    for index in range(start, len(xml)):
        char = xml[index]
        if quote:
            if char == quote:
                quote = ""
        elif char in "\"'":
            quote = char
        elif char == ">":
            return index
    return -1


def _tokenize(xml: str) -> tuple[list[_Token], bool]:
    """Tolerant tokenizer. Returns the tokens and False when the input ended inside a construct."""
    tokens: list[_Token] = []
    pos = 0
    while pos < len(xml):
        lt = xml.find("<", pos)
        if lt == -1:
            tokens.append(_Token("text", text=_decode(xml[pos:])))
            return tokens, True
        if lt > pos:
            tokens.append(_Token("text", text=_decode(xml[pos:lt])))
        special = next(
            (p for p in ("<![CDATA[", "<!--", "<?", "<!") if xml.startswith(p, lt)),
            None,
        )
        if special is not None:
            closer = {"<![CDATA[": "]]>", "<!--": "-->", "<?": "?>", "<!": ">"}[special]
            end = xml.find(closer, lt + len(special))
            if end == -1:
                return tokens, False
            if special == "<![CDATA[":
                tokens.append(_Token("text", text=xml[lt + len(special) : end]))
            pos = end + len(closer)
            continue
        end = _find_tag_end(xml, lt + 1)
        if end == -1:
            return tokens, False
        pos = end + 1
        inner = xml[lt + 1 : end]
        match = _TAG.match(inner)
        if match:
            attributes = {
                m.group(1): _decode(
                    m.group(2) if m.group(2) is not None else m.group(3)
                )
                for m in _ATTRIBUTE.finditer(match.group(2))
            }
            closing = inner.startswith("/")
            tokens.append(
                _Token(
                    "close" if closing else "open",
                    name=match.group(1),
                    attributes={} if closing else attributes,
                    self_closing=match.group(3) == "/",
                )
            )
    return tokens, True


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


def _one_line(text: str) -> str:
    return " ".join(text.split())[:MAX_MESSAGE]


def junit_failures(
    xml_text: object, source: Mapping[str, object] | None
) -> list[TestCaseFailure | ParseError]:
    """One ``test-failure`` record per ``<testcase>`` with a ``<failure>`` or ``<error>`` child; never raises.

    Malformed input yields the records parsed so far plus one ``parse-error`` record.
    """
    src = make_source(source)

    def parse_error(reason: str) -> ParseError:
        return ParseError(
            schemaVersion=1, kind="parse-error", source=src, reason=reason
        )

    if not isinstance(xml_text, str):
        return [parse_error("not-a-string")]
    if xml_text.strip() == "":
        return []
    if len(xml_text) > MAX_XML:
        return [parse_error("input-too-large")]
    tokens, complete = _tokenize(xml_text)
    out: list[TestCaseFailure | ParseError] = []
    suites: list[str] = []
    case: _Case | None = None
    failure: _Failure | None = None
    saw_element = False

    def finish() -> None:
        if case is not None and case.failure is not None and not case.emitted:
            found = case.failure
            out.append(
                TestCaseFailure(
                    schemaVersion=1,
                    kind="test-failure",
                    source=src,
                    suite=case.suite,
                    className=case.class_name,
                    name=case.name,
                    outcome=found.outcome,
                    type=found.type,
                    message=_one_line(
                        found.message if found.message is not None else found.text
                    ),
                )
            )
            case.emitted = True

    for token in tokens:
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
                suites.pop()
            elif token.name == "testcase":
                finish()
                case = None
                failure = None
            elif failure is not None and token.name == failure.outcome:
                failure = None
        elif failure is not None:
            failure.text += token.text
    finish()
    if not complete:
        out.append(parse_error("truncated-xml"))
    elif not saw_element:
        out.append(parse_error("no-xml-elements"))
    elif case is not None or suites:
        out.append(parse_error("unclosed-elements"))
    return out


def _is_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def flaky_tests(records: object) -> list[FlakyTest]:
    """Tests that failed in one attempt and whose job passed in a later attempt of the same run and headSha.

    Inputs are ``test-failure`` and ``step`` records from several attempts. A job "passed" in an attempt when step
    records for it exist there and none has conclusion failure/cancelled/timed_out. A test record is matched to a job by
    ``source.job == step.job``, so callers must set ``source.job`` to the GitHub job name. Limits: attempts without step
    records are unknown (never passed); matrix jobs sharing a name are merged; a pass because the job was skipped or the
    test did not run still counts; no distinction is drawn between flakiness, infrastructure retries and a fix pushed
    to the same head.
    """
    items = _arr(records)
    if items is None:
        return []
    bad = {"failure", "cancelled", "timed_out"}
    job_attempts: dict[tuple[object, object, str], dict[int, bool]] = {}
    failures: dict[
        tuple[object, object, str, str, str],
        tuple[set[int], str | int | None, str | None],
    ] = {}
    for item in items:
        rec = _obj(item)
        src = _obj(rec.get("source")) if rec is not None else None
        if rec is None or src is None:
            continue
        attempt = src.get("runAttempt")
        if not _is_int(attempt):
            continue
        attempt_no = cast("int", attempt)
        group = (src.get("runId"), src.get("headSha"))
        if rec.get("kind") == "step" and isinstance(rec.get("job"), str):
            attempts = job_attempts.setdefault((*group, cast("str", rec["job"])), {})
            attempts[attempt_no] = (
                attempts.get(attempt_no, True) and rec.get("conclusion") not in bad
            )
        elif rec.get("kind") == "test-failure" and isinstance(src.get("job"), str):
            key = (
                *group,
                cast("str", src["job"]),
                str(rec.get("className")),
                str(rec.get("name")),
            )
            run_id = src.get("runId")
            head = src.get("headSha")
            entry = failures.setdefault(
                key,
                (
                    set(),
                    run_id if isinstance(run_id, str | int) else None,
                    head if isinstance(head, str) else None,
                ),
            )
            entry[0].add(attempt_no)
    out: list[FlakyTest] = []
    for (run_key, head_key, job, class_name, name), (
        attempt_set,
        run_id,
        head,
    ) in failures.items():
        failed = sorted(attempt_set)
        passes = sorted(
            attempt
            for attempt, ok in job_attempts.get((run_key, head_key, job), {}).items()
            if ok and attempt > failed[0] and attempt not in attempt_set
        )
        if passes:
            out.append(
                FlakyTest(
                    runId=run_id,
                    headSha=head,
                    className=class_name,
                    name=name,
                    failedAttempts=failed,
                    passedAttempt=passes[0],
                )
            )
    return out


def _type_matches(value: object, spec: str) -> bool:
    nullable = spec.endswith("?")
    if value is None:
        return nullable
    for kind in (spec[:-1] if nullable else spec).split("|"):
        if kind == "integer" and _is_int(value):
            return True
        if (
            kind == "number"
            and isinstance(value, int | float)
            and not isinstance(value, bool)
            and math.isfinite(value)
        ):
            return True
        if kind == "string" and isinstance(value, str):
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
        errors.append(f"unknown kind: {kind!r}")
    src = _obj(rec.get("source"))
    if src is None:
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
            if key not in rec:
                errors.append(f"{key} is required")
            elif not _type_matches(rec[key], spec):
                errors.append(f"{key} has the wrong type")
            elif allowed is not None and rec[key] not in allowed:
                errors.append(f"{key} is not an allowed value")
        errors.extend(
            f"{key} is not allowed"
            for key in rec
            if key not in ("schemaVersion", "kind", "source") and key not in fields
        )
    return errors
