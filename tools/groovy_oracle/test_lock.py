# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

import hashlib
import io
import json
import os
import tempfile
import unittest
import urllib.request
from collections.abc import Iterator
from email.message import Message
from pathlib import Path
from typing import cast, final
from unittest import mock

from tools.groovy_oracle import lock

JAR = b"not really a jar"


def entry(data: bytes = JAR, **overrides: object) -> dict[str, object]:
    base: dict[str, object] = {
        "line": "3.0",
        "group": "org.codehaus.groovy",
        "artifact": "groovy",
        "version": "3.0.25",
        "sha256": hashlib.sha256(data).hexdigest(),
        "size": len(data),
        "central_sha1": hashlib.sha1(data, usedforsecurity=False).hexdigest(),
        "central_sha256": None,
    }
    base.update(overrides)
    return base


def lock_text(*entries: dict[str, object]) -> str:
    return json.dumps({"schema": 1, "artifacts": list(entries)})


class ParseLockTest(unittest.TestCase):
    def test_roundtrip(self) -> None:
        artifacts = lock.parse_lock(lock_text(entry()))
        self.assertEqual(lock.parse_lock(lock.render_lock(artifacts)), artifacts)
        self.assertEqual(artifacts[0].coordinate, "org.codehaus.groovy:groovy:3.0.25")
        self.assertEqual(
            artifacts[0].url,
            "https://repo1.maven.org/maven2/org/codehaus/groovy/groovy/3.0.25/groovy-3.0.25.jar",
        )

    def test_rejects_bad_hash_duplicate_line_and_schema(self) -> None:
        with self.assertRaises(lock.LockError):
            _ = lock.parse_lock(lock_text(entry(sha256="ABC")))
        with self.assertRaises(lock.LockError):
            _ = lock.parse_lock(lock_text(entry(), entry()))
        with self.assertRaises(lock.LockError):
            _ = lock.parse_lock(json.dumps({"schema": 2, "artifacts": [entry()]}))
        with self.assertRaises(lock.LockError):
            _ = lock.parse_lock("{")

    def test_rejects_oversized_or_non_integer_size(self) -> None:
        for size in (0, lock.MAX_JAR_BYTES + 1, True, "5"):
            with self.subTest(size=size), self.assertRaises(lock.LockError):
                _ = lock.parse_lock(lock_text(entry(size=size)))


ARTIFACT = lock.parse_lock(lock_text(entry()))[0]


