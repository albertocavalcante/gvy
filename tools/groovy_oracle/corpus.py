# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""The groovy-syntax corpus: case.toml schema validation and oracle.json rendering. No network, no JVM."""

from __future__ import annotations

import json
import re
import tomllib
from collections.abc import Collection, Sequence
from dataclasses import dataclass
from pathlib import Path

from tools.groovy_oracle import jsonish

CASE_SCHEMA = 1
ORACLE_SCHEMA = 2
VERDICTS = ("accept", "reject")
SINCE_SPECIAL = (
    "none",
    "never",
)  # accepted on every line / not accepted on the last line
ID_PATTERN = re.compile(r"^[a-z][a-z0-9]*(-[a-z0-9]+)*$")
FILE_PATTERN = re.compile(r"^[a-z][a-z0-9]*(-[a-z0-9]+)*\.groovy$")
RELEASE_NOTE_HOSTS = (
    "https://groovy-lang.org/",
    "https://groovy.apache.org/",
    "https://docs.groovy-lang.org/",
)


class CorpusError(Exception):
    """A case or suite file breaks the schema."""


def _table(value: object, where: str) -> dict[str, object]:
    try:
        return jsonish.table(value, where)
    except jsonish.ShapeError as error:
        raise CorpusError(str(error)) from error


def _array(value: object, where: str) -> list[object]:
    try:
        return jsonish.array(value, where)
    except jsonish.ShapeError as error:
        raise CorpusError(str(error)) from error


@dataclass(frozen=True)
class Observation:
    accepted: bool
    line: int | None = None
    column: int | None = None
    message: str | None = None
    phase: str | None = (
        None  # the compiler phase that failed; only compile verdicts carry it
    )

    def to_json(self) -> dict[str, object]:
        if self.accepted:
            return {"accepted": True}
        body: dict[str, object] = {
            "accepted": False,
            "line": self.line,
            "column": self.column,
            "message": self.message,
        }
        if self.phase is not None:
            body["phase"] = self.phase
        return body

    @staticmethod
    def from_json(value: object) -> Observation:
        fields = _table(value, "observation")
        accepted = fields.get("accepted")
        if not isinstance(accepted, bool):
            raise CorpusError("observation needs a boolean 'accepted'")
        if accepted:
            return Observation(True)
        line, column, message = (
            fields.get("line"),
            fields.get("column"),
            fields.get("message"),
        )
        if (
            not isinstance(line, int)
            or not isinstance(column, int)
            or not isinstance(message, str)
        ):
            raise CorpusError(
                "rejected observation needs integer line and column and a string message"
            )
        phase = fields.get("phase")
        if phase is not None and not isinstance(phase, str):
            raise CorpusError("observation 'phase' must be a string")
        return Observation(False, line, column, message, phase)


@dataclass(frozen=True)
class Verdicts:
    """What one release said about one source: parse-only, and a full compile to CLASS_GENERATION."""

    parse: Observation
    compiles: Observation

    def to_json(self) -> dict[str, object]:
        return {"parse": self.parse.to_json(), "compile": self.compiles.to_json()}

    @staticmethod
    def from_json(value: object) -> Verdicts:
        fields = _table(value, "verdicts")
        return Verdicts(
            Observation.from_json(fields.get("parse")),
            Observation.from_json(fields.get("compile")),
        )


@dataclass(frozen=True)
class SourceFile:
    name: str
    summary: str
    source: str
    notes: str
    since: str  # first line whose compile verdict is accepted from there on; or none / never
    expect: dict[str, str]  # release line -> "accept" | "reject"


@dataclass(frozen=True)
class Case:
    id: str
    directory: Path
    introduced: str
    files: tuple[SourceFile, ...]


@dataclass(frozen=True)
class Suite:
    root: Path
    lines: tuple[str, ...]
    required: tuple[str, ...]
    cases: tuple[Case, ...]


def _string(table: dict[str, object], key: str, where: str) -> str:
    value = table.get(key)
    if not isinstance(value, str) or not value.strip():
        raise CorpusError(f"{where}: {key!r} must be a non-empty string")
    return value


def _string_list(data: dict[str, object], key: str, where: str) -> tuple[str, ...]:
    values = _array(data.get(key), f"{where}: {key!r}")
    items = tuple(item for item in values if isinstance(item, str))
    if not values or len(items) != len(values):
        raise CorpusError(f"{where}: {key!r} must be a non-empty list of strings")
    if len(set(items)) != len(items):
        raise CorpusError(f"{where}: {key!r} has duplicates")
    return items


def _read_toml(path: Path) -> dict[str, object]:
    try:
        return _table(tomllib.loads(path.read_text(encoding="utf-8")), str(path))
    except (OSError, tomllib.TOMLDecodeError) as error:
        raise CorpusError(f"{path}: {error}") from error


