# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for in-memory artifact reading and the NDJSON writer: no network, no real time."""

import io
import json
import tempfile
import unittest
import zipfile
from collections import Counter
from collections.abc import Iterator, Mapping
from pathlib import Path

from tools.ci import ci_observe
from tools.ci.ci_observe import ArtifactLimits

SMALL = ArtifactLimits(
    compressed=10_000,
    entries=5,
    entry=2_000,
    total=3_000,
    ratio=20,
    ratio_floor=500,
)


def make_zip(
    entries: Mapping[str, str | bytes], *, symlink: str | None = None
) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, data in entries.items():
            archive.writestr(name, data)
        if symlink is not None:
            info = zipfile.ZipInfo(symlink)
            info.external_attr = 0o120777 << 16
            archive.writestr(info, "console.log")
    return buffer.getvalue()


def read(
    data: bytes, limits: ArtifactLimits = ci_observe.DEFAULT_LIMITS
) -> tuple[list[tuple[str, str]], list[str]]:
    problems: list[str] = []
    found = list(
        ci_observe.read_artifact(data, limits=limits, on_problem=problems.append)
    )
    return found, problems


class ReadArtifactTest(unittest.TestCase):
    def test_selects_only_logs_and_junit_xml(self) -> None:
        data = make_zip(
            {
                "a/console.log": "log",
                "a/TEST-x.xml": "<x/>",
                "a/test-x.xml": "no",
                "a/other.xml": "no",
                "console.log.txt": "no",
            }
        )
        found, problems = read(data)
        self.assertEqual(
            sorted(name for name, _ in found), ["a/TEST-x.xml", "a/console.log"]
        )
        self.assertEqual(problems, [])

    def test_unsafe_names_directories_and_symlinks_are_skipped(self) -> None:
        data = make_zip(
            {
                "../console.log": "x",
                "/abs/console.log": "x",
                "a/../b/TEST-1.xml": "x",
                "C:/console.log": "x",
                "..\\console.log": "x",
                "dir/": "",
                "ok/console.log": "fine",
            },
            symlink="link/console.log",
        )
        found, problems = read(data)
        self.assertEqual(found, [("ok/console.log", "fine")])
        self.assertEqual(problems, [])

    def test_too_many_entries(self) -> None:
        data = make_zip({f"d{n}/console.log": "x" for n in range(SMALL.entries + 1)})
        self.assertEqual(read(data, SMALL), ([], ["too-many-entries"]))

    def test_compression_bomb(self) -> None:
        data = make_zip({"console.log": "\x00" * 1_900})
        self.assertLess(len(data), 200)
        self.assertEqual(read(data, SMALL), ([], ["ratio-exceeded"]))

    def test_real_size_beyond_declared_size(self) -> None:
        data = bytearray(make_zip({"console.log": "line\n" * 400}))
        # Corrupt the declared uncompressed size in both headers to a small value.
        for marker, offset in ((b"PK\x03\x04", 22), (b"PK\x01\x02", 24)):
            at = data.find(marker)
            self.assertGreaterEqual(at, 0)
            data[at + offset : at + offset + 4] = (10).to_bytes(4, "little")
        limits = ArtifactLimits(entry=1_000, ratio=10_000, ratio_floor=10_000)
        found, problems = read(bytes(data), limits)
        self.assertEqual(found, [])
        self.assertEqual(
            len(problems), 1
        )  # zipfile stops at the declared size and fails the CRC.
        # The entry limit itself is enforced on bytes actually read, not on the header.
        honest = make_zip({"console.log": "line\n" * 400})
        self.assertEqual(read(honest, limits), ([], ["entry-too-large"]))

    def test_total_limit(self) -> None:
        entries = {f"{n}/console.log": f"{n}" * 1_500 for n in range(3)}
        limits = ArtifactLimits(entry=2_000, total=3_000, ratio=10_000)
        self.assertEqual(read(make_zip(entries), limits), ([], ["total-too-large"]))

    def test_compressed_limit(self) -> None:
        limits = ArtifactLimits(compressed=10)
        self.assertEqual(
            read(make_zip({"console.log": "x"}), limits), ([], ["archive-too-large"])
        )

    def test_corrupt_bytes_never_raise(self) -> None:
        good = make_zip({"console.log": "hello " * 100})
        for blob in (b"", b"PK\x03\x04junk", good[: len(good) // 2], good[:-30]):
            self.assertEqual(read(blob), ([], ["corrupt-archive"]), blob[:8])

    def test_corrupt_entry_data(self) -> None:
        data = bytearray(make_zip({"console.log": "hello " * 100}))
        at = data.find(b"PK\x03\x04")
        data[at + 40 : at + 50] = b"\xff" * 10  # Inside the deflate stream.
        self.assertEqual(read(bytes(data)), ([], ["corrupt-archive"]))

    def test_non_utf8_is_replaced(self) -> None:
        found, problems = read(make_zip({"console.log": b"ok \xff\xfe end"}))
        self.assertEqual(found, [("console.log", "ok \ufffd\ufffd end")])
        self.assertEqual(problems, [])

    def test_no_problem_callback_is_fine(self) -> None:
        self.assertEqual(list(ci_observe.read_artifact(b"junk")), [])


class WriteNdjsonTest(unittest.TestCase):
    def test_writes_utf8_lines_and_counts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "facts.ndjson"
            counts = ci_observe.write_ndjson(
                out, [{"kind": "step", "t": "caf\u00e9"}, {"kind": "step"}]
            )
            lines = out.read_text("utf-8").splitlines()
            self.assertEqual(counts, Counter({"step": 2}))
            self.assertEqual(json.loads(lines[0])["t"], "caf\u00e9")
            self.assertIn("caf\u00e9", lines[0])
            self.assertEqual(list(Path(tmp).iterdir()), [out])

    def test_failure_mid_write_leaves_no_partial_file(self) -> None:
        def records() -> Iterator[Mapping[str, object]]:
            yield {"kind": "step"}
            raise RuntimeError("boom")

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "facts.ndjson"
            _ = out.write_text("old\n", "utf-8")
            with self.assertRaises(RuntimeError):
                _ = ci_observe.write_ndjson(out, records())
            self.assertEqual(out.read_text("utf-8"), "old\n")
            self.assertEqual(list(Path(tmp).iterdir()), [out])
            fresh = Path(tmp) / "fresh.ndjson"
            with self.assertRaises(RuntimeError):
                _ = ci_observe.write_ndjson(fresh, records())
            self.assertFalse(fresh.exists())
            self.assertEqual(
                sorted(p.name for p in Path(tmp).iterdir()), ["facts.ndjson"]
            )


if __name__ == "__main__":
    _ = unittest.main()
