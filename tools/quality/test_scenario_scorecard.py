# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for the scenario scorecard: category rules, xfail counting, determinism, error paths and the real tree."""

import contextlib
import io
import random
import tempfile
import unittest
from pathlib import Path

from tools.quality import scenario_scorecard as sc

REPO = Path(__file__).resolve().parents[2]
REAL_ROOT = REPO / "tests" / "e2e" / "resources" / "scenarios"

PLAIN = "name: plain\nsteps: []\n"
XFAILED = "name: failing\nxfail: {issue: 7, reason: broken}\nsteps: []\n"
CHECKED = """\
name: checked
steps:
  - assert:
      checks:
        - jsonPath: $.a
          id: first
          xfail: {issue: 9, reason: later}
        - jsonPath: $.b
          id: second
        - jsonPath: $.c
  - cli:
      id: not-a-check
"""


def categories(card: sc.Scorecard) -> dict[str, sc.CategoryRow]:
    return {row["category"]: row for row in card["categories"]}


class CategoryTest(unittest.TestCase):
    def test_rules(self) -> None:
        cases = {
            "cli/jenkins-extract-basic.yaml": ("cli", False),
            "references-basic.yaml": ("references", False),
            "repro-definition-foo.yaml": ("definition", True),
            "_repro-references-call.yaml": ("references", True),
            "_disabled-thing.yaml": ("disabled", False),
            "single.yaml": ("single", False),
            "cli/repro-x.yaml": ("cli", True),
            "repro.yaml": ("repro", False),
        }
        for path, expected in cases.items():
            with self.subTest(path=path):
                self.assertEqual(sc.derive_category(path), expected)

    def test_disabled_is_underscore_basename_only(self) -> None:
        self.assertTrue(sc.parse_scenario(PLAIN, "_a-b.yaml").disabled)
        self.assertFalse(sc.parse_scenario(PLAIN, "_dir/a-b.yaml").disabled)
        self.assertFalse(sc.parse_scenario(PLAIN, "a-b.yaml").disabled)


class CountingTest(unittest.TestCase):
    def test_scenario_and_check_xfail_are_separate(self) -> None:
        card = sc.build_scorecard(
            [
                sc.parse_scenario(PLAIN, "a-one.yaml"),
                sc.parse_scenario(XFAILED, "a-two.yaml"),
                sc.parse_scenario(CHECKED, "a-three.yaml"),
            ]
        )
        totals = card["totals"]
        self.assertEqual(totals["scenarios"], 3)
        self.assertEqual(totals["knownFailureScenarios"], 1)
        self.assertEqual(totals["passingScenarios"], 2)
        self.assertEqual(totals["namedChecks"], 2)
        self.assertEqual(totals["knownFailureChecks"], 1)
        self.assertEqual(
            [(f["issue"], f["check"]) for f in card["knownFailures"]],
            [(7, None), (9, "first")],
        )
        self.assertEqual(
            card["issues"], [{"issue": 7, "scenarios": 1}, {"issue": 9, "scenarios": 1}]
        )

    def test_disabled_scenarios_are_counted_but_not_scored(self) -> None:
        card = sc.build_scorecard(
            [
                sc.parse_scenario(XFAILED, "_a-off.yaml"),
                sc.parse_scenario(PLAIN, "a-on.yaml"),
            ]
        )
        totals = card["totals"]
        self.assertEqual(
            (totals["scenarios"], totals["active"], totals["disabled"]), (2, 1, 1)
        )
        self.assertEqual(
            (totals["knownFailureScenarios"], totals["passingScenarios"]), (0, 1)
        )
        self.assertEqual(card["knownFailures"], [])

    def test_disabled_check_level_xfail_is_excluded(self) -> None:
        card = sc.build_scorecard([sc.parse_scenario(CHECKED, "_a-off.yaml")])
        totals = card["totals"]
        self.assertEqual((totals["namedChecks"], totals["knownFailureChecks"]), (0, 0))
        self.assertEqual((card["knownFailures"], card["issues"]), ([], []))

    def test_repro_is_an_attribute_not_a_category(self) -> None:
        card = sc.build_scorecard(
            [
                sc.parse_scenario(PLAIN, "repro-hover-x.yaml"),
                sc.parse_scenario(PLAIN, "hover-y.yaml"),
            ]
        )
        self.assertEqual(list(categories(card)), ["hover"])
        self.assertEqual(categories(card)["hover"]["repro"], 1)

    def test_issue_counts_distinct_scenarios(self) -> None:
        two_checks = "name: n\nsteps:\n  - assert:\n      checks:\n" + "".join(
            f"        - id: c{i}\n          xfail: {{issue: 5, reason: r}}\n"
            for i in range(2)
        )
        card = sc.build_scorecard(
            [
                sc.parse_scenario(two_checks, "a-x.yaml"),
                sc.parse_scenario(XFAILED.replace("7", "5"), "a-y.yaml"),
            ]
        )
        self.assertEqual(card["issues"], [{"issue": 5, "scenarios": 2}])
        self.assertEqual(len(card["knownFailures"]), 3)