def _unknown(table: dict[str, object], allowed: set[str], where: str) -> None:
    extra = sorted(set(table) - allowed)
    if extra:
        raise CorpusError(f"{where}: unknown keys {extra}")


def _load_file(
    directory: Path,
    name: str,
    raw: object,
    lines: tuple[str, ...],
    where: str,
    bootstrap: bool,
) -> SourceFile:
    here = f"{where} [file.{name}]"
    if not FILE_PATTERN.match(name):
        raise CorpusError(f"{here}: file name must be kebab-case ending in .groovy")
    entry = _table(raw, here)
    _unknown(entry, {"summary", "source", "notes", "since", "expect"}, here)
    source = _string(entry, "source", here)
    if not source.startswith(RELEASE_NOTE_HOSTS):
        raise CorpusError(
            f"{here}: source must be an https URL on {RELEASE_NOTE_HOSTS}"
        )
    expect: dict[str, str] = {}
    for line, verdict in _table(entry.get("expect"), f"{here} expect").items():
        if not isinstance(verdict, str) or verdict not in VERDICTS:
            raise CorpusError(f"{here}: expect.{line} must be one of {list(VERDICTS)}")
        expect[line] = verdict
    if set(expect) != set(lines):
        raise CorpusError(
            f"{here}: expect needs exactly the release lines {list(lines)}"
        )
    since = (
        "none" if bootstrap and "since" not in entry else _string(entry, "since", here)
    )
    if since not in (*lines, *SINCE_SPECIAL):
        raise CorpusError(f"{here}: since must be one of {[*lines, *SINCE_SPECIAL]}")
    notes = entry.get("notes", "")
    if not isinstance(notes, str):
        raise CorpusError(f"{here}: notes must be a string")
    if not (directory / name).is_file():
        raise CorpusError(f"{here}: source file is missing")
    return SourceFile(
        name, _string(entry, "summary", here), source, notes, since, expect
    )


def load_case(directory: Path, lines: tuple[str, ...], bootstrap: bool = False) -> Case:
    path = directory / "case.toml"
    where = str(path)
    data = _read_toml(path)
    _unknown(data, {"schema", "id", "introduced", "file"}, where)
    if data.get("schema") != CASE_SCHEMA:
        raise CorpusError(f"{where}: schema must be {CASE_SCHEMA}")
    case_id = _string(data, "id", where)
    if case_id != directory.name or not ID_PATTERN.match(case_id):
        raise CorpusError(
            f"{where}: id {case_id!r} must be a kebab-case name equal to its directory"
        )
    introduced = _string(data, "introduced", where)
    if introduced not in lines:
        raise CorpusError(
            f"{where}: introduced {introduced!r} is not one of {list(lines)}"
        )
    raw_files = _table(data.get("file"), f"{where} [file]")
    if not raw_files:
        raise CorpusError(f'{where}: needs at least one [file."name.groovy"] table')
    files = [
        _load_file(directory, name, entry, lines, where, bootstrap)
        for name, entry in sorted(raw_files.items())
    ]
    on_disk = sorted(p.name for p in directory.glob("*.groovy"))
    if on_disk != [f.name for f in files]:
        raise CorpusError(
            f"{where}: .groovy files on disk {on_disk} differ from the listed files"
        )
    return Case(case_id, directory, introduced, tuple(files))


def load_suite(root: Path, bootstrap: bool = False) -> Suite:
    """Load and validate a suite; bootstrap tolerates a missing `since` (while it is being derived)."""
    data = _read_toml(root / "suite.toml")
    where = str(root / "suite.toml")
    _unknown(data, {"schema", "lines", "required"}, where)
    if data.get("schema") != CASE_SCHEMA:
        raise CorpusError(f"{where}: schema must be {CASE_SCHEMA}")
    lines = _string_list(data, "lines", where)
    required = _string_list(data, "required", where)
    directories = sorted(p for p in root.iterdir() if p.is_dir())
    cases = tuple(load_case(directory, lines, bootstrap) for directory in directories)
    missing = sorted(set(required) - {case.id for case in cases})
    if missing:
        raise CorpusError(f"{where}: required cases are missing: {missing}")
    return Suite(root, lines, required, cases)


Results = dict[str, dict[str, Verdicts]]  # file name -> release line -> observation


def render_oracle(case: Case, results: Results) -> str:
    body = {
        "schema": ORACLE_SCHEMA,
        "id": case.id,
        "results": {
            f.name: {
                line: results[f.name][line].to_json()
                for line in sorted(results[f.name])
            }
            for f in case.files
        },
    }
    return json.dumps(body, indent=2, sort_keys=True, ensure_ascii=False) + "\n"


