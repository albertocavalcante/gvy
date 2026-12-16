# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Compute a scenario scorecard from the end-to-end scenario files without running anything.

The core is pure: :func:`parse_scenario` turns one file's text into a :class:`ScenarioRecord`,
:func:`build_scorecard` aggregates records, and :func:`render_json` / :func:`render_markdown` produce text. Only
:func:`load_records` and :func:`main` touch the file system. Output is deterministic: no timestamps, no git, no network.

Comparison (``diff``): two report documents in, one delta out, files in and text out, with no git access. A
scenario's identity is its ``path`` relative to the scenario root, because that is what the runner loads and what a
rename or deletion changes; ``name`` is shown as secondary information and may change without the scenario changing.
Disabling a scenario means renaming it with a leading ``_``, so the identity ignores that one prefix on the basename
(``a/_x.yaml`` and ``a/x.yaml`` are the same scenario); the rows still show the real path.
The report JSON gained a sorted ``scenarios`` list for this. Rule for the schema: adding a field keeps
``schemaVersion`` 1; it changes only when an existing field's meaning or type changes.

Counting rules:

* A file whose basename starts with ``_`` is disabled (the runner skips it).
* ``passingScenarios`` is active scenarios minus active scenarios with a scenario-level ``xfail``. It states what the
  files declare, not an observed outcome; per-check outcomes need recorded results.
* A check is any mapping inside ``steps[*].<step type>.checks``. It is *named* when it has a string ``id``.
  Scenario-level and check-level ``xfail`` are counted separately.
* ``xfail`` follows the runner's rules (Scenario.kt): null means none; ``issue`` is a positive integer, ``reason`` is
  non-blank, ``match`` is a string, and no other keys are allowed. Duplicate mapping keys are rejected, as the
  runner's parser does. The ``match`` regex is not compiled here (Java and Python dialects differ).
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from collections.abc import Hashable, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from typing import TypedDict, cast

import yaml

SCHEMA_VERSION = 1
DEFAULT_ROOT = Path("tests/e2e/resources/scenarios")
NOT_A_SCENARIO = frozenset({"README.md"})
REPRO_PREFIX = "repro-"
MAPPING_TAG = "tag:yaml.org,2002:map"
XFAIL_KEYS = frozenset({"issue", "reason", "match"})


class ScorecardError(Exception):
    """A scenario file that cannot be counted; the message names the file."""


@dataclass(frozen=True, slots=True)
class KnownFailure:
    issue: int
    scenario: str
    path: str
    reason: str
    check: str | None = None


@dataclass(frozen=True, slots=True)
class ScenarioRecord:
    name: str
    path: str
    category: str
    repro: bool
    disabled: bool
    named_checks: int
    failures: tuple[KnownFailure, ...]

    @property
    def scenario_xfail(self) -> bool:
        return any(f.check is None for f in self.failures)

    @property
    def check_xfails(self) -> int:
        return sum(1 for f in self.failures if f.check is not None)


class Counts(TypedDict):
    scenarios: int
    active: int
    disabled: int
    knownFailureScenarios: int
    passingScenarios: int
    namedChecks: int
    knownFailureChecks: int


class CategoryRow(Counts):
    category: str
    repro: int


class KnownFailureRow(TypedDict):
    issue: int
    scenario: str
    path: str
    reason: str
    check: str | None


class IssueRow(TypedDict):
    issue: int
    scenarios: int


class ScenarioRow(TypedDict):
    path: str
    name: str
    category: str
    repro: bool
    active: bool
    knownFailureIssue: int | None


class Scorecard(TypedDict):
    schemaVersion: int
    totals: Counts
    categories: list[CategoryRow]
    knownFailures: list[KnownFailureRow]
    issues: list[IssueRow]
    scenarios: list[ScenarioRow]


def derive_category(rel_path: str) -> tuple[str, bool]:
    """Return ``(category, repro)`` for a scenario path relative to the scenario root."""
    parts = PurePosixPath(rel_path).parts
    stem = PurePosixPath(parts[-1]).stem.removeprefix("_")
    repro = stem.startswith(REPRO_PREFIX)
    if len(parts) > 1:
        return parts[0], repro
    stem = stem.removeprefix(REPRO_PREFIX)
    return stem.split("-", 1)[0], repro