class OrderingTest(unittest.TestCase):
    def test_known_failures_sorted_by_issue_then_scenario(self) -> None:
        def scenario(name: str, issue: int) -> str:
            return f"name: {name}\nxfail: {{issue: {issue}, reason: r}}\n"

        records = [
            sc.parse_scenario(scenario("zeta", 2), "z-a.yaml"),
            sc.parse_scenario(scenario("beta", 10), "b-a.yaml"),
            sc.parse_scenario(scenario("alpha", 10), "a-a.yaml"),
            sc.parse_scenario(scenario("mid", 3), "m-a.yaml"),
        ]
        card = sc.build_scorecard(records)
        self.assertEqual(
            [(f["issue"], f["scenario"]) for f in card["knownFailures"]],
            [(2, "zeta"), (3, "mid"), (10, "alpha"), (10, "beta")],
        )
        self.assertEqual([i["issue"] for i in card["issues"]], [2, 3, 10])


class DeterminismTest(unittest.TestCase):
    def test_output_is_independent_of_input_order(self) -> None:
        records = [
            sc.parse_scenario(text, path)
            for text, path in [
                (PLAIN, "b-one.yaml"),
                (XFAILED, "a-two.yaml"),
                (CHECKED, "cli/c.yaml"),
                (XFAILED.replace("7", "3"), "repro-b-x.yaml"),
                (PLAIN, "_z-off.yaml"),
            ]
        ]
        expected = (
            sc.render_json(sc.build_scorecard(records)),
            sc.render_markdown(sc.build_scorecard(records)),
        )
        rng = random.Random(1)
        for _ in range(10):
            rng.shuffle(records)
            card = sc.build_scorecard(records)
            self.assertEqual((sc.render_json(card), sc.render_markdown(card)), expected)

    def test_json_shape(self) -> None:
        text = sc.render_json(
            sc.build_scorecard([sc.parse_scenario(PLAIN, "a-b.yaml")])
        )
        self.assertTrue(text.startswith('{\n  "schemaVersion": 1,\n  "totals": {'))
        self.assertTrue(text.endswith("}\n"))


