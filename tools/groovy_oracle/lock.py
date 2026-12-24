# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Pinned Groovy core jars: lock model, SHA-256 verification and a verified download cache."""

from __future__ import annotations

import hashlib
import json
import os
import tempfile
import urllib.request
from collections.abc import Callable, Iterator, Sequence
from dataclasses import dataclass
from email.message import Message
from http.client import HTTPResponse
from pathlib import Path
from typing import IO, cast, final
from urllib.parse import urljoin

from tools.groovy_oracle import jsonish

CENTRAL = "https://repo1.maven.org/maven2"
MAX_JAR_BYTES = 64 * 1024 * 1024
CHUNK = 1024 * 1024
LOCK_SCHEMA = 1

Download = Callable[[str], Iterator[bytes]]


class LockError(Exception):
    """A lock file is malformed, or an artifact does not match it."""


@dataclass(frozen=True)
class Artifact:
    line: str
    group: str
    artifact: str
    version: str
    sha256: str
    size: int
    central_sha1: str
    central_sha256: str | None

    @property
    def url(self) -> str:
        return f"{CENTRAL}/{self.group.replace('.', '/')}/{self.artifact}/{self.version}/{self.file_name}"

    @property
    def file_name(self) -> str:
        return f"{self.artifact}-{self.version}.jar"

    @property
    def coordinate(self) -> str:
        return f"{self.group}:{self.artifact}:{self.version}"


def cache_dir(environ: dict[str, str] | None = None) -> Path:
    env = os.environ if environ is None else environ
    base = env.get("XDG_CACHE_HOME") or str(Path.home() / ".cache")
    return Path(base) / "gvy" / "groovy-oracle"


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(CHUNK):
            digest.update(chunk)
    return digest.hexdigest()


def _table(value: object, where: str) -> dict[str, object]:
    try:
        return jsonish.table(value, where)
    except jsonish.ShapeError as error:
        raise LockError(str(error)) from error


def _text(entry: dict[str, object], key: str) -> str:
    value = entry.get(key)
    if not isinstance(value, str) or not value:
        raise LockError(f"lock entry needs a non-empty string {key!r}")
    return value


def _hex(entry: dict[str, object], key: str, length: int) -> str:
    value = _text(entry, key)
    if len(value) != length or any(ch not in "0123456789abcdef" for ch in value):
        raise LockError(f"lock entry {key!r} must be {length} lowercase hex characters")
    return value


def _entry(raw: object) -> Artifact:
    entry = _table(raw, "lock artifact")
    line = _text(entry, "line")
    size = entry.get("size")
    if (
        not isinstance(size, int)
        or isinstance(size, bool)
        or not 0 < size <= MAX_JAR_BYTES
    ):
        raise LockError(
            f"lock entry {line} needs a positive 'size' within {MAX_JAR_BYTES} bytes"
        )
    return Artifact(
        line=line,
        group=_text(entry, "group"),
        artifact=_text(entry, "artifact"),
        version=_text(entry, "version"),
        sha256=_hex(entry, "sha256", 64),
        size=size,
        central_sha1=_hex(entry, "central_sha1", 40),
        central_sha256=None
        if entry.get("central_sha256") is None
        else _hex(entry, "central_sha256", 64),
    )


def parse_lock(text: str) -> list[Artifact]:
    """Parse and validate lock.json; one entry per release line, in order."""
    try:
        parsed = jsonish.loads(text)
    except json.JSONDecodeError as error:
        raise LockError(f"lock is not valid JSON: {error}") from error
    document = _table(parsed, "lock")
    if document.get("schema") != LOCK_SCHEMA:
        raise LockError(f"lock schema must be {LOCK_SCHEMA}")
    try:
        entries = jsonish.array(document.get("artifacts"), "lock artifacts")
    except jsonish.ShapeError as error:
        raise LockError(str(error)) from error
    if not entries:
        raise LockError("lock needs a non-empty 'artifacts' list")
    result = [_entry(raw) for raw in entries]
    lines = [a.line for a in result]
    if len(set(lines)) != len(lines):
        raise LockError("duplicate release line in lock")
    return result


def render_lock(artifacts: list[Artifact]) -> str:
    entries = [
        {
            "line": a.line,
            "group": a.group,
            "artifact": a.artifact,
            "version": a.version,
            "sha256": a.sha256,
            "size": a.size,
            "central_sha1": a.central_sha1,
            "central_sha256": a.central_sha256,
        }
        for a in artifacts
    ]
    return json.dumps({"schema": LOCK_SCHEMA, "artifacts": entries}, indent=2) + "\n"