# PyYAML returns untyped containers; isinstance narrowing leaves their element types Unknown, so the casts below are
# the only place the parsed document is given a type.
def _mapping(value: object) -> Mapping[str, object] | None:
    """Narrow a parsed YAML value to a string-keyed mapping (YAML keys may be any scalar)."""
    if not isinstance(value, dict):
        return None
    raw = cast("dict[object, object]", value)
    result: dict[str, object] = {}
    for key, item in raw.items():
        if not isinstance(key, str):
            return None
        result[key] = item
    return result


def _items(value: object) -> list[object]:
    if not isinstance(value, list):
        return []
    return list(cast("list[object]", value))


def _construct_unique_mapping(
    loader: yaml.SafeLoader, node: yaml.MappingNode
) -> dict[Hashable, object]:
    """Build a mapping, rejecting duplicate keys as the runner's Jackson parser does."""
    pairs = cast("list[tuple[yaml.Node, yaml.Node]]", node.value)
    seen: set[Hashable] = set()
    for key_node, _ in pairs:
        # PyYAML's construct_object is untyped (its node parameter is Unknown).
        key = cast("object", loader.construct_object(key_node, deep=True))  # pyright: ignore[reportUnknownMemberType]
        if isinstance(key, Hashable):  # unhashable keys are reported by PyYAML itself
            if key in seen:
                raise yaml.constructor.ConstructorError(
                    None, None, f"duplicate key {key!r}", key_node.start_mark
                )
            seen.add(key)
    return loader.construct_mapping(node, deep=True)


class _StrictLoader(yaml.SafeLoader):
    pass


_StrictLoader.add_constructor(MAPPING_TAG, _construct_unique_mapping)


def _parse_xfail(value: object, where: str) -> tuple[int, str] | None:
    """Mirror the runner (Scenario.kt): null is no xfail, issue > 0, non-blank reason, no unknown keys."""
    if value is None:
        return None
    xfail = _mapping(value)
    if xfail is None:
        raise ScorecardError(f"{where}: xfail must be a mapping")
    unknown = sorted(set(xfail) - XFAIL_KEYS)
    if unknown:
        raise ScorecardError(f"{where}: xfail has unknown keys {unknown}")
    issue = xfail.get("issue")
    if not isinstance(issue, int) or isinstance(issue, bool):
        raise ScorecardError(f"{where}: xfail needs an integer issue, got {issue!r}")
    if issue <= 0:
        raise ScorecardError(
            f"{where}: xfail.issue must be a gvy issue number, got {issue}"
        )
    reason = xfail.get("reason")
    if not isinstance(reason, str) or not reason.strip():
        raise ScorecardError(f"{where}: xfail.reason must say what is wrong")
    match = xfail.get("match")
    if match is not None and not isinstance(match, str):
        raise ScorecardError(f"{where}: xfail.match must be a string")
    return issue, reason.strip()


def _checks(steps: object) -> list[Mapping[str, object]]:
    """Every check mapping under ``steps[*].<step type>.checks``."""
    found: list[Mapping[str, object]] = []
    for step in _items(steps):
        for body in (_mapping(step) or {}).values():
            for check in _items((_mapping(body) or {}).get("checks")):
                mapped = _mapping(check)
                if mapped is not None:
                    found.append(mapped)
    return found


def parse_scenario(text: str, rel_path: str) -> ScenarioRecord:
    """Parse one scenario file's text. ``rel_path`` is POSIX-style and relative to the scenario root."""
    try:
        # PyYAML types load() as Any; the value is narrowed from object straight away.
        loaded: object = yaml.load(text, Loader=_StrictLoader)  # pyright: ignore[reportAny]
    except yaml.YAMLError as error:
        raise ScorecardError(f"{rel_path}: not valid YAML: {error}") from error
    doc = _mapping(loaded)
    if doc is None:
        raise ScorecardError(
            f"{rel_path}: top level must be a mapping with string keys"
        )
    raw_name = doc.get("name")
    name = (
        raw_name
        if isinstance(raw_name, str) and raw_name
        else PurePosixPath(rel_path).stem
    )
    failures: list[KnownFailure] = []
    if "xfail" in doc:
        parsed = _parse_xfail(doc["xfail"], rel_path)
        if parsed is not None:
            failures.append(KnownFailure(parsed[0], name, rel_path, parsed[1]))
    named = 0
    for index, check in enumerate(_checks(doc.get("steps"))):
        check_id = check.get("id")
        label = check_id if isinstance(check_id, str) and check_id else None
        if label is not None:
            named += 1
        if "xfail" in check:
            parsed = _parse_xfail(check["xfail"], f"{rel_path} check #{index + 1}")
            if parsed is not None:
                failures.append(
                    KnownFailure(
                        parsed[0], name, rel_path, parsed[1], label or f"#{index + 1}"
                    )
                )
    category, repro = derive_category(rel_path)
    disabled = PurePosixPath(rel_path).name.startswith("_")
    return ScenarioRecord(
        name, rel_path, category, repro, disabled, named, tuple(failures)
    )