def parse_oracle(text: str) -> Results:
    try:
        document = jsonish.loads(text)
    except json.JSONDecodeError as error:
        raise CorpusError(f"oracle.json is not valid JSON: {error}") from error
    fields = _table(document, "oracle.json")
    if fields.get("schema") != ORACLE_SCHEMA:
        raise CorpusError(f"oracle.json schema must be {ORACLE_SCHEMA}")
    results: Results = {}
    for name, per_line in _table(fields.get("results"), "oracle.json results").items():
        observed = _table(per_line, f"oracle.json results for {name}")
        results[name] = {line: Verdicts.from_json(v) for line, v in observed.items()}
    return results


def diff_oracle(case: Case, observed: Results, committed: Results | None) -> list[str]:
    """Report drift between a fresh run and the committed oracle.json for one case."""
    if committed is None:
        return [f"{case.id}: oracle.json is missing"]
    problems: list[str] = []
    for source in case.files:
        fresh = observed.get(source.name, {})
        old = committed.get(source.name, {})
        for line in sorted(set(fresh) | set(old)):
            if fresh.get(line) != old.get(line):
                problems.append(
                    f"{case.id}/{source.name} [{line}]: committed {old.get(line)} but observed {fresh.get(line)}"
                )
    for name in sorted(set(committed) - {f.name for f in case.files}):
        problems.append(
            f"{case.id}/{name}: committed oracle result for a file that is not in case.toml"
        )
    return problems


def check_expectations(
    case: Case, observed: Results, lines: Collection[str] | None = None
) -> list[str]:
    """Report every place where the reviewed case.toml expectation differs from the oracle (for `lines` if given)."""
    problems: list[str] = []
    for source in case.files:
        for line, verdict in sorted(source.expect.items()):
            if lines is not None and line not in lines:
                continue
            seen = observed.get(source.name, {}).get(line)
            if seen is None:
                problems.append(f"{case.id}/{source.name} [{line}]: not observed")
            elif seen.parse.accepted != (verdict == "accept"):
                actual = "accept" if seen.parse.accepted else "reject"
                problems.append(
                    f"{case.id}/{source.name} [{line}]: expected {verdict} but oracle says {actual}"
                )
    return problems


def derive_since(lines: Sequence[str], per_line: dict[str, Verdicts]) -> str:
    """The version checker's field: the first line from which `compiles` is accepted on every later line.

    "none" when every line compiles (not version-gated), "never" when the last line does not compile.
    """
    accepted = [per_line[line].compiles.accepted for line in lines]
    if not accepted[-1]:
        return "never"
    first = len(accepted)
    while first > 0 and accepted[first - 1]:
        first -= 1
    return "none" if first == 0 else lines[first]


def check_since(case: Case, observed: Results, lines: Sequence[str]) -> list[str]:
    """Report every file whose case.toml `since` differs from the one derived from the observations."""
    problems: list[str] = []
    for source in case.files:
        per_line = observed.get(source.name, {})
        if any(line not in per_line for line in lines):
            problems.append(f"{case.id}/{source.name}: not observed on every line")
            continue
        derived = derive_since(lines, per_line)
        if derived != source.since:
            problems.append(
                f"{case.id}/{source.name}: since is {source.since!r} but the oracle derives {derived!r}"
            )
    return problems


def set_since(text: str, file_name: str, value: str) -> str:
    """Return case.toml text with `since` of one [file."name"] table set to value (inserted after notes/source)."""
    lines = text.split("\n")
    header = f'[file."{file_name}"]'
    start = lines.index(header)
    end = start + 1
    while end < len(lines) and not lines[end].startswith("["):
        end += 1
    body = lines[start + 1 : end]
    new = f'since = "{value}"'
    for index, line in enumerate(body):
        if line.startswith("since ="):
            body[index] = new
            break
    else:
        anchor = max(
            (
                i
                for i, line in enumerate(body)
                if line.startswith(("notes =", "source ="))
            ),
            default=-1,
        )
        body.insert(anchor + 1, new)
    return "\n".join([*lines[: start + 1], *body, *lines[end:]])


def render_table(suite: Suite, committed: dict[str, Results]) -> str:
    """Markdown matrix from the committed oracle.json files: P/C = parses / compiles (A accept, R reject)."""
    header = "| Case | File | since | " + " | ".join(suite.lines) + " |"
    rule = "| --- | --- | --- | " + " | ".join("---" for _ in suite.lines) + " |"
    rows = [header, rule]
    for case in suite.cases:
        results = committed.get(case.id, {})
        for source in case.files:
            cells: list[str] = []
            for line in suite.lines:
                seen = results.get(source.name, {}).get(line)
                cells.append("?" if seen is None else _cell(seen))
            rows.append(
                f"| {case.id} | {source.name} | {source.since} | "
                + " | ".join(cells)
                + " |"
            )
    return "\n".join(rows) + "\n"


def _cell(seen: Verdicts) -> str:
    return f"{'A' if seen.parse.accepted else 'R'}/{'A' if seen.compiles.accepted else 'R'}"
