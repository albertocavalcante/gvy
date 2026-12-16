# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for in-memory artifact reading and the NDJSON writer: no network, no real ``gh``, no sleeping."""

import io
import json
import struct
import tempfile
import tracemalloc
import unittest
import warnings
import zipfile
import zlib
from collections import Counter
from collections.abc import Iterator, Mapping, Sequence
from pathlib import Path
from unittest import mock

from tools.ci import ci_observe
from tools.ci.ci_observe import ArtifactLimits

# Some zipfile versions warn about duplicate or overlapping entries; the tests build both on purpose.
warnings.filterwarnings("ignore", message="Duplicate name|Overlapped entries")
SMALL = ArtifactLimits(
    compressed=10_000,
    entries=5,
    directory=1_000,
    log=2_000,
    xml=2_000,
    total=3_000,
    ratio=20,
    ratio_floor=500,
)
LOOSE = ArtifactLimits(log=1_000, total=2_500, ratio=10_000, ratio_floor=10_000)
Entries = Mapping[str, str | bytes] | Sequence[tuple[str, str | bytes]]


def make_zip(
    entries: Entries,
    *,
    symlink: str | None = None,
    compression: int = zipfile.ZIP_DEFLATED,
) -> bytes:
    pairs = entries.items() if isinstance(entries, Mapping) else entries
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", compression) as archive:
        for name, data in pairs:
            archive.writestr(name, data)
        if symlink is not None:
            info = zipfile.ZipInfo(symlink)
            info.external_attr = 0o120777 << 16
            archive.writestr(info, "console.log")
    return buffer.getvalue()


def patch(data: bytes, local: tuple[int, bytes], central: tuple[int, bytes]) -> bytes:
    """Overwrite header bytes at an offset in the first local and first central record."""
    out = bytearray(data)
    for marker, (offset, new) in ((b"PK\x03\x04", local), (b"PK\x01\x02", central)):
        at = out.find(marker)
        out[at + offset : at + offset + len(new)] = new
    return bytes(out)


def central_record(name: bytes, offset: int = 0, crc: int = 0, size: int = 0) -> bytes:
    return struct.pack(
        "<4s6HIII5HII", b"PK\x01\x02", 20, 20, 0, 0, 0, 0, crc, size, size,
        len(name), 0, 0, 0, 0, 0, offset,
    ) + name  # fmt: skip


def end_record(count: int, size: int, offset: int) -> bytes:
    return struct.pack("<4sHHHHIIH", b"PK\x05\x06", 0, 0, count, count, size, offset, 0)


def zip64_tail(at: int, count: int, size: int, offset: int, end: bytes) -> bytes:
    """Zip64 end record and locator for a directory ending at ``at``, then the given plain end record."""
    end64 = struct.pack(
        "<4sQHHIIQQQQ", b"PK\x06\x06", 44, 45, 45, 0, 0, count, count, size, offset
    )
    return end64 + struct.pack("<4sIQI", b"PK\x06\x07", 0, at, 1) + end


SATURATED = struct.pack(
    "<4sHHHHIIH", b"PK\x05\x06", 0, 0, *([0xFFFF] * 2), *([0xFFFFFFFF] * 2), 0
)


def raw_zip(
    records: Sequence[bytes], local: bytes = b"", claimed: int | None = None
) -> bytes:
    """Local data plus central records; ``claimed`` lets the end record lie about the entry count."""
    central = b"".join(records)
    count = len(records) if claimed is None else claimed
    return local + central + end_record(count, len(central), len(local))


def stored_local(name: bytes, data: bytes) -> bytes:
    head = struct.pack(
        "<4s5H3I2H", b"PK\x03\x04", 20, 0, 0, 0, 0, zlib.crc32(data), len(data), len(data), len(name), 0
    )  # fmt: skip
    return head + name + data