def _counts(records: Sequence[ScenarioRecord]) -> Counts:
    active = [r for r in records if not r.disabled]
    xfail_scenarios = sum(1 for r in active if r.scenario_xfail)
    return Counts(
        scenarios=len(records),
        active=len(active),
        disabled=len(records) - len(active),
        knownFailureScenarios=xfail_scenarios,
        passingScenarios=len(active) - xfail_scenarios,
        namedChecks=sum(r.named_checks for r in active),
        knownFailureChecks=sum(r.check_xfails for r in active),
    )


def _scenario_issue(record: ScenarioRecord) -> int | None:
    """The scenario-level xfail issue of an active scenario, else None."""
    if record.disabled:
        return None
    return next((f.issue for f in record.failures if f.check is None), None)


def build_scorecard(records: Sequence[ScenarioRecord]) -> Scorecard:
    """Aggregate records. Input order does not matter. Disabled scenarios contribute no known failures or checks."""
    by_category: dict[str, list[ScenarioRecord]] = defaultdict(list)
    for record in records:
        by_category[record.category].append(record)
    categories = [
        CategoryRow(
            category=name, repro=sum(1 for r in group if r.repro), **_counts(group)
        )
        for name, group in sorted(by_category.items())
    ]
    failures = sorted(
        (f for r in records if not r.disabled for f in r.failures),
        key=lambda f: (f.issue, f.scenario, f.path, f.check or ""),
    )
    issue_scenarios: dict[int, set[str]] = defaultdict(set)
    for failure in failures:
        issue_scenarios[failure.issue].add(failure.path)
    return Scorecard(
        schemaVersion=SCHEMA_VERSION,
        totals=_counts(records),
        categories=categories,
        knownFailures=[
            KnownFailureRow(
                issue=f.issue,
                scenario=f.scenario,
                path=f.path,
                reason=f.reason,
                check=f.check,
            )
            for f in failures
        ],
        issues=[
            IssueRow(issue=i, scenarios=len(s))
            for i, s in sorted(issue_scenarios.items())
        ],
        scenarios=[
            ScenarioRow(
                path=r.path,
                name=r.name,
                category=r.category,
                repro=r.repro,
                active=not r.disabled,
                knownFailureIssue=_scenario_issue(r),
            )
            for r in sorted(records, key=lambda r: r.path)
        ],
    )


def render_json(card: Scorecard) -> str:
    return json.dumps(card, indent=2, ensure_ascii=False) + "\n"


def _cell(text: str) -> str:
    return " ".join(text.replace("|", "\\|").split())


