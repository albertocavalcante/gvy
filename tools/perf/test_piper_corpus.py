# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

from tools.perf.piper_corpus import (
    acquire,
    character_index,
    validate_definition,
    validate_symbols,
    validate_tokens,
)
from tools.perf.startup_stats import JsonObject


class AcquisitionGuardTest(unittest.TestCase):
    def test_checkout_growth_guard_refuses_before_fetch(self) -> None:
        with (
            TemporaryDirectory() as tmp,
            mock.patch("tools.perf.piper_corpus.ACQUISITION_GUARD_KIB", 0),
            self.assertRaisesRegex(ValueError, "growth guard"),
        ):
            _ = acquire(Path(tmp))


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
