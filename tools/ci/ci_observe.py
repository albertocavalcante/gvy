# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Read CI artifacts in memory with hard limits, and write NDJSON atomically.

Artifacts come from pull-request runs, including forks, so every byte is attacker-controlled. Archives are read in
memory and never extracted; entry names are only matched, never used as paths. See :func:`read_artifact`.

The next change adds the GitHub collector and CLI that feed these artifacts to the ``ci_facts`` parsers.
"""

import io
import json
import os
import re
import tempfile
import zipfile
import zlib
from collections import Counter
from collections.abc import Callable, Iterable, Iterator, Mapping
from dataclasses import dataclass
from pathlib import Path

# Real ``test-results`` artifacts hold about 6,000 entries (measured on 2026-12-15), so the entry limit is 20,000.
MAX_COMPRESSED = 50 * 1024 * 1024
MAX_ENTRIES = 20_000
MAX_ENTRY_BYTES = 64 * 1024 * 1024
MAX_TOTAL_BYTES = 128 * 1024 * 1024
MAX_RATIO = 200
RATIO_FLOOR = 1024 * 1024  # The ratio guard applies once an entry is larger than this.
CHUNK = 64 * 1024

_JUNIT_NAME = re.compile(r"^TEST-.+\.xml$")
_DRIVE = re.compile(r"^[A-Za-z]:")
_SYMLINK = 0o120000
_FILE_TYPE_MASK = 0o170000


@dataclass(frozen=True)
class ArtifactLimits:
    compressed: int = MAX_COMPRESSED
    entries: int = MAX_ENTRIES
    entry: int = MAX_ENTRY_BYTES
    total: int = MAX_TOTAL_BYTES
    ratio: int = MAX_RATIO
    ratio_floor: int = RATIO_FLOOR


DEFAULT_LIMITS = ArtifactLimits()


def _safe_name(name: str) -> bool:
    if not name or "\x00" in name:
        return False
    flat = name.replace("\\", "/")
    if flat.startswith("/") or _DRIVE.match(flat):
        return False
    return ".." not in flat.split("/")


def _wanted(name: str) -> bool:
    base = name.replace("\\", "/").rsplit("/", 1)[-1]
    return base == "console.log" or _JUNIT_NAME.fullmatch(base) is not None


def _bounded_read(
    archive: zipfile.ZipFile, info: zipfile.ZipInfo, limits: ArtifactLimits
) -> bytes | str:
    """Read one entry in chunks; returns its bytes or a problem code. The header's size is not trusted."""
    allowed_ratio = limits.ratio * max(info.compress_size, 1)
    parts: list[bytes] = []
    read = 0
    with archive.open(info) as handle:
        while chunk := handle.read(CHUNK):
            read += len(chunk)
            if read > limits.entry:
                return "entry-too-large"
            if read > limits.ratio_floor and read > allowed_ratio:
                return "ratio-exceeded"
            parts.append(chunk)
    return b"".join(parts)


def read_artifact(
    zip_bytes: bytes,
    *,
    limits: ArtifactLimits = DEFAULT_LIMITS,
    on_problem: Callable[[str], None] | None = None,
) -> Iterator[tuple[str, str]]:
    """Yield ``(entry_name, text)`` for ``console.log`` and ``TEST-*.xml`` entries of an in-memory zip.

    Nothing is extracted to disk. Entries with absolute or ``..`` names, directories and symlinks are skipped. A
    corrupt or over-limit archive yields nothing and reports exactly one problem code to ``on_problem``; it never
    raises. All entries are read before the first is yielded so a bad archive cannot be half-consumed. An entry whose
    real size exceeds its declared size surfaces as ``corrupt-archive`` (zipfile stops at the declared size and the
    CRC check fails).
    """
    problem, found = _read_all(zip_bytes, limits)
    if problem is not None:
        if on_problem is not None:
            on_problem(problem)
        return
    yield from found


def _read_all(
    zip_bytes: bytes, limits: ArtifactLimits
) -> tuple[str | None, list[tuple[str, str]]]:
    if len(zip_bytes) > limits.compressed:
        return "archive-too-large", []
    try:
        with zipfile.ZipFile(io.BytesIO(zip_bytes)) as archive:
            infos = archive.infolist()
            if len(infos) > limits.entries:
                return "too-many-entries", []
            found: list[tuple[str, str]] = []
            total = 0
            for info in infos:
                mode = (info.external_attr >> 16) & _FILE_TYPE_MASK
                if info.is_dir() or mode == _SYMLINK or not _safe_name(info.filename):
                    continue
                if not _wanted(info.filename):
                    continue
                data = _bounded_read(archive, info, limits)
                if isinstance(data, str):
                    return data, []
                total += len(data)
                if total > limits.total:
                    return "total-too-large", []
                found.append((info.filename, data.decode("utf-8", "replace")))
            return None, found
    except (
        zipfile.BadZipFile,
        zlib.error,
        EOFError,
        RuntimeError,
        NotImplementedError,
    ):
        return "corrupt-archive", []
    except (OSError, ValueError, OverflowError):
        return "corrupt-archive", []


def write_ndjson(path: Path, records: Iterable[Mapping[str, object]]) -> Counter[str]:
    """Write one JSON object per line atomically: a temporary file in the same directory, then ``os.replace``."""
    counts: Counter[str] = Counter()
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            for record in records:
                _ = handle.write(json.dumps(record, ensure_ascii=False) + "\n")
                counts[str(record.get("kind"))] += 1
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_name, path)
    except BaseException:
        Path(tmp_name).unlink(missing_ok=True)
        raise
    return counts
