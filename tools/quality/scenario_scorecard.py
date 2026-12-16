# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Compute a scenario scorecard from the end-to-end scenario files without running anything.

The core is pure: :func:`parse_scenario` turns one file's text into a :class:`ScenarioRecord`,
:func:`build_scorecard` aggregates records, and :func:`render_json` / :func:`render_markdown` produce text. Only
:func:`load_records` and :func:`main` touch the file system. Output is deterministic: no timestamps, no git, no network.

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


class Scorecard(TypedDict):
    schemaVersion: int
    totals: Counts
    categories: list[CategoryRow]
    knownFailures: list[KnownFailureRow]
    issues: list[IssueRow]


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
    root: Path = DEFAULT_ROOT
    format: str = "json"


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=__doc__.splitlines()[0] if __doc__ else None
    )
    _ = parser.add_argument(
        "--root", type=Path, default=DEFAULT_ROOT, help="scenario directory"
    )
    _ = parser.add_argument("--format", choices=("json", "markdown"), default="json")
    args = parser.parse_args(argv, namespace=_Args())
    try:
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
