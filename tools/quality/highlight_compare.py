# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Compare normalized Groovy probes with reviewed requirements independently on each side."""

from __future__ import annotations

import hashlib
import json
import re
from collections import Counter
from collections.abc import Callable
from dataclasses import asdict, dataclass, replace
from typing import TypedDict

from tools.quality import highlight_capture as cap

RUBRIC = hashlib.sha256(
    b"gvy-highlight-anchors-v1:" + cap.CORPUS_SHA256.encode()
).hexdigest()
ROLES = frozenset(
    [
        "namespace",
        "type",
        "class",
        "enum",
        "interface",
        "struct",
        "typeParameter",
        "parameter",
        "variable",
        "property",
        "enumMember",
        "event",
        "function",
        "method",
        "macro",
        "keyword",
        "modifier",
        "comment",
        "string",
        "number",
        "regexp",
        "operator",
        "decorator",
        "label",
    ]
)
MODIFIERS = frozenset(
    [
        "declaration",
        "definition",
        "readonly",
        "static",
        "deprecated",
        "abstract",
        "async",
        "modification",
        "documentation",
        "defaultLibrary",
    ]
)
CATEGORIES = frozenset(
    [
        "control",
        "number",
        "primitive",
        "map-key",
        "named-label",
        "closure-arrow",
        "safe-navigation",
        "elvis",
        "regex",
        "regex-escape",
        "string",
        "interpolation",
        "comment",
        "package",
        "import",
        "alias",
        "plain",
    ]
)


class _Range(TypedDict):
    id: str
    startByte: int
    endByte: int


class _Role(_Range):
    role: str
    modifiers: list[str]


class _Syntax(_Range):
    category: str


class _Fixture(TypedDict):
    id: str
    source: str
    roles: list[_Role]
    syntax: list[_Syntax]
    forbidden: list[_Range]
    style: dict[str, str] | None


class _Suite(TypedDict):
    fixtures: list[_Fixture]


@dataclass(frozen=True)
class Target:
    layer: str
    key: str
    start: int
    end: int
    expected: str
    modifiers: tuple[str, ...] = ()


def _fixtures(
    corpus: bytes, decode: Callable[[bytes], _Suite] = json.loads
) -> dict[str, _Fixture]:
    # Only these exact, independently checked bytes have this schema.
    if (
        len(corpus) > 128 * 1024
        or hashlib.sha256(corpus).hexdigest() != cap.CORPUS_SHA256
    ):
        raise cap.Invalid()
    return {fixture["id"]: fixture for fixture in decode(corpus)["fixtures"]}


def _target(
    anchor: _Range, layer: str, expected: str, mods: tuple[str, ...] = ()
) -> Target:
    return Target(
        layer, anchor["id"], anchor["startByte"], anchor["endByte"], expected, mods
    )


def _targets(fixture: _Fixture, cell: cap.Cell) -> tuple[Target, ...]:
    result = [Target("delivery", "delivery", 0, 0, "on-time")]
    if cell.variant in ("A", "B"):
        result.extend(_target(a, "syntax", a["category"]) for a in fixture["syntax"])
    else:
        # The reviewed incomplete trace only asserts the two retained declarations.
        roles = fixture["roles"]
        if cell.version == 2:
            roles = [a for a in roles if a["id"] in ("show", "who-declaration")]
        result.extend(
            _target(a, "role", a["role"], tuple(a["modifiers"])) for a in roles
        )
        result.extend(_target(a, "forbidden", "clear") for a in fixture["forbidden"])
        if cell.version == 2:
            # The bytes after who in "who." are punctuation and whitespace after trim() is deleted.
            start = next(a["endByte"] for a in fixture["roles"] if a["id"] == "who-use")
            result.append(
                Target(
                    "forbidden",
                    "removed-trim",
                    start,
                    len(_source(fixture, cell)),
                    "clear",
                )
            )
        if cell.theme and fixture["style"] and cell.version != 2:
            style = fixture["style"]
            declaration = next(a for a in roles if a["id"] == style["declaration"])
            result.append(
                Target(
                    "style",
                    "parameter-style",
                    declaration["startByte"],
                    declaration["endByte"],
                    "matches-use",
                )
            )
    return tuple(result)


def targets(corpus: bytes, cell: cap.Cell) -> tuple[Target, ...]:
    cell.validate()
    return _targets(_fixtures(corpus)[cell.case], cell)


@dataclass(frozen=True)
class Token:
    start: int
    end: int
    kind: str
    modifiers: tuple[str, ...] = ()


