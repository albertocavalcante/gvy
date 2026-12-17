# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Paired Groovy highlighting capture receipts. Only the final section touches the filesystem."""

from __future__ import annotations

import hashlib
import json
import os
import re
import tempfile
import time
from collections.abc import Callable
from contextlib import suppress
from dataclasses import asdict, dataclass, field, replace
from pathlib import Path

# Independently reviewed fixture bytes. A case ID and version select one source in this inventory.
CORPUS_SHA256 = "fbee329ee0d977b9d68a2debeb87dbe19b420ccc3cf9483137596db9266180f6"
CASES = ("Edit", "Invoice", "Labels", "Pattern", "Query", "Safety", "Status")
MAX_CELLS = 4096
MAX_BYTES = 4 * 1024 * 1024
MAX_TOTAL = 64 * 1024 * 1024
MAX_TIME = 86_400_000_000_000


class Invalid(ValueError):
    """Never include an observation, unknown key or supplied path in a validation error."""

    def __init__(self) -> None:
        super().__init__("invalid highlight evidence")


def _require(condition: bool) -> None:
    if not condition:
        raise Invalid()


def _hex(value: object, length: int = 64) -> None:
    _require(
        isinstance(value, str)
        and len(value) == length
        and re.fullmatch("[0-9a-f]+", value) is not None
    )


def _encode(value: object) -> bytes:
    return json.dumps(
        value, sort_keys=True, separators=(",", ":"), allow_nan=False
    ).encode("ascii")


