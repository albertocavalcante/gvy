# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Read CI artifacts in memory with hard limits, and write NDJSON atomically.

Artifacts come from pull-request runs, including forks, so every byte is attacker-controlled. Archives are read in
memory and never extracted; entry names are only matched, never used as paths. See :func:`read_artifact`.

The next change adds the GitHub collector and CLI that feed these artifacts to the ``ci_facts`` parsers.
"""

import codecs
import io
import json
import os
import re
import struct
import sys
import tempfile
import zipfile
import zlib
from collections import Counter
from collections.abc import Callable, Iterable, Iterator, Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import cast

# Run as a script, sys.path[0] is tools/ci; the repository root makes ``tools.ci`` importable either way.
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from tools.ci import ci_facts

MAX_COMPRESSED = 50 * 1024 * 1024
# Real ``test-results`` artifacts hold about 6,000 entries (measured on 2026-12-15), so the entry limit is 20,000.
MAX_ENTRIES = 20_000
# Central directories of three real artifacts of this repository (2026-12-15), count and bytes:
# test-results-ubuntu 3,275 / 664,448; e2e-test-results 46 / 7,995; gradle-evidence-lint 8 / 792.
# The cap is 4 MiB, six times the largest, and bounds the work ``ZipFile`` does before any entry is read.
MAX_DIRECTORY = 4 * 1024 * 1024
MAX_TOTAL_BYTES = 128 * 1024 * 1024
MAX_RATIO = 200
RATIO_FLOOR = 1024 * 1024  # The ratio guard applies once an entry is larger than this.
CHUNK = 64 * 1024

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
    log: int = ci_facts.MAX_LOG  # Per ``console.log`` entry, raw bytes.
    xml: int = ci_facts.MAX_XML  # Per ``TEST-*.xml`` entry, raw bytes.
    total: int = MAX_TOTAL_BYTES  # Decoded characters over all entries read.
    ratio: int = MAX_RATIO
    ratio_floor: int = RATIO_FLOOR


DEFAULT_LIMITS = ArtifactLimits()


class _Skip(Exception):
    """One entry is unusable (its problem code is the argument); the archive is still readable."""


def _safe_name(name: str) -> bool:
    if not name or "\x00" in name:
        return False
    flat = name.replace("\\", "/")
    if flat.startswith("/") or _DRIVE.match(flat):
        return False
    return ".." not in flat.split("/")


def _entry_cap(info: zipfile.ZipInfo, limits: ArtifactLimits) -> int | None:
    """The size cap for a wanted entry, or None for entries that are never read."""
    mode = (info.external_attr >> 16) & _FILE_TYPE_MASK
    if info.is_dir() or mode == _SYMLINK or not _safe_name(info.filename):
        return None
    base = info.filename.replace("\\", "/").rsplit("/", 1)[-1]
    if base == "console.log":
        return limits.log
    return limits.xml if _JUNIT_NAME.fullmatch(base) else None


def _precheck(data: bytes, limits: ArtifactLimits) -> str | None:
    """Check size, entry count and central directory size from the end records alone.

    ``ZipFile`` parses the whole central directory before it returns, which costs seconds and hundreds of MB for a
    crafted directory, so the end record (and the zip64 records when the 32-bit fields are saturated) is read here.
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
    if 0xFFFF in (disk, cd_disk, n_disk, count) or 0xFFFFFFFF in (size, offset):
        locator = at - 20
        if locator < 0 or data[locator : locator + 4] != b"PK\x06\x07":
            return "corrupt-archive"
        end64 = struct.unpack("<4sIQI", data[locator : locator + 20])[2]
        if end64 + 56 > locator or data[end64 : end64 + 4] != b"PK\x06\x06":
            return "corrupt-archive"
        fields = struct.unpack("<4sQHHIIQQQQ", data[end64 : end64 + 56])
        disk, cd_disk, n_disk, count, size, offset = fields[4:]
        at = end64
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
    """Decode one entry incrementally; raw bytes are bounded by ``cap``, the header's size is not trusted."""
    decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
    allowed = limits.ratio * max(info.compress_size, 1)
    parts: list[str] = []
    raw = 0
    with archive.open(info) as handle:
        while chunk := handle.read(CHUNK):
            raw += len(chunk)
            if raw > cap:
                raise _Skip("entry-too-large")
            if raw > limits.ratio_floor and raw > allowed:
                raise _Skip("ratio-exceeded")
            parts.append(decoder.decode(chunk))
    parts.append(decoder.decode(b"", final=True))
    return "".join(parts)


def read_artifact(
    zip_bytes: bytes,
    *,
    limits: ArtifactLimits = DEFAULT_LIMITS,
    on_problem: Callable[[str], None] | None = None,
) -> Iterator[tuple[str, str]]:
    """Yield ``(entry_name, text)`` for ``console.log`` and ``TEST-*.xml`` entries of an in-memory zip.

    Nothing is extracted to disk and it never raises. Entries are yielded lazily, one at a time, in central
    directory order, so ``enumerate`` gives the entry index and duplicate names are all yielded. Entries with
    absolute or ``..`` names, directories, symlinks and every other file are skipped without being decompressed.
    Text is decoded as UTF-8 with replacement. Problems go to ``on_problem`` as short codes:

    * An entry over its cap (``entry-too-large``) or compression ratio (``ratio-exceeded``) is skipped and reading
      continues.
    * An archive problem (``archive-too-large``, ``too-many-entries``, ``directory-too-large``, ``total-too-large``,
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
