# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

import unittest
from pathlib import Path

from tools.groovy_oracle import runner
from tools.groovy_oracle.corpus import Observation, Verdicts

SOURCES = [Path("/c/a.groovy"), Path("/c/b.groovy")]
GOOD = (
    "NOTE: noise\n"
    "@@ENV 3.0.25 21.0.1 Vendor\n"
    '@@ORACLE {"parse":{"accepted":true},"compile":{"accepted":true}}\n'
    '@@ORACLE {"parse":{"accepted":true},"compile":{"accepted":false,"line":2,'
    '"column":3,"message":"bad","phase":"SEMANTIC_ANALYSIS"}}\n'
)


class ParseProbeTest(unittest.TestCase):
    def test_parses_verdicts_in_order(self) -> None:
        groovy, java, observed = runner.parse_probe_output(GOOD, SOURCES)
        self.assertEqual((groovy, java), ("3.0.25", "21.0.1 Vendor"))
        self.assertEqual(
            observed["/c/a.groovy"], Verdicts(Observation(True), Observation(True))
        )
        self.assertEqual(
            observed["/c/b.groovy"],
            Verdicts(
                Observation(True),
                Observation(False, 2, 3, "bad", "SEMANTIC_ANALYSIS"),
            ),
        )

    def test_rejects_count_mismatch_missing_env_and_garbage(self) -> None:
        with self.assertRaises(runner.RunError):
            _ = runner.parse_probe_output(GOOD, SOURCES[:1])
        with self.assertRaises(runner.RunError):
            _ = runner.parse_probe_output(
                GOOD.replace("@@ENV 3.0.25 21.0.1 Vendor\n", ""), SOURCES
            )
        with self.assertRaises(runner.RunError):
            _ = runner.parse_probe_output(
                GOOD + "@@ORACLE {nope\n", [*SOURCES, Path("/c/c.groovy")]
            )
        with self.assertRaises(runner.RunError):
            _ = runner.parse_probe_output(
                GOOD.replace('"accepted":true', '"accepted":"yes"'), SOURCES
            )


class ResolveJavaTest(unittest.TestCase):
    def test_precedence(self) -> None:
        env = {
            "GROOVY_ORACLE_JAVA_2_4": "/j8",
            "GROOVY_ORACLE_JAVA": "/j21",
            "JAVA_HOME": "/home",
        }
        self.assertEqual(runner.resolve_java("2.4", {"2.4": "/flag"}, env), "/flag")
        self.assertEqual(runner.resolve_java("2.4", {}, env), "/j8")
        self.assertEqual(runner.resolve_java("3.0", {}, env), "/j21")
        self.assertEqual(
            runner.resolve_java("3.0", {}, {"JAVA_HOME": "/home"}), "/home/bin/java"
        )
        self.assertEqual(runner.resolve_java("3.0", {}, {}), "java")