def _hash(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


@dataclass(frozen=True)
class Build:
    revision: str
    tree: str
    artifact: str

    def validate(self) -> None:
        _hex(self.revision, 40)
        _hex(self.tree, 40)
        _hex(self.artifact)


@dataclass(frozen=True)
class Cell:
    case: str
    version: int
    variant: str
    stage: str
    theme: str | None
    profile: str
    replicate: int

    def validate(self) -> None:
        _require(
            self.case in CASES
            and type(self.version) is int
            and 1 <= self.version <= (3 if self.case == "Edit" else 1)
        )
        _require(type(self.replicate) is int and 1 <= self.replicate <= 1000)
        _hex(self.profile)
        if self.stage == "syntax":
            _require(self.variant in ("A", "B") and self.theme is None)
        elif self.variant == "lsp":
            _require(self.theme is None and self.stage in ("first", "settled"))
        else:
            _hex(self.theme)
            _require(
                self.variant in ("A", "B", "C", "D", "E", "F", "live")
                and self.stage in ("first", "settled")
            )
            _require(self.variant not in ("A", "B") or self.stage == "settled")


@dataclass(frozen=True)
class Plan:
    nonce: str
    base: Build
    candidate: Build
    rubric: str
    tools: str
    cells: tuple[Cell, ...]


@dataclass(frozen=True)
class Job:
    plan: str
    side: str
    build: Build
    cell: Cell
    tools: str
    parent: str | None = None

    @property
    def context(self) -> str:
        return context_digest(self.build, self.cell, self.tools)

    @property
    def attempt(self) -> str:
        return _hash(_encode([self.plan, self.side, self.context, self.parent]))

    def retry(self) -> Job:
        _require(self.parent is None)
        return replace(self, parent=self.attempt)


def context_digest(build: Build, cell: Cell, tools: str) -> str:
    """The observer computes this from actual identities, independently of the expected job."""
    build.validate()
    cell.validate()
    _hex(tools)
    return _hash(_encode([CORPUS_SHA256, asdict(build), asdict(cell), tools]))


def _plan_bytes(plan: Plan) -> bytes:
    _hex(plan.nonce, 32)
    _hex(plan.tools)
    _hex(plan.rubric)
    plan.base.validate()
    plan.candidate.validate()
    _require(type(plan.cells) is tuple and 0 < len(plan.cells) <= MAX_CELLS)
    for cell in plan.cells:
        cell.validate()
    _require(len(set(plan.cells)) == len(plan.cells))
    return _encode({"version": 1, "corpus": CORPUS_SHA256, "inputs": asdict(plan)})


def schedule(plan: Plan) -> tuple[Job, ...]:
    fingerprint = _hash(_plan_bytes(plan))
    return tuple(
        Job(fingerprint, side, build, cell, plan.tools)
        for cell in plan.cells
        for side, build in (("base", plan.base), ("candidate", plan.candidate))
    )


@dataclass(frozen=True)
class Observation:
    attempt: str
    context: str
    status: str
    payload: bytes = field(repr=False)


@dataclass(frozen=True)
class Evidence:
    receipt: bytes = field(repr=False)
    payload: bytes = field(repr=False)


def seal(job: Job, observation: Observation, start: int, end: int) -> Evidence:
    """Times are monotonic nanoseconds from the same run origin. A payload stays private."""
    _require(type(start) is int and type(end) is int and 0 <= start <= end <= MAX_TIME)
    _require(observation.attempt == job.attempt and observation.context == job.context)
    _require(
        observation.status
        in (
            "captured",
            "delivery-timeout",
            "runner-lost",
            "cancelled",
            "interrupted",
            "observer-error",
        )
    )
    data = observation.payload
    _require(type(data) is bytes and len(data) <= MAX_BYTES)
    _require(bool(data) == (observation.status in ("captured", "delivery-timeout")))
    metadata = {
        "version": 1,
        "plan": job.plan,
        "attempt": job.attempt,
        "parent": job.parent,
        "context": job.context,
        "start": start,
        "end": end,
        "status": observation.status,
        "size": len(data),
        "sha256": _hash(data),
    }
    return Evidence(_encode(metadata), data)


@dataclass(frozen=True)
class _Entry:
    attempt: str
    context: str
    start: int
    end: int
    status: str


def _decode(raw: bytes, parse: Callable[[str], object] = json.loads) -> _Entry:
    _require(type(raw) is bytes and 0 < len(raw) <= 1024)
    with suppress(ValueError, RecursionError):
        return _entry(parse(raw.decode("ascii")))
    raise Invalid()


def _entry(value: object) -> _Entry:
    match value:
        case {
            "attempt": str(attempt),
            "context": str(context),
            "start": int(start),
            "end": int(end),
            "status": str(status),
        }:
            return _Entry(attempt, context, start, end, status)
        case _:
            raise Invalid()


@dataclass(frozen=True)
class Audit:
    complete: bool
    attempts: tuple[str, ...]
    blocked: tuple[str, ...]


def _audit(plan: Plan, rows: tuple[Evidence, ...]) -> Audit:
    """Reconstruct every expected byte. A diagnostic retry cannot replace its original."""
    _require(type(rows) is tuple and 0 < len(rows) <= 4 * MAX_CELLS)
    scheduled = schedule(plan)
    primary = {job.attempt: job for job in scheduled}
    retries = {job.attempt: job for job in (original.retry() for original in scheduled)}
    seen: dict[str, _Entry] = {}
    total = 0
    for row in rows:
        entry = _decode(row.receipt)
        job = primary.get(entry.attempt) or retries.get(entry.attempt)
        if job is None or entry.attempt in seen:
            raise Invalid()
        expected = seal(
            job,
            Observation(entry.attempt, entry.context, entry.status, row.payload),
            entry.start,
            entry.end,
        )
        # Canonical byte equality also rejects duplicate keys, foreign fields and altered hashes.
        _require(row.receipt == expected.receipt)
        total += len(row.payload)
        _require(total <= MAX_TOTAL)
        seen[entry.attempt] = entry
    _require(primary.keys() <= seen.keys())
    for attempt in seen.keys() - primary.keys():
        parent = retries[attempt].parent
        if (
            parent is None
            or seen[parent].status != "runner-lost"
            or seen[parent].end > seen[attempt].start
        ):
            raise Invalid()
    blocked = tuple(
        sorted(key for key, row in seen.items() if row.status != "captured")
    )
    return Audit(not blocked, tuple(sorted(seen)), blocked)


def _index(plan: Plan, rows: tuple[Evidence, ...], result: Audit) -> bytes:
    return _encode(
        {
            "version": 1,
            "plan": _hash(_plan_bytes(plan)),
            "state": "captured" if result.complete else "incomplete",
            "receipts": sorted(_hash(row.receipt) for row in rows),
        }
    )


def terminal_index(plan: Plan, rows: tuple[Evidence, ...]) -> bytes:
    """For the trusted controller only. An index describes coverage, not execution authenticity."""
    return _index(plan, rows, _audit(plan, rows))


def verify(plan: Plan, index: bytes, rows: tuple[Evidence, ...]) -> Audit:
    """Require the terminal index even when the last individual receipt looks complete."""
    _require(type(index) is bytes and 0 < len(index) <= 2 * 1024 * 1024)
    result = _audit(plan, rows)
    _require(index == _index(plan, rows, result))
    return result


def _publish(destination: Path, data: bytes) -> None:
    with tempfile.NamedTemporaryFile(
        dir=destination.parent, suffix=".tmp", delete=False
    ) as stream:
        temporary = Path(stream.name)
        try:
            _require(stream.write(data) == len(data))
            stream.flush()
            os.fsync(stream.fileno())
            stream.close()
            os.replace(temporary, destination)
        finally:
            temporary.unlink(missing_ok=True)


def _private_directory(root: Path, nonce: str) -> Path:
    _require(
        os.name == "posix"
        and root.is_absolute()
        and root == root.resolve(strict=True)
        and root.is_dir()
    )
    _require(root.stat().st_uid == os.geteuid() and root.stat().st_mode & 0o077 == 0)
    _require(
        not any(os.path.lexists(parent / ".git") for parent in (root, *root.parents))
    )
    folder = root / f"highlight-{nonce}"
    folder.mkdir(mode=0o700)
    return folder


def record(plan: Plan, root: Path, observe: Callable[[Job], Observation]) -> Path:
    """Commit a private run index last. A killed worker cannot produce a successful terminal index."""
    # Raise outside the handler so even __context__ cannot expose a private observer error.
    with suppress(Exception):
        return _record(plan, root, observe)
    raise Invalid()


def _record(plan: Plan, root: Path, observe: Callable[[Job], Observation]) -> Path:
    jobs = schedule(plan)
    folder = _private_directory(root, plan.nonce)
    origin = time.monotonic_ns()
    _publish(folder / "plan.json", _plan_bytes(plan))
    index = folder / "index.json"
    _publish(
        index, _encode({"version": 1, "plan": jobs[0].plan, "state": "incomplete"})
    )
    rows: list[Evidence] = []
    total = 0
    for job in jobs:
        attempt = folder / job.attempt
        attempt.mkdir(mode=0o700)
        receipt = attempt / "receipt.json"
        start = time.monotonic_ns() - origin
        failed = Observation(job.attempt, job.context, "interrupted", b"")
        _publish(receipt, seal(job, failed, start, start).receipt)
        observation = observe(job)
        result = seal(job, observation, start, time.monotonic_ns() - origin)
        total += len(result.payload)
        _require(total <= MAX_TOTAL)
        if result.payload:
            _publish(attempt / "payload", result.payload)
        _publish(receipt, result.receipt)
        rows.append(result)
    sealed = tuple(rows)
    _publish(index, terminal_index(plan, sealed))
    return folder


def verified_observations(
    plan: Plan, index: bytes, rows: tuple[Evidence, ...]
) -> tuple[Audit, tuple[Observation, ...]]:
    """Expose status and payload together in input order only after whole-run verification."""
    result = verify(plan, index, rows)
    events: list[Observation] = []
    for row in rows:
        entry = _decode(row.receipt)
        events.append(
            Observation(entry.attempt, entry.context, entry.status, row.payload)
        )
    return result, tuple(events)