@dataclass(frozen=True)
class Trace:
    """Whole-file semantic spans, normalized syntax probes and optional declaration/use/method style digests."""

    tokens: tuple[Token, ...] = ()
    syntax: tuple[tuple[str, str], ...] = ()
    paint: tuple[str, str, str] | None = None
    discriminator: bool = False
    healthy: bool = True
    control: bool = True
    dispatched: bool = True
    deadline: bool = False
    signature: str | None = None

    def encode(self) -> bytes:
        return json.dumps(
            {"version": 1, "trace": asdict(self)}, sort_keys=True, separators=(",", ":")
        ).encode("ascii")


@dataclass(frozen=True)
class Sample:
    evidence: cap.Evidence
    trace: Trace | None


@dataclass(frozen=True)
class Row:
    case: str
    cell: cap.Cell
    source_sha256: str
    base_attempt: str
    candidate_attempt: str
    layer: str
    key: str
    start: int
    end: int
    expected: str
    base: str
    candidate: str
    verdict: str
    paint_changed: bool


@dataclass(frozen=True)
class Report:
    plan: str
    blocked: bool
    rows: tuple[Row, ...]

    def _groups(self) -> list[dict[str, object]]:
        counts: dict[cap.Cell, dict[str, Counter[str]]] = {}
        for row in self.rows:
            layers = counts.setdefault(row.cell, {})
            layers.setdefault(row.layer, Counter())[row.verdict] += 1
        return [
            {"cell": asdict(cell), "counts": layers} for cell, layers in counts.items()
        ]

    def json(self) -> str:
        return json.dumps(
            {
                "version": 1,
                "corpus": cap.CORPUS_SHA256,
                "rubric": RUBRIC,
                "groups": self._groups(),
                **asdict(self),
            },
            sort_keys=True,
        )

    def markdown(self) -> str:
        outcome = "Blocked" if self.blocked else "No measured regressions"
        lines = [
            f"## Groovy highlighting · {outcome}",
            "",
            f"Plan `{self.plan}`",
            "",
        ]
        previous = None
        for row in self.rows:
            cell = row.cell
            if cell != previous:
                theme = cell.theme[:12] if cell.theme else "none"
                if previous is not None:
                    lines.append("")
                lines.extend(
                    [
                        f"### {row.case} · {cell.variant} {cell.stage} · version {cell.version} · sample {cell.replicate}",
                        "",
                        f"Theme `{theme}` · Profile `{cell.profile[:12]}`",
                        "",
                        "| Layer | Target | Expected | Base | Candidate | Decision |",
                        "| --- | --- | --- | --- | --- | --- |",
                    ]
                )
                previous = cell
            change = " (paint changed)" if row.paint_changed else ""
            lines.append(
                f"| {row.layer} | {row.key} | {row.expected} | {row.base} | {row.candidate} | {row.verdict}{change} |"
            )
        return "\n".join(lines) + "\n"


def _source(fixture: _Fixture, cell: cap.Cell) -> bytes:
    original = fixture["source"]
    return (
        original.replace("who.trim()", "who.") if cell.version == 2 else original
    ).encode()


def _valid(trace: Trace, source: bytes, required: tuple[Target, ...]) -> bool:
    if not all(
        type(v) is bool
        for v in (
            trace.healthy,
            trace.control,
            trace.dispatched,
            trace.deadline,
            trace.discriminator,
        )
    ):
        return False
    if not trace.healthy or not trace.control or not trace.dispatched:
        return False
    if trace.signature is not None and (
        not trace.deadline or not re.fullmatch("[a-f0-9]{64}", trace.signature)
    ):
        return False
    if trace.deadline:
        return not (trace.tokens or trace.syntax or trace.paint)
    end = 0
    for token in trace.tokens:
        if (
            type(token.start) is not int
            or type(token.end) is not int
            or not end <= token.start < token.end <= len(source)
        ):
            return False
        if any(
            i < len(source) and source[i] & 0xC0 == 0x80
            for i in (token.start, token.end)
        ):
            return False
        if (
            token.kind not in ROLES
            or not set(token.modifiers) <= MODIFIERS
            or len(set(token.modifiers)) != len(token.modifiers)
        ):
            return False
        end = token.end
    allowed = {target.key for target in required if target.layer == "syntax"}
    if allowed and (trace.tokens or trace.paint is not None):
        return False
    if len(dict(trace.syntax)) != len(trace.syntax) or any(
        k not in allowed or v not in CATEGORIES for k, v in trace.syntax
    ):
        return False
    return not (
        trace.paint is not None
        and (
            len(trace.paint) != 3
            or not all(re.fullmatch("[a-f0-9]{64}", s) for s in trace.paint)
        )
    )


def _token_name(token: Token) -> str:
    return ".".join((token.kind, *sorted(token.modifiers)))