def to_zip64(data: bytes, count: int) -> bytes:
    """Rewrite the end record of a real archive as zip64 records carrying ``count``."""
    at = data.rfind(b"PK\x05\x06")
    size, offset = struct.unpack("<II", data[at + 12 : at + 20])
    return data[:at] + zip64_tail(at, count, size, offset, SATURATED)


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
                "console.log/": "",
                "ok/console.log": "fine",
            },
            symlink="link/console.log",
        )
        self.assertEqual(read(data), ([("ok/console.log", "fine")], []))

    def test_nul_in_entry_name(self) -> None:
        data = make_zip({"aXb/console.log": "x"}).replace(b"aXb", b"a\x00b")
        self.assertEqual(read(data)[0], [])

    def test_duplicate_names_are_all_yielded_in_order(self) -> None:
        data = make_zip([("console.log", "one"), ("console.log", "two")])
        found = [("console.log", "one"), ("console.log", "two")]
        self.assertEqual(read(data), (found, []))

    def test_too_many_entries_is_found_before_zipfile_is_built(self) -> None:
        data = make_zip({f"d{n}/console.log": "x" for n in range(SMALL.entries + 1)})
        with mock.patch.object(zipfile, "ZipFile", side_effect=AssertionError):
            self.assertEqual(read(data, SMALL), ([], ["too-many-entries"]))

    def test_huge_central_directory_is_rejected_cheaply(self) -> None:
        data = raw_zip([central_record(b"a")] * 200_000, claimed=1)
        self.assertLess(len(data), ci_observe.MAX_COMPRESSED)
        with mock.patch.object(zipfile, "ZipFile", side_effect=AssertionError):
            self.assertEqual(read(data), ([], ["directory-too-large"]))

    def test_forged_zip64_record_cannot_hide_a_huge_directory(self) -> None:
        # zipfile obeys the zip64 record behind a locator although the plain end record claims one small entry.
        central = b"".join([central_record(b"a")] * 700_000)
        tail = zip64_tail(len(central), 700_000, len(central), 0, end_record(1, 47, 0))
        with mock.patch.object(zipfile, "ZipFile", side_effect=AssertionError):
            self.assertEqual(read(central + tail), ([], ["zip64-unsupported"]))

    def test_large_central_directory_is_rejected(self) -> None:
        data = raw_zip([central_record(b"n" * 600)] * 3)
        self.assertEqual(read(data, SMALL), ([], ["directory-too-large"]))

    def test_inconsistent_end_records(self) -> None:
        good = raw_zip([central_record(b"a")])
        lying_count = good[:-22] + end_record(9, 47, 0)  # nine records in 47 bytes
        beyond = good[:-22] + end_record(
            1, 47, 10
        )  # directory runs past the end record
        for blob in (
            b"PK\x05\x06",
            good[:-1],
            lying_count,
            beyond,
            good + b"\x00" * 70_000,
        ):
            self.assertEqual(read(blob), ([], ["corrupt-archive"]), blob[:12])

    def test_zip64_is_unsupported(self) -> None:
        data = make_zip({"a/console.log": "hello"})
        self.assertEqual(read(to_zip64(data, 1)), ([], ["zip64-unsupported"]))
        self.assertEqual(read(data[:-22] + SATURATED), ([], ["zip64-unsupported"]))

    def test_compression_bomb_is_skipped_and_reading_continues(self) -> None:
        data = make_zip({"a/console.log": "\x00" * 1_900, "b/console.log": "ok"})
        self.assertEqual(
            read(data, SMALL), ([("b/console.log", "ok")], ["ratio-exceeded"])
        )

    def test_real_size_beyond_cap_not_header_size(self) -> None:
        data = make_zip({"console.log": "line\n" * 400})
        self.assertEqual(read(data, LOOSE), ([], ["entry-too-large"]))
        lying = patch(
            data, (22, (10).to_bytes(4, "little")), (24, (10).to_bytes(4, "little"))
        )
        found, problems = read(lying, LOOSE)
        self.assertEqual(
            (found, problems), ([], ["corrupt-archive"])
        )  # CRC fails at the declared size.

    def test_per_kind_caps(self) -> None:
        limits = ArtifactLimits(log=100, xml=10)
        data = make_zip(
            {"console.log": "l" * 50, "TEST-a.xml": "x" * 50, "TEST-b.xml": "ok"}
        )
        self.assertEqual(
            read(data, limits),
            ([("console.log", "l" * 50), ("TEST-b.xml", "ok")], ["entry-too-large"]),
        )

    def test_unwanted_entries_are_never_read_or_counted(self) -> None:
        data = make_zip({"big.bin": "\x00" * 100_000, "console.log": "ok"})
        data = patch(
            data, (14, b"\x00" * 4), (16, b"\x00" * 4)
        )  # Break the CRC of the unwanted entry.
        limits = ArtifactLimits(total=2, ratio=1, ratio_floor=1)
        self.assertEqual(read(data, limits), ([("console.log", "ok")], []))

    def test_total_limit_stops_after_yielded_entries(self) -> None:
        entries = {f"{n}/console.log": f"{n}" * 900 for n in range(3)}
        found, problems = read(make_zip(entries), LOOSE)
        self.assertEqual(
            [name for name, _ in found], ["0/console.log", "1/console.log"]
        )
        self.assertEqual(problems, ["total-too-large"])

    def test_overlapping_entries_share_one_local_header(self) -> None:
        body = b"x" * 1_000
        data = raw_zip(
            [central_record(b"console.log", 0, zlib.crc32(body), 1_000)] * 5,
            stored_local(b"console.log", body),
        )
        found, problems = read(data, LOOSE)
        # Shared bytes count every time against the total; some Python versions refuse the overlap outright.
        self.assertLessEqual(len(found), 2)
        self.assertIn(problems, (["total-too-large"], ["corrupt-archive"]))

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

    def test_encrypted_entry(self) -> None:
        data = patch(make_zip({"console.log": "secret"}), (6, b"\x01"), (8, b"\x01"))
        self.assertEqual(read(data), ([], ["corrupt-archive"]))

    def test_unknown_compression_method(self) -> None:
        data = patch(make_zip({"console.log": "x"}), (8, b"\x63"), (10, b"\x63"))
        self.assertEqual(read(data), ([], ["corrupt-archive"]))

    def test_bzip2_and_lzma_are_accepted_and_bounded(self) -> None:
        for method in (zipfile.ZIP_BZIP2, zipfile.ZIP_LZMA):
            with self.subTest(method=method):
                ok = make_zip({"console.log": "fine"}, compression=method)
                self.assertEqual(read(ok), ([("console.log", "fine")], []))
                bomb = make_zip({"console.log": "\x00" * 1_900}, compression=method)
                self.assertEqual(read(bomb, SMALL), ([], ["ratio-exceeded"]))

    def test_nested_zip_is_returned_as_text_never_opened(self) -> None:
        inner = make_zip({"console.log": "inner"})
        found, problems = read(make_zip({"TEST-x.xml": inner}))
        self.assertEqual([name for name, _ in found], ["TEST-x.xml"])
        self.assertTrue(found[0][1].startswith("PK"))
        self.assertEqual(problems, [])

    def test_non_utf8_is_replaced(self) -> None:
        found, problems = read(make_zip({"console.log": b"ok \xff\xfe end"}))
        self.assertEqual(found, [("console.log", "ok \ufffd\ufffd end")])
        self.assertEqual(problems, [])

    def test_multibyte_character_split_across_chunks(self) -> None:
        text = "\u00e9" * (ci_observe.CHUNK + 1)
        self.assertEqual(
            read(make_zip({"console.log": text}))[0], [("console.log", text)]
        )

    def peak_memory(
        self, entries: Mapping[str, bytes]
    ) -> tuple[list[int], list[str], int]:
        data = make_zip(entries)
        problems: list[str] = []
        lengths: list[int] = []
        tracemalloc.start()
        try:
            for _, text in ci_observe.read_artifact(
                data, limits=ArtifactLimits(ratio=10**9), on_problem=problems.append
            ):
                lengths.append(len(text))  # Drop each entry before the next is read.
            peak = tracemalloc.get_traced_memory()[1]
        finally:
            tracemalloc.stop()
        return lengths, problems, peak

    def test_peak_memory_of_one_invalid_utf8_log_at_the_cap(self) -> None:
        cap = ci_observe.MAX_LOG_BYTES
        lengths, problems, peak = self.peak_memory({"console.log": b"\xff" * cap})
        self.assertEqual((lengths, problems), ([cap], []))
        self.assertLess(
            peak, 4.5 * cap
        )  # Measured 4.05x: raw bytes plus the decoder's two-stage buffers.

    def test_entries_are_not_held_together(self) -> None:
        size = 4 * 1024 * 1024
        lengths, problems, peak = self.peak_memory(
            {f"TEST-{n}.xml": b"\xff" * size for n in "abc"}
        )
        self.assertEqual((lengths, problems), ([size] * 3, []))
        self.assertLess(
            peak, 8 * size
        )  # Lazy peaks near 24 MiB; holding all three decoded needs about 40.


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

    def test_line_separators_are_escaped(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "f.ndjson"
            text = "a\u2028b\u2029c\x85d"
            _ = ci_observe.write_ndjson(out, [{"kind": "k", "t": text}])
            lines = out.read_text("utf-8").splitlines()
            self.assertEqual(len(lines), 1)
            self.assertEqual(json.loads(lines[0])["t"], text)

    def assert_nothing_written(
        self, records: Sequence[object], error: type[Exception]
    ) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "facts.ndjson"
            with self.assertRaises(error):
                _ = ci_observe.write_ndjson(out, records)
            self.assertEqual(list(Path(tmp).iterdir()), [])

    def test_nan_is_rejected_without_leftovers(self) -> None:
        self.assert_nothing_written([{"kind": "k", "v": float("nan")}], ValueError)

    def test_unserialisable_value_is_rejected_without_leftovers(self) -> None:
        self.assert_nothing_written([{"kind": "k", "v": object()}], TypeError)

    def test_records_without_kind_are_rejected_before_any_file(self) -> None:
        for bad in ({"x": 1}, {"kind": ""}, {"kind": 3}, [1], "kind", None):
            with self.subTest(bad=bad):
                self.assert_nothing_written([{"kind": "ok"}, bad], ValueError)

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

    def test_directory_destination(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "dest"
            out.mkdir()
            with self.assertRaises(OSError):
                _ = ci_observe.write_ndjson(out, [{"kind": "k"}])
            self.assertEqual([p.name for p in Path(tmp).iterdir()], ["dest"])

    def test_symlink_destination_is_replaced_not_followed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "target"
            _ = target.write_text("keep", "utf-8")
            link = Path(tmp) / "link"
            link.symlink_to(target)
            _ = ci_observe.write_ndjson(link, [{"kind": "k"}])
            self.assertFalse(link.is_symlink())
            self.assertEqual(target.read_text("utf-8"), "keep")
            self.assertEqual(json.loads(link.read_text("utf-8"))["kind"], "k")


if __name__ == "__main__":
    _ = unittest.main()