def render_markdown(card: Scorecard) -> str:
    t = card["totals"]
    lines = [
        "## Scenario scorecard",
        "",
        (
            f"{t['scenarios']} scenarios: {t['active']} active ({t['passingScenarios']} expected to pass, "
            f"{t['knownFailureScenarios']} known failures), {t['disabled']} disabled. "
            f"Checks: {t['namedChecks']} named, {t['knownFailureChecks']} known failures."
        ),
        "",
        "| Category | Scenarios | Active | Disabled | Passing | Known failures | Repro | Named checks | Check xfails |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for row in [*card["categories"], None]:
        c: Counts = row if row is not None else t
        label = row["category"] if row is not None else "**Total**"
        repro = (
            row["repro"]
            if row is not None
            else sum(r["repro"] for r in card["categories"])
        )
        cells = [
            label,
            c["scenarios"],
            c["active"],
            c["disabled"],
            c["passingScenarios"],
            c["knownFailureScenarios"],
            repro,
            c["namedChecks"],
            c["knownFailureChecks"],
        ]
        lines.append("| " + " | ".join(str(cell) for cell in cells) + " |")
    lines += ["", "### Known failures", ""]
    if not card["knownFailures"]:
        lines.append("None.")
    for f in card["knownFailures"]:
        where = f"`{f['scenario']}`" + (f" check `{f['check']}`" if f["check"] else "")
        lines.append(f"- #{f['issue']} {where}: {_cell(f['reason'])}")
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------------------------------------------------
# Comparison of two reports
# ---------------------------------------------------------------------------------------------------------------------

COUNT_KEYS: tuple[str, ...] = (
    "scenarios",
    "active",
    "disabled",
    "knownFailureScenarios",
    "passingScenarios",
    "namedChecks",
    "knownFailureChecks",
)
REGRESSION_EXIT = 3


class Delta(TypedDict):
    old: int
    new: int
    delta: int


class PathRow(TypedDict):
    path: str
    name: str


class IssueScenarioRow(PathRow):
    issue: int


class ReassignedRow(PathRow):
    oldIssue: int
    newIssue: int


class ScorecardDiff(TypedDict):
    schemaVersion: int
    totals: dict[str, Delta]
    added: list[PathRow]
    removed: list[PathRow]
    fixed: list[IssueScenarioRow]
    newKnownFailures: list[IssueScenarioRow]
    regressedToKnownFailure: list[IssueScenarioRow]
    reassigned: list[ReassignedRow]
    disabled: list[PathRow]
    enabled: list[PathRow]


def _expect(condition: bool, label: str, message: str) -> None:
    if not condition:
        raise ScorecardError(f"{label}: {message}")


def _int_field(row: Mapping[str, object], key: str, label: str) -> int:
    value = row.get(key)
    _expect(
        isinstance(value, int) and not isinstance(value, bool),
        label,
        f"{key} must be an integer",
    )
    return cast("int", value)


def _str_field(row: Mapping[str, object], key: str, label: str) -> str:
    value = row.get(key)
    _expect(isinstance(value, str), label, f"{key} must be a string")
    return cast("str", value)


def _bool_field(row: Mapping[str, object], key: str, label: str) -> bool:
    value = row.get(key)
    _expect(isinstance(value, bool), label, f"{key} must be a boolean")
    return cast("bool", value)


def parse_report(
    text: str, label: str
) -> tuple[dict[str, int], dict[str, ScenarioRow]]:
    """Validate a report document at the boundary; return its totals and its scenarios keyed by path."""
    try:
        loaded: object = json.loads(text)  # pyright: ignore[reportAny]
    except ValueError as error:
        raise ScorecardError(f"{label}: not valid JSON: {error}") from error
    doc = _mapping(loaded)
    _expect(doc is not None, label, "top level must be an object")
    doc = cast("Mapping[str, object]", doc)
    _expect(
        doc.get("schemaVersion") == SCHEMA_VERSION,
        label,
        f"unsupported schemaVersion {doc.get('schemaVersion')!r}; expected {SCHEMA_VERSION}",
    )
    totals_doc = _mapping(doc.get("totals"))
    _expect(totals_doc is not None, label, "totals must be an object")
    totals = {
        key: _int_field(
            cast("Mapping[str, object]", totals_doc), key, f"{label} totals"
        )
        for key in COUNT_KEYS
    }
    _expect(
        "scenarios" in doc,
        label,
        "no per-scenario rows; regenerate the report with this version of the tool",
    )
    rows = _items(doc["scenarios"])
    _expect(isinstance(doc["scenarios"], list), label, "scenarios must be a list")
    scenarios: dict[str, ScenarioRow] = {}
    for index, item in enumerate(rows):
        where = f"{label} scenarios[{index}]"
        row = _mapping(item)
        _expect(row is not None, where, "must be an object")
        row = cast("Mapping[str, object]", row)
        issue = row.get("knownFailureIssue")
        _expect(
            issue is None or (isinstance(issue, int) and not isinstance(issue, bool)),
            where,
            "knownFailureIssue must be an integer or null",
        )
        parsed = ScenarioRow(
            path=_str_field(row, "path", where),
            name=_str_field(row, "name", where),
            category=_str_field(row, "category", where),
            repro=_bool_field(row, "repro", where),
            active=_bool_field(row, "active", where),
            knownFailureIssue=cast("int | None", issue),
        )
        _expect(
            parsed["path"] not in scenarios, where, f"duplicate path {parsed['path']!r}"
        )
        scenarios[parsed["path"]] = parsed
    return totals, scenarios


def _identity(path: str) -> str:
    """The path with the disabled marker (a leading underscore on the basename) removed."""
    posix = PurePosixPath(path)
    return str(posix.with_name(posix.name.removeprefix("_")))


def _by_identity(rows: Mapping[str, ScenarioRow]) -> dict[str, ScenarioRow]:
    keyed: dict[str, ScenarioRow] = {}
    for path, row in rows.items():
        key = _identity(path)
        if key in keyed:
            raise ScorecardError(
                f"{keyed[key]['path']} and {path} are the same scenario once the disabled marker is ignored"
            )
        keyed[key] = row
    return keyed


def diff_scorecards(
    old: tuple[dict[str, int], dict[str, ScenarioRow]],
    new: tuple[dict[str, int], dict[str, ScenarioRow]],
) -> ScorecardDiff:
    """Compare two parsed reports. Every list is sorted by path.

    * ``added`` / ``removed``: path only in NEW / only in OLD.
    * ``newKnownFailures``: an added, active scenario that records a known failure (a new scenario recording a bug).
    * ``regressedToKnownFailure``: present and active in both, passing in OLD, known failure in NEW. This is the
      regression signal.
    * ``fixed``: present and active in both, known failure in OLD, passing in NEW.
    * ``reassigned``: known failure in both with a different issue.
    * ``disabled`` / ``enabled``: the active flag changed. These scenarios are in no other list.
    """
    old_totals, old_paths = old
    new_totals, new_paths = new
    old_rows, new_rows = _by_identity(old_paths), _by_identity(new_paths)
    result = ScorecardDiff(
        schemaVersion=SCHEMA_VERSION,
        totals={
            key: Delta(
                old=old_totals[key],
                new=new_totals[key],
                delta=new_totals[key] - old_totals[key],
            )
            for key in COUNT_KEYS
        },
        added=[],
        removed=[],
        fixed=[],
        newKnownFailures=[],
        regressedToKnownFailure=[],
        reassigned=[],
        disabled=[],
        enabled=[],
    )
    for key in sorted(old_rows.keys() | new_rows.keys()):
        before, after = old_rows.get(key), new_rows.get(key)
        path = (
            after
            or before
            or ScenarioRow(
                path=key,
                name="",
                category="",
                repro=False,
                active=False,
                knownFailureIssue=None,
            )
        )["path"]
        if before is None and after is not None:
            result["added"].append(PathRow(path=path, name=after["name"]))
            issue = after["knownFailureIssue"]
            if after["active"] and issue is not None:
                result["newKnownFailures"].append(
                    IssueScenarioRow(path=path, name=after["name"], issue=issue)
                )
        elif after is None and before is not None:
            result["removed"].append(PathRow(path=path, name=before["name"]))
        elif before is not None and after is not None:
            row = PathRow(path=path, name=after["name"])
            if before["active"] != after["active"]:
                result["enabled" if after["active"] else "disabled"].append(row)
                continue
            if not after["active"]:
                continue
            was, now = before["knownFailureIssue"], after["knownFailureIssue"]
            if was is not None and now is None:
                result["fixed"].append(
                    IssueScenarioRow(path=path, name=after["name"], issue=was)
                )
            elif was is None and now is not None:
                result["regressedToKnownFailure"].append(
                    IssueScenarioRow(path=path, name=after["name"], issue=now)
                )
            elif was is not None and now is not None and was != now:
                result["reassigned"].append(
                    ReassignedRow(
                        path=path, name=after["name"], oldIssue=was, newIssue=now
                    )
                )
    return result


def has_regression(diff: ScorecardDiff) -> bool:
    return bool(diff["regressedToKnownFailure"] or diff["removed"])


def render_diff_json(diff: ScorecardDiff) -> str:
    return json.dumps(diff, indent=2, ensure_ascii=False) + "\n"


def _signed(value: int) -> str:
    return f"{value:+d}" if value else "0"


def render_diff_markdown(diff: ScorecardDiff) -> str:
    totals = diff["totals"]
    headline = (
        f"{_signed(totals['scenarios']['delta'])} scenarios, "
        f"{_signed(totals['knownFailureScenarios']['delta'])} known failures, "
        f"{len(diff['fixed'])} fixed, {len(diff['regressedToKnownFailure'])} regressed"
    )
    if diff["removed"]:
        headline += f", {len(diff['removed'])} removed"
    lines = ["## Scenario scorecard delta", "", headline, ""]
    lines += [
        "| Total | Old | New | Change |",
        "| --- | ---: | ---: | ---: |",
    ]
    for label, key in (
        ("Scenarios", "scenarios"),
        ("Active", "active"),
        ("Passing", "passingScenarios"),
        ("Known failures", "knownFailureScenarios"),
    ):
        d = totals[key]
        lines.append(f"| {label} | {d['old']} | {d['new']} | {_signed(d['delta'])} |")
    recorded = {r["path"] for r in diff["newKnownFailures"]}
    sections: list[tuple[str, list[str]]] = [
        (
            "Regressed to known failure",
            [f"- #{r['issue']} `{r['path']}`" for r in diff["regressedToKnownFailure"]],
        ),
        ("Removed", [f"- `{r['path']}`" for r in diff["removed"]]),
        ("Fixed", [f"- #{r['issue']} `{r['path']}`" for r in diff["fixed"]]),
        (
            "New known failures (new scenarios)",
            [f"- #{r['issue']} `{r['path']}`" for r in diff["newKnownFailures"]],
        ),
        (
            "Reassigned",
            [
                f"- `{r['path']}`: #{r['oldIssue']} to #{r['newIssue']}"
                for r in diff["reassigned"]
            ],
        ),
        (
            "Added (passing)",
            [f"- `{r['path']}`" for r in diff["added"] if r["path"] not in recorded],
        ),
        ("Disabled", [f"- `{r['path']}`" for r in diff["disabled"]]),
        ("Enabled", [f"- `{r['path']}`" for r in diff["enabled"]]),
    ]
    for title, items in sections:
        if items:
            lines += ["", f"### {title}", "", *items]
    return "\n".join(lines) + "\n"


def load_report(path: Path) -> tuple[dict[str, int], dict[str, ScenarioRow]]:
    """Read and validate one report file (IO edge)."""
    try:
        text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as error:
        raise ScorecardError(f"{path.name}: cannot read: {error}") from error
    return parse_report(text, path.name)


def load_records(root: Path) -> list[ScenarioRecord]:
    """Read every scenario under ``root`` (IO edge). Raises :class:`ScorecardError` for unreadable files."""
    if not root.is_dir():
        raise ScorecardError(f"{root}: not a directory")
    records: list[ScenarioRecord] = []
    for path in sorted(root.rglob("*.yaml")):
        if path.name in NOT_A_SCENARIO or not path.is_file():
            continue
        rel = path.relative_to(root).as_posix()
        try:
            text = path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError) as error:
            raise ScorecardError(f"{rel}: cannot read: {error}") from error
        records.append(parse_scenario(text, rel))
    return records