def _fact(target: Target, trace: Trace | None) -> str:
    if trace is None:
        return "unknown"
    if target.layer == "delivery":
        return "timeout" if trace.deadline else "pass"
    if trace.deadline:
        return "unknown"
    if target.layer == "style":
        if trace.paint is None or not trace.discriminator:
            return "unknown"
        decl, use, method = trace.paint
        if use == method:
            return "unknown"
        if decl == method:
            return "method-collision"
        return "pass" if decl == use else "declaration-differs"
    if target.layer == "syntax":
        category = dict(trace.syntax).get(target.key)
        if category is None:
            return "unknown"
        return "pass" if category == target.expected else "wrong-" + category
    spans = [t for t in trace.tokens if t.start < target.end and t.end > target.start]
    if target.layer == "forbidden":
        return (
            "clear"
            if not spans
            else "overlay-"
            + ",".join(f"{_token_name(t)}@{t.start}-{t.end}" for t in spans)
        )
    if not spans:
        return "missing"
    token = spans[0]
    if len(spans) != 1 or (token.start, token.end) != (target.start, target.end):
        return "boundary-" + ",".join(
            f"{_token_name(t)}@{t.start}-{t.end}" for t in spans
        )
    if token.kind != target.expected:
        return "wrong-" + _token_name(token)
    missing = sorted(set(target.modifiers) - set(token.modifiers))
    return (
        "missing-" + ",".join(missing) + "@" + _token_name(token) if missing else "pass"
    )


def _verdict(old: str, new: str) -> str:
    if "unknown" in (old, new):
        return "inconclusive"
    if old in ("pass", "clear"):
        return "preserved" if new == old else "regressed"
    if new in ("pass", "clear"):
        return "improved"
    return "existing-failure" if old == new else "changed-failure"


def _observed(
    plan: cap.Plan, index: bytes, samples: tuple[Sample, ...]
) -> tuple[dict[str, Trace], bool]:
    try:
        evidence = tuple(item.evidence for item in samples)
        audit, events = cap.verified_observations(plan, index, evidence)
    except cap.Invalid:
        return {}, False
    traces: dict[str, Trace] = {}
    for sample, event in zip(samples, events, strict=True):
        trace = sample.trace
        if trace is None or event.status not in ("captured", "delivery-timeout"):
            continue
        if event.payload == trace.encode() and trace.deadline == (
            event.status == "delivery-timeout"
        ):
            traces[event.attempt] = trace
    return traces, audit.complete


def compare(
    plan: cap.Plan, corpus: bytes, index: bytes, samples: tuple[Sample, ...]
) -> Report:
    """A gain never cancels a loss. Keep dependent comparisons unknown on either delivery failure."""
    if plan.rubric != RUBRIC:
        raise cap.Invalid()
    fixtures = _fixtures(corpus)
    jobs = cap.schedule(plan)
    observed, complete = _observed(plan, index, samples)
    rows: list[Row] = []
    trials: dict[cap.Cell, list[tuple[str, str, str | None]]] = {}
    for left, right in zip(jobs[::2], jobs[1::2], strict=True):
        cell = left.cell
        fixture = fixtures[cell.case]
        required = _targets(fixture, cell)
        source = _source(fixture, cell)
        digest = hashlib.sha256(source).hexdigest()
        a, b = (observed.get(job.attempt) for job in (left, right))
        if a and not _valid(a, source, required):
            a = None
        if b and not _valid(b, source, required):
            b = None
        for target in required:
            old, new = _fact(target, a), _fact(target, b)
            verdict = _verdict(old, new)
            if old == new == "timeout" and a and b and a.signature != b.signature:
                verdict = "changed-failure"
            if target.layer == "delivery":
                trials.setdefault(replace(cell, replicate=1), []).append(
                    (old, new, a.signature if a else None)
                )
            delta = (
                target.layer == "style"
                and a is not None
                and b is not None
                and "unknown" not in (old, new)
                and a.paint != b.paint
            )
            rows.append(
                Row(
                    cell.case,
                    cell,
                    digest,
                    left.attempt,
                    right.attempt,
                    target.layer,
                    target.key,
                    target.start,
                    target.end,
                    ".".join((target.expected, *target.modifiers)),
                    old,
                    new,
                    verdict,
                    delta,
                )
            )
    for i, row in enumerate(rows):
        if row.layer == "delivery" and row.verdict == "improved":
            attempts = trials[replace(row.cell, replicate=1)]
            if len(attempts) < 2 or len(set(attempts)) != 1 or attempts[0][2] is None:
                rows[i] = replace(row, verdict="inconclusive")
    blocked = not complete or any(
        row.verdict not in ("preserved", "improved") for row in rows
    )
    return Report(jobs[0].plan, blocked, tuple(rows))