def verify_jar(path: Path, artifact: Artifact) -> None:
    """Refuse a file whose size or SHA-256 differs from the lock."""
    if path.stat().st_size != artifact.size:
        raise LockError(
            f"{artifact.coordinate}: size {path.stat().st_size} differs from locked {artifact.size}"
        )
    actual = sha256_of(path)
    if actual != artifact.sha256:
        raise LockError(
            f"{artifact.coordinate}: sha256 {actual} differs from locked {artifact.sha256}"
        )


@final
class RedirectGuard(urllib.request.BaseHandler):
    """Refuses any redirect hop that does not stay under the Central prefix; runs before the default handler."""

    handler_order = 100

    def http_error_301(
        self,
        req: urllib.request.Request,
        _fp: IO[bytes],
        _code: int,
        _msg: str,
        headers: Message,
    ) -> None:
        location = headers.get("Location") or headers.get("uri") or ""
        target = urljoin(req.full_url, location) if location else ""
        if not target.startswith(CENTRAL + "/"):
            raise LockError(f"refusing redirect from {req.full_url} to {target}")

    http_error_302 = http_error_303 = http_error_307 = http_error_308 = http_error_301


def central_opener(
    extra: Sequence[urllib.request.BaseHandler] = (),
) -> urllib.request.OpenerDirector:
    """An opener that ignores proxy environment variables and follows redirects only inside Central."""
    return urllib.request.build_opener(
        urllib.request.ProxyHandler({}), RedirectGuard(), *extra
    )


def http_download(url: str) -> Iterator[bytes]:
    if not url.startswith(CENTRAL + "/"):
        raise LockError(f"refusing to download outside Maven Central: {url}")
    request = urllib.request.Request(url, headers={"User-Agent": "gvy-groovy-oracle"})
    opened = cast("HTTPResponse", central_opener().open(request, timeout=120))
    with opened as response:
        while chunk := response.read(CHUNK):
            yield chunk


def download_to(path: Path, url: str, download: Download) -> None:
    """Stream url into path, bounded by MAX_JAR_BYTES."""
    size = 0
    with path.open("wb") as out:
        for chunk in download(url):
            size += len(chunk)
            if size > MAX_JAR_BYTES:
                raise LockError(f"{url} exceeds {MAX_JAR_BYTES} bytes")
            _ = out.write(chunk)


def jar_path(artifact: Artifact, cache: Path) -> Path:
    return cache / artifact.file_name


def fetch(artifact: Artifact, cache: Path, download: Download = http_download) -> Path:
    """Return the verified cached jar, downloading it first when absent or corrupt."""
    destination = jar_path(artifact, cache)
    if destination.is_file():
        try:
            verify_jar(destination, artifact)
            return destination
        except LockError:
            destination.unlink()
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=cache, prefix=".partial-") as scratch:
        partial = Path(scratch) / artifact.file_name
        download_to(partial, artifact.url, download)
        verify_jar(partial, artifact)  # raises before anything lands in the cache
        _ = partial.replace(destination)
    return destination


def _checksum_text(url: str, download: Download) -> str | None:
    try:
        raw = b"".join(download(url)).decode("ascii", "replace").strip()
    except OSError:
        return None
    return raw.split()[0].lower() if raw else None


def build_entry(
    line: str,
    group: str,
    artifact: str,
    version: str,
    cache: Path,
    download: Download = http_download,
) -> Artifact:
    """Download a jar, hash it, and cross-check Maven Central's published checksums where present."""
    draft = Artifact(line, group, artifact, version, "0" * 64, 1, "0" * 40, None)
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=cache, prefix=".lock-") as scratch:
        partial = Path(scratch) / draft.file_name
        download_to(partial, draft.url, download)
        sha256 = sha256_of(partial)
        sha1 = hashlib.sha1(partial.read_bytes(), usedforsecurity=False).hexdigest()
        published_sha1 = _checksum_text(draft.url + ".sha1", download)
        if published_sha1 != sha1:
            raise LockError(
                f"{draft.coordinate}: Central sha1 {published_sha1} differs from downloaded {sha1}"
            )
        published_sha256 = _checksum_text(draft.url + ".sha256", download)
        if published_sha256 is not None and published_sha256 != sha256:
            raise LockError(
                f"{draft.coordinate}: Central sha256 {published_sha256} differs from downloaded {sha256}"
            )
        size = partial.stat().st_size
        _ = partial.replace(
            jar_path(draft, cache)
        )  # only after both cross-checks passed
    return Artifact(
        line, group, artifact, version, sha256, size, sha1, published_sha256
    )
