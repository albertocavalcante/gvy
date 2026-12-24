# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""The groovy-syntax corpus: case.toml schema validation and oracle.json rendering. No network, no JVM."""

from __future__ import annotations

import json
import re
import tomllib
from collections.abc import Collection
from dataclasses import dataclass
from pathlib import Path

from tools.groovy_oracle import jsonish

CASE_SCHEMA = 1
ORACLE_SCHEMA = 1
VERDICTS = ("accept", "reject")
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

    def to_json(self) -> dict[str, object]:
        if self.accepted:
            return {"accepted": True}
        return {
            "accepted": False,
            "line": self.line,
            "column": self.column,
            "message": self.message,
        }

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
        return Observation(False, line, column, message)


@dataclass(frozen=True)
class SourceFile:
    name: str
    summary: str
    source: str
    notes: str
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
    directory: Path, name: str, raw: object, lines: tuple[str, ...], where: str
) -> SourceFile:
    here = f"{where} [file.{name}]"
    if not FILE_PATTERN.match(name):
        raise CorpusError(f"{here}: file name must be kebab-case ending in .groovy")
    entry = _table(raw, here)
    _unknown(entry, {"summary", "source", "notes", "expect"}, here)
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
    notes = entry.get("notes", "")
    if not isinstance(notes, str):
        raise CorpusError(f"{here}: notes must be a string")
    if not (directory / name).is_file():
        raise CorpusError(f"{here}: source file is missing")
    return SourceFile(name, _string(entry, "summary", here), source, notes, expect)


def load_case(directory: Path, lines: tuple[str, ...]) -> Case:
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
        _load_file(directory, name, entry, lines, where)
        for name, entry in sorted(raw_files.items())
    ]
    on_disk = sorted(p.name for p in directory.glob("*.groovy"))
    if on_disk != [f.name for f in files]:
        raise CorpusError(
            f"{where}: .groovy files on disk {on_disk} differ from the listed files"
        )
    return Case(case_id, directory, introduced, tuple(files))


def load_suite(root: Path) -> Suite:
    data = _read_toml(root / "suite.toml")
    where = str(root / "suite.toml")
    _unknown(data, {"schema", "lines", "required"}, where)
    if data.get("schema") != CASE_SCHEMA:
        raise CorpusError(f"{where}: schema must be {CASE_SCHEMA}")
    lines = _string_list(data, "lines", where)
    required = _string_list(data, "required", where)
    directories = sorted(p for p in root.iterdir() if p.is_dir())
    cases = tuple(load_case(directory, lines) for directory in directories)
    missing = sorted(set(required) - {case.id for case in cases})
    if missing:
        raise CorpusError(f"{where}: required cases are missing: {missing}")
    return Suite(root, lines, required, cases)


Results = dict[str, dict[str, Observation]]  # file name -> release line -> observation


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
        results[name] = {line: Observation.from_json(v) for line, v in observed.items()}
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
            elif seen.accepted != (verdict == "accept"):
                actual = "accept" if seen.accepted else "reject"
                problems.append(
                    f"{case.id}/{source.name} [{line}]: expected {verdict} but oracle says {actual}"
                )
    return problems


def render_table(suite: Suite, committed: dict[str, Results]) -> str:
    """Markdown feature x version matrix from the committed oracle.json files (A = accept, R = reject)."""
    header = "| Case | File | " + " | ".join(suite.lines) + " |"
    rule = "| --- | --- | " + " | ".join("---" for _ in suite.lines) + " |"
    rows = [header, rule]
    for case in suite.cases:
        results = committed.get(case.id, {})
        for source in case.files:
            cells: list[str] = []
            for line in suite.lines:
                seen = results.get(source.name, {}).get(line)
                cells.append("?" if seen is None else ("A" if seen.accepted else "R"))
            rows.append(f"| {case.id} | {source.name} | " + " | ".join(cells) + " |")
    return "\n".join(rows) + "\n"