class FetchTest(unittest.TestCase):
    def new_cache(self) -> Path:
        return Path(self.enterContext(tempfile.TemporaryDirectory())) / "cache"

    def serve(self, data: bytes) -> tuple[lock.Download, list[str]]:
        calls: list[str] = []

        def download(url: str) -> Iterator[bytes]:
            calls.append(url)
            yield data[:5]
            yield data[5:]

        return download, calls

    def test_downloads_verifies_and_reuses_cache(self) -> None:
        cache = self.new_cache()
        download, calls = self.serve(JAR)
        path = lock.fetch(ARTIFACT, cache, download)
        self.assertEqual(path.read_bytes(), JAR)
        _ = lock.fetch(ARTIFACT, cache, download)
        self.assertEqual(len(calls), 1)

    def test_refuses_mismatch_and_leaves_cache_empty(self) -> None:
        cache = self.new_cache()
        download, _ = self.serve(b"x" * len(JAR))
        with self.assertRaises(lock.LockError):
            _ = lock.fetch(ARTIFACT, cache, download)
        self.assertEqual([p.name for p in cache.iterdir()], [])

    def test_replaces_corrupt_cache_entry(self) -> None:
        cache = self.new_cache()
        cache.mkdir()
        _ = (cache / ARTIFACT.file_name).write_bytes(b"corrupt")
        download, calls = self.serve(JAR)
        self.assertEqual(lock.fetch(ARTIFACT, cache, download).read_bytes(), JAR)
        self.assertEqual(len(calls), 1)

    def test_download_limit(self) -> None:
        cache = self.new_cache()

        def huge(_url: str) -> Iterator[bytes]:
            for _ in range(lock.MAX_JAR_BYTES // lock.CHUNK + 2):
                yield b"\0" * lock.CHUNK

        with self.assertRaises(lock.LockError):
            _ = lock.fetch(ARTIFACT, cache, huge)

    def test_default_downloader_refuses_other_origins(self) -> None:
        with self.assertRaises(lock.LockError):
            _ = next(lock.http_download("https://example.invalid/groovy.jar"))


class BuildEntryTest(unittest.TestCase):
    def build(self, sha1: str | None, sha256: str | None) -> lock.Artifact:
        def download(url: str) -> Iterator[bytes]:
            if url.endswith(".jar"):
                yield JAR
            elif url.endswith(".sha1") and sha1 is not None:
                yield (sha1 + "\n").encode()
            elif url.endswith(".sha256") and sha256 is not None:
                yield sha256.encode()
            else:
                raise OSError("404")

        with tempfile.TemporaryDirectory() as tmp:
            return lock.build_entry(
                "3.0", "org.codehaus.groovy", "groovy", "3.0.25", Path(tmp), download
            )

    def test_cross_checks_published_checksums(self) -> None:
        good1 = hashlib.sha1(JAR, usedforsecurity=False).hexdigest()
        good256 = hashlib.sha256(JAR).hexdigest()
        self.assertEqual(self.build(good1, good256).central_sha256, good256)
        self.assertIsNone(self.build(good1, None).central_sha256)
        with self.assertRaises(lock.LockError):
            _ = self.build("0" * 40, good256)
        with self.assertRaises(lock.LockError):
            _ = self.build(good1, "0" * 64)
        with self.assertRaises(lock.LockError):
            _ = self.build(None, good256)


class DownloadPolicyTest(unittest.TestCase):
    def hop(self, location: str, base: str = lock.CENTRAL + "/a/b.jar") -> None:
        headers = Message()
        headers["Location"] = location
        request = urllib.request.Request(base)
        lock.RedirectGuard().http_error_302(
            request, io.BytesIO(), 302, "Found", headers
        )

    def test_redirects_stay_inside_central(self) -> None:
        self.hop(lock.CENTRAL + "/c/d.jar")
        self.hop("/maven2/c/d.jar", base="https://repo1.maven.org/maven2/a/b.jar")
        for target in (
            "https://evil.example/maven2/a.jar",
            "http://repo1.maven.org/maven2/a.jar",
            "https://repo1.maven.org.evil.example/maven2/a.jar",
            "https://repo1.maven.org/other/a.jar",
            "",
        ):
            with self.subTest(target=target), self.assertRaises(lock.LockError):
                self.hop(target)

    def test_guard_handles_every_redirect_status_and_runs_first(self) -> None:
        guard = lock.RedirectGuard()
        for name in ("301", "302", "303", "307", "308"):
            self.assertTrue(hasattr(guard, f"http_error_{name}"), name)
        default = urllib.request.HTTPRedirectHandler()
        self.assertLess(guard.handler_order, default.handler_order)

    def test_opener_ignores_proxy_environment(self) -> None:
        seen: list[str] = []

        class FakeResponse(io.BytesIO):
            code: int = 200
            msg: str = "OK"

            def info(self) -> Message:
                return Message()

        @final
        class FakeHttps(urllib.request.BaseHandler):
            handler_order = 400  # before the real HTTPS handler

            def https_open(self, req: urllib.request.Request) -> FakeResponse:
                seen.append(req.host)
                return FakeResponse(b"ok")

        with mock.patch.dict(
            os.environ,
            {"HTTPS_PROXY": "http://127.0.0.1:9", "https_proxy": "http://127.0.0.1:9"},
        ):
            plain = urllib.request.build_opener(FakeHttps())
            guarded = lock.central_opener([FakeHttps()])
            url = lock.CENTRAL + "/a/b.jar"
            _ = cast("object", plain.open(url))
            _ = cast("object", guarded.open(url))
        self.assertEqual(seen, ["127.0.0.1:9", "repo1.maven.org"])


class BuildEntryCacheTest(unittest.TestCase):
    def test_failed_cross_check_leaves_cache_empty(self) -> None:
        def download(url: str) -> Iterator[bytes]:
            if url.endswith(".jar"):
                yield JAR
            elif url.endswith(".sha1"):
                yield b"0" * 40
            else:
                raise OSError("404")

        with tempfile.TemporaryDirectory() as tmp:
            cache = Path(tmp)
            with self.assertRaises(lock.LockError):
                _ = lock.build_entry("3.0", "g", "a", "1", cache, download)
            self.assertEqual(list(cache.iterdir()), [])


class CacheDirTest(unittest.TestCase):
    def test_xdg_and_home(self) -> None:
        self.assertEqual(
            lock.cache_dir({"XDG_CACHE_HOME": "/x"}), Path("/x/gvy/groovy-oracle")
        )
        self.assertEqual(
            lock.cache_dir({}), Path.home() / ".cache" / "gvy" / "groovy-oracle"
        )