class _Args(argparse.Namespace):
    command: str = "report"
    root: Path = DEFAULT_ROOT
    format: str = "json"
    old: Path = Path()
    new: Path = Path()
    fail_on_regression: bool = False


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=__doc__.splitlines()[0] if __doc__ else None
    )
    commands = parser.add_subparsers(dest="command")
    report = commands.add_parser("report", help="compute a scorecard (the default)")
    _ = report.add_argument(
        "--root", type=Path, default=DEFAULT_ROOT, help="scenario directory"
    )
    _ = report.add_argument("--format", choices=("json", "markdown"), default="json")
    diff = commands.add_parser("diff", help="compare two report JSON files")
    _ = diff.add_argument("old", type=Path, help="report JSON of the older commit")
    _ = diff.add_argument("new", type=Path, help="report JSON of the newer commit")
    _ = diff.add_argument("--format", choices=("json", "markdown"), default="json")
    _ = diff.add_argument(
        "--fail-on-regression",
        action="store_true",
        help=f"exit {REGRESSION_EXIT} when a scenario regressed to a known failure or was removed",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args_list = list(sys.argv[1:] if argv is None else argv)
    if not args_list or args_list[0] not in ("report", "diff", "-h", "--help"):
        args_list.insert(0, "report")  # keeps the original flag-only invocation working
    args = _parser().parse_args(args_list, namespace=_Args())
    try:
        if args.command == "diff":
            diff = diff_scorecards(load_report(args.old), load_report(args.new))
            _ = sys.stdout.write(
                render_diff_json(diff)
                if args.format == "json"
                else render_diff_markdown(diff)
            )
            return (
                REGRESSION_EXIT
                if args.fail_on_regression and has_regression(diff)
                else 0
            )
        card = build_scorecard(load_records(args.root))
    except ScorecardError as error:
        print(f"scenario_scorecard: {error}", file=sys.stderr)
        return 1
    _ = sys.stdout.write(
        render_json(card) if args.format == "json" else render_markdown(card)
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