class ErrorTest(unittest.TestCase):
    def assert_rejected(self, text: str, fragment: str) -> None:
        with self.assertRaises(sc.ScorecardError) as caught:
            _ = sc.parse_scenario(text, "bad.yaml")
        self.assertIn("bad.yaml", str(caught.exception))
        self.assertIn(fragment, str(caught.exception))

    def test_invalid_yaml(self) -> None:
        self.assert_rejected("name: [unclosed\n", "not valid YAML")

    def test_non_mapping_document(self) -> None:
        self.assert_rejected("- a\n- b\n", "mapping")

    def test_xfail_without_integer_issue(self) -> None:
        self.assert_rejected("name: x\nxfail: {reason: r}\n", "integer issue")
        self.assert_rejected(
            "name: x\nxfail: {issue: '12', reason: r}\n", "integer issue"
        )
        self.assert_rejected("name: x\nxfail: {issue: true}\n", "integer issue")
        self.assert_rejected("name: x\nxfail: nope\n", "xfail")

    def test_xfail_issue_must_be_positive(self) -> None:
        self.assert_rejected("name: x\nxfail: {issue: 0, reason: r}\n", "issue number")

    def test_xfail_reason_missing_or_blank(self) -> None:
        self.assert_rejected("name: x\nxfail: {issue: 3}\n", "xfail.reason")
        self.assert_rejected(
            "name: x\nxfail: {issue: 3, reason: '  '}\n", "xfail.reason"
        )
        self.assert_rejected(
            "name: x\nxfail: {issue: 3, reason: null}\n", "xfail.reason"
        )

    def test_xfail_unknown_key_and_bad_match(self) -> None:
        self.assert_rejected(
            "name: x\nxfail: {issue: 3, reason: r, why: z}\n", "unknown keys ['why']"
        )
        self.assert_rejected(
            "name: x\nxfail: {issue: 3, reason: r, match: 5}\n", "xfail.match"
        )

    def test_null_xfail_means_no_xfail(self) -> None:
        for text in (
            "name: x\nxfail:\nsteps: []\n",
            "name: x\nxfail: null\nsteps: []\n",
        ):
            self.assertEqual(sc.parse_scenario(text, "a-b.yaml").failures, ())
        checked = "name: x\nsteps:\n  - assert:\n      checks:\n        - id: c\n          xfail:\n"
        record = sc.parse_scenario(checked, "a-b.yaml")
        self.assertEqual((record.named_checks, record.failures), (1, ()))

    def test_duplicate_keys_are_rejected(self) -> None:
        self.assert_rejected(
            "name: x\nxfail: {issue: 1, reason: a}\nxfail: {issue: 2, reason: b}\n",
            "duplicate key 'xfail'",
        )
        self.assert_rejected(
            "name: x\nxfail: {issue: 1, issue: 2, reason: a}\n", "duplicate key 'issue'"
        )

    def test_check_xfail_without_integer_issue(self) -> None:
        self.assert_rejected(
            "name: x\nsteps:\n  - assert:\n      checks:\n        - xfail: {reason: r}\n",
            "check #1",
        )

    def run_cli(self, *args: str) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = sc.main(list(args))
        return code, out.getvalue(), err.getvalue()

    def test_cli_fails_with_message_on_bad_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _ = (Path(tmp) / "a-ok.yaml").write_text(PLAIN, encoding="utf-8")
            _ = (Path(tmp) / "a-bad.yaml").write_text(
                "name: x\nxfail: {reason: r}\n", encoding="utf-8"
            )
            code, out, err = self.run_cli("--root", tmp)
        self.assertEqual(code, 1)
        self.assertEqual(out, "")
        self.assertIn("a-bad.yaml", err)

    def test_cli_missing_root(self) -> None:
        code, _, err = self.run_cli("--root", "/nonexistent-scenario-root")
        self.assertEqual(code, 1)
        self.assertIn("not a directory", err)

    def test_readme_is_skipped_and_subdirs_are_read(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _ = (root / "README.md").write_text("# not yaml: [", encoding="utf-8")
            (root / "cli").mkdir()
            _ = (root / "cli" / "x.yaml").write_text(PLAIN, encoding="utf-8")
            records = sc.load_records(root)
        self.assertEqual(
            [(r.path, r.category) for r in records], [("cli/x.yaml", "cli")]
        )


class RealTreeTest(unittest.TestCase):
    def test_invariants(self) -> None:
        records = sc.load_records(REAL_ROOT)
        card = sc.build_scorecard(records)
        t = card["totals"]
        self.assertGreater(t["scenarios"], 0)
        self.assertEqual(t["scenarios"], t["active"] + t["disabled"])
        self.assertEqual(
            t["active"], t["passingScenarios"] + t["knownFailureScenarios"]
        )
        rows = card["categories"]
        self.assertEqual(sum(r["scenarios"] for r in rows), t["scenarios"])
        self.assertEqual(sum(r["active"] for r in rows), t["active"])
        self.assertEqual(sum(r["disabled"] for r in rows), t["disabled"])
        self.assertEqual(
            sum(r["passingScenarios"] for r in rows), t["passingScenarios"]
        )
        self.assertEqual(
            sum(r["knownFailureScenarios"] for r in rows), t["knownFailureScenarios"]
        )
        self.assertEqual(
            len(card["knownFailures"]),
            t["knownFailureScenarios"] + t["knownFailureChecks"],
        )
        for failure in card["knownFailures"]:
            self.assertGreater(failure["issue"], 0)
        self.assertEqual(
            {f["issue"] for f in card["knownFailures"]},
            {i["issue"] for i in card["issues"]},
        )
        self.assertEqual(
            sc.render_json(card),
            sc.render_json(sc.build_scorecard(list(reversed(records)))),
        )


if __name__ == "__main__":
    _ = unittest.main()
