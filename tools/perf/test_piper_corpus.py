# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

import subprocess
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from typing import final
from unittest import mock

from tools.perf.piper_corpus import (
    acquire,
    anchor_column,
    character_index,
    file_capped,
    public_message,
    session_probe,
    validate_definition,
    validate_symbols,
    validate_tokens,
)
from tools.perf.startup_stats import JsonObject, RunEnded


class AcquisitionGuardTest(unittest.TestCase):
    def test_checkout_growth_guard_refuses_before_fetch(self) -> None:
        with (
            TemporaryDirectory() as tmp,
            mock.patch("tools.perf.piper_corpus.ACQUISITION_GUARD_KIB", 0),
            self.assertRaisesRegex(ValueError, "growth guard"),
        ):
            _ = acquire(Path(tmp))


@final
class StubSession:
    """A server that never initializes; only the wrap-up framing verdict varies."""

    last_stats: JsonObject | None = None

    def __init__(self, faulted: bool) -> None:
        self._faulted = faulted

    def listen(self, *_streams: object) -> None:
        pass

    def initialize(self, *_args: object) -> int:
        raise RunEnded("timeout")

    def request_shutdown(self) -> bool:
        return True

    def finish_reading(self) -> bool:
        return self._faulted


class SessionReportTest(unittest.TestCase):
    def test_protocol_fault_found_during_wrap_up_fails_the_session(self) -> None:
        for faulted in (False, True):
            with (
                self.subTest(faulted=faulted),
                TemporaryDirectory() as tmp,
                mock.patch(
                    "tools.perf.piper_corpus.subprocess.Popen",
                    return_value=mock.Mock(returncode=0),
                ),
                mock.patch(
                    "tools.perf.piper_corpus.Session",
                    return_value=StubSession(faulted),
                ),
                mock.patch(
                    "tools.perf.piper_corpus.stop_process", return_value="clean"
                ),
            ):
                report = session_probe(
                    Path("gls.jar"), Path(tmp), Path(tmp), "default", "abc"
                )
                failures = report["failures"]
                assert isinstance(failures, list)
                self.assertEqual("Server output broke LSP framing" in failures, faulted)


class FailureReportTest(unittest.TestCase):
    def test_moved_anchor_is_a_reported_failure(self) -> None:
        self.assertEqual(anchor_column(["😀 call"], 1, "call"), 3)
        for line in (0, 2):
            with self.subTest(line=line), self.assertRaisesRegex(ValueError, "moved"):
                _ = anchor_column(["call"], line, "call")
        with self.assertRaisesRegex(ValueError, "moved"):
            _ = anchor_column(["other"], 1, "call")

    def test_messages_keep_the_reason_and_drop_paths(self) -> None:
        self.assertEqual(
            public_message(ValueError("Incomplete corpus")),
            "ValueError: Incomplete corpus",
        )
        self.assertEqual(
            public_message(TimeoutError("Git timed out")), "TimeoutError: Git timed out"
        )
        for error in (
            FileNotFoundError(2, "No such file or directory", "/home/u/secret.jar"),
            ValueError("cannot read file:///home/u/secret.jar"),
            subprocess.TimeoutExpired(["du", "/home/u/secret"], 10),
        ):
            with self.subTest(error=error):
                self.assertNotIn("secret", public_message(error))


class FileCapTest(unittest.TestCase):
    def test_cap_is_exact_in_bytes(self) -> None:
        with TemporaryDirectory() as tmp:
            for size, allowed in ((4096, True), (4097, False)):
                command = file_capped(
                    4096,
                    [
                        sys.executable,
                        "-I",
                        "-c",
                        f"open('f{size}', 'wb', buffering=0).write(b'x' * {size})"
                        + f" == {size} or exit(1)",
                    ],
                )
                result = subprocess.run(
                    command, cwd=tmp, capture_output=True, check=False
                )
                # A write crossing the limit is cut short or refused.
                if allowed:
                    self.assertEqual(result.returncode, 0)
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertLessEqual((Path(tmp) / f"f{size}").stat().st_size, 4096)


class CorpusRangeTest(unittest.TestCase):
    def test_utf16_surrogate_boundaries(self) -> None:
        self.assertEqual(character_index("😀a", 2), 1)
        self.assertEqual(character_index("😀a", 3), 2)
        for column in (1, 4):
            with self.subTest(column=column), self.assertRaises(ValueError):
                _ = character_index("😀a", column)

    def test_token_ranges(self) -> None:
        lines = ["😀a", "bc"]
        self.assertEqual(
            validate_tokens(
                lines, {"data": [0, 0, 2, 0, 0, 0, 2, 1, 0, 0, 1, 0, 2, 0, 0]}
            ),
            3,
        )
        self.assertEqual(
            validate_tokens(lines, {"data": [0, 2, 1, 0, 0]}, (0, 2, 1)), 1
        )
        with self.assertRaises(ValueError):
            _ = validate_tokens(lines, {"data": [0, 2, 1, 0, 0]}, (0, 0, 2))
        for data in (
            [],
            [0, 0, 1, 0, 0],  # splits surrogate
            [0, 2, 2, 0, 0],  # spills past newline
            [1, 0, 2, 0, 0, 0, 1, 1, 0, 0],  # overlaps
            [2, 0, 1, 0, 0],  # missing line
            [0, 0, 0, 0, 0],  # empty
            [0, -1, 2, 0, 0],  # negative column
        ):
            with self.subTest(data=data), self.assertRaises(ValueError):
                _ = validate_tokens(lines, {"data": [*data]})

    def test_symbol_anchor_and_containment(self) -> None:
        lines = ["class A {", "}"]
        symbol: JsonObject = {
            "range": {
                "start": {"line": 0, "character": 0},
                "end": {"line": 1, "character": 1},
            },
            "selectionRange": {
                "start": {"line": 0, "character": 6},
                "end": {"line": 0, "character": 7},
            },
        }
        self.assertEqual(validate_symbols(lines, [symbol], (0, 6), "A"), 1)
        with self.assertRaises(ValueError):
            _ = validate_symbols(lines, [symbol], (0, 5), "A")
        with self.assertRaises(ValueError):
            _ = validate_symbols(lines, [], (0, 6), "A")
        outside: JsonObject = {
            **symbol,
            "range": {
                "start": {"line": 0, "character": 0},
                "end": {"line": 0, "character": 5},
            },
        }
        with self.assertRaises(ValueError):
            _ = validate_symbols(lines, [outside], (0, 6), "A")

    def test_definition_rejects_whole_class_or_wrong_file(self) -> None:
        with TemporaryDirectory() as tmp:
            target = Path(tmp) / "Config.groovy"
            _ = target.write_text(
                "class Config {\n    static def newInstance() {}\n}\n", encoding="utf-8"
            )
            precise: JsonObject = {
                "uri": target.as_uri(),
                "range": {
                    "start": {"line": 1, "character": 15},
                    "end": {"line": 1, "character": 26},
                },
            }
            validate_definition([precise], target, "newInstance", 2)
            coarse: JsonObject = {
                **precise,
                "range": {
                    "start": {"line": 0, "character": 0},
                    "end": {"line": 2, "character": 1},
                },
            }
            with self.assertRaises(ValueError):
                validate_definition([coarse], target, "newInstance", 2)
            with self.assertRaises(ValueError):
                validate_definition(
                    [{**precise, "uri": "file:///elsewhere.groovy"}],
                    target,
                    "newInstance",
                    2,
                )


if __name__ == "__main__":
    _ = unittest.main()
