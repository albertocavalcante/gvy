# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for the scenario scorecard: category rules, xfail counting, determinism, error paths and the real tree."""

import contextlib
import io
import json
import os
import random
import shutil
import subprocess
import sys
import tempfile
import unittest
from collections.abc import Sequence
from pathlib import Path
from typing import cast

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


def scenario_text(issue: int | None, name: str = "n") -> str:
    xfail = f"xfail: {{issue: {issue}, reason: r}}\n" if issue is not None else ""
    return f"name: {name}\n{xfail}steps: []\n"


def report(files: dict[str, str]) -> str:
    return sc.render_json(
        sc.build_scorecard([sc.parse_scenario(t, p) for p, t in files.items()])
    )


def as_doc(text: str) -> dict[str, object]:
    return cast("dict[str, object]", json.loads(text))


def diff_of(old: dict[str, str], new: dict[str, str]) -> sc.ScorecardDiff:
    return sc.diff_scorecards(
        sc.parse_report(report(old), "old"), sc.parse_report(report(new), "new")
    )


OLD_TREE = {
    "a-pass.yaml": scenario_text(None),
    "a-fixed.yaml": scenario_text(1),
    "a-regress.yaml": scenario_text(None),
    "a-moved.yaml": scenario_text(2),
    "a-gone.yaml": scenario_text(None),
    "a-turnoff.yaml": scenario_text(None),
    "_a-turnon.yaml": scenario_text(None),
    "a-same.yaml": scenario_text(4),
}
NEW_TREE = {
    "a-pass.yaml": scenario_text(None),
    "a-fixed.yaml": scenario_text(None),
    "a-regress.yaml": scenario_text(5),
    "a-moved.yaml": scenario_text(3),
    "_a-turnoff.yaml": scenario_text(None),
    "a-turnon.yaml": scenario_text(None),
    "a-same.yaml": scenario_text(4),
    "a-new-pass.yaml": scenario_text(None),
    "a-new-bug.yaml": scenario_text(6),
}


class DiffTest(unittest.TestCase):
    def test_every_transition_class(self) -> None:
        diff = diff_of(OLD_TREE, NEW_TREE)

        def paths(rows: Sequence[sc.PathRow]) -> list[str]:
            return [r["path"] for r in rows]

        self.assertEqual(paths(diff["fixed"]), ["a-fixed.yaml"])
        self.assertEqual(paths(diff["regressedToKnownFailure"]), ["a-regress.yaml"])
        self.assertEqual(diff["regressedToKnownFailure"][0]["issue"], 5)
        self.assertEqual(paths(diff["newKnownFailures"]), ["a-new-bug.yaml"])
        self.assertEqual(
            [(r["path"], r["oldIssue"], r["newIssue"]) for r in diff["reassigned"]],
            [("a-moved.yaml", 2, 3)],
        )
        self.assertEqual(paths(diff["added"]), ["a-new-bug.yaml", "a-new-pass.yaml"])
        self.assertEqual(paths(diff["removed"]), ["a-gone.yaml"])
        self.assertEqual(paths(diff["disabled"]), ["_a-turnoff.yaml"])
        self.assertEqual(paths(diff["enabled"]), ["a-turnon.yaml"])

    def test_totals_delta(self) -> None:
        totals = diff_of(OLD_TREE, NEW_TREE)["totals"]
        self.assertEqual(totals["scenarios"], {"old": 8, "new": 9, "delta": 1})
        self.assertEqual(totals["knownFailureScenarios"]["delta"], 1)

    def test_renamed_path_is_removed_plus_added_not_fixed(self) -> None:
        diff = diff_of(
            {"a-x.yaml": scenario_text(1, "same")},
            {"a-y.yaml": scenario_text(None, "same")},
        )
        self.assertEqual(
            (len(diff["added"]), len(diff["removed"]), len(diff["fixed"])), (1, 1, 0)
        )

    def test_disabled_marker_is_not_a_new_identity(self) -> None:
        diff = diff_of(
            {"d/a-b.yaml": scenario_text(1)}, {"d/_a-b.yaml": scenario_text(1)}
        )
        self.assertEqual([r["path"] for r in diff["disabled"]], ["d/_a-b.yaml"])
        self.assertEqual((diff["added"], diff["removed"], diff["fixed"]), ([], [], []))
        with self.assertRaises(sc.ScorecardError):
            _ = diff_of(
                {"a-b.yaml": scenario_text(1), "_a-b.yaml": scenario_text(1)}, {}
            )

    def test_identical_trees_have_empty_lists(self) -> None:
        diff = diff_of(OLD_TREE, OLD_TREE)
        for key in (
            "added",
            "removed",
            "fixed",
            "newKnownFailures",
            "regressedToKnownFailure",
            "reassigned",
            "disabled",
            "enabled",
        ):
            self.assertEqual(diff[key], [], key)
        self.assertFalse(sc.has_regression(diff))

    def test_regression_signal(self) -> None:
        self.assertTrue(sc.has_regression(diff_of(OLD_TREE, NEW_TREE)))
        self.assertTrue(
            sc.has_regression(diff_of({"a-b.yaml": scenario_text(None)}, {}))
        )
        self.assertFalse(sc.has_regression(diff_of({}, {"a-b.yaml": scenario_text(3)})))
        passing, failing = (
            {"a-b.yaml": scenario_text(None)},
            {"a-b.yaml": scenario_text(8)},
        )
        self.assertTrue(sc.has_regression(diff_of(passing, failing)))
        self.assertFalse(sc.has_regression(diff_of(failing, passing)))

    def test_output_independent_of_input_order(self) -> None:
        items = list(NEW_TREE.items())
        expected = sc.render_diff_json(diff_of(OLD_TREE, NEW_TREE))
        expected_md = sc.render_diff_markdown(diff_of(OLD_TREE, NEW_TREE))
        rng = random.Random(2)
        for _ in range(10):
            rng.shuffle(items)
            diff = diff_of(dict(reversed(list(OLD_TREE.items()))), dict(items))
            self.assertEqual(sc.render_diff_json(diff), expected)
            self.assertEqual(sc.render_diff_markdown(diff), expected_md)

    def test_markdown(self) -> None:
        text = sc.render_diff_markdown(diff_of(OLD_TREE, NEW_TREE))
        self.assertIn(
            "\n+1 scenarios, +1 known failures, 1 fixed, 1 regressed, 1 removed, 1 disabled\n",
            text,
        )
        self.assertIn("### Regressed to known failure\n\n- #5 `a-regress.yaml`", text)
        self.assertIn("- `a-moved.yaml`: #2 to #3", text)
        self.assertIn("### Added (passing)\n\n- `a-new-pass.yaml`\n", text)
        quiet = sc.render_diff_markdown(diff_of(OLD_TREE, OLD_TREE))
        self.assertNotIn("###", quiet)
        self.assertIn("\n0 scenarios, 0 known failures, 0 fixed, 0 regressed\n", quiet)

    def test_report_json_gained_scenarios_and_kept_version(self) -> None:
        card = sc.build_scorecard([sc.parse_scenario(scenario_text(1), "_a-b.yaml")])
        self.assertEqual(card["schemaVersion"], 1)
        self.assertEqual(
            card["scenarios"],
            [
                {
                    "path": "_a-b.yaml",
                    "name": "n",
                    "category": "a",
                    "repro": False,
                    "active": False,
                    "knownFailureIssue": None,
                }
            ],
        )


class DiffInputTest(unittest.TestCase):
    def assert_bad(self, text: str, fragment: str) -> None:
        with self.assertRaises(sc.ScorecardError) as caught:
            _ = sc.parse_report(text, "old.json")
        self.assertIn("old.json", str(caught.exception))
        self.assertIn(fragment, str(caught.exception))

    def test_rejections(self) -> None:
        good = cast(
            "dict[str, object]", json.loads(report({"a-b.yaml": scenario_text(None)}))
        )
        self.assert_bad("{nope", "not valid JSON")
        self.assert_bad("[]", "object")
        self.assert_bad(json.dumps({**good, "schemaVersion": 2}), "schemaVersion")
        self.assert_bad(
            json.dumps({**good, "totals": {}}), "scenarios must be an integer"
        )
        without = {k: v for k, v in good.items() if k != "scenarios"}
        self.assert_bad(json.dumps(without), "regenerate")
        self.assert_bad(
            json.dumps({**good, "scenarios": [{"path": 1}]}), "path must be a string"
        )
        row = cast("list[dict[str, object]]", good["scenarios"])[0]
        self.assert_bad(
            json.dumps({**good, "scenarios": [{**row, "knownFailureIssue": "7"}]}),
            "knownFailureIssue",
        )
        self.assert_bad(json.dumps({**good, "scenarios": [row, row]}), "same scenario")

    def test_cli_bad_file_exits_nonzero(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "bad.json"
            _ = bad.write_text("{}", encoding="utf-8")
            out, err = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = sc.main(["diff", str(bad), str(bad)])
        self.assertEqual((code, out.getvalue()), (1, ""))
        self.assertIn("bad.json", err.getvalue())


class StrictDiffTest(unittest.TestCase):
    def run_cli(self, *args: str) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = sc.main(list(args))
        return code, out.getvalue(), err.getvalue()

    def exit_code(
        self,
        old: dict[str, str],
        new: dict[str, str],
        flag: str = "--fail-on-regression",
    ) -> int:
        with tempfile.TemporaryDirectory() as tmp:
            old_file, new_file = Path(tmp) / "old.json", Path(tmp) / "new.json"
            _ = old_file.write_text(report(old), encoding="utf-8")
            _ = new_file.write_text(report(new), encoding="utf-8")
            return self.run_cli("diff", str(old_file), str(new_file), flag)[0]

    def test_fail_on_regression_classes(self) -> None:
        passing, failing = scenario_text(None), scenario_text(8)
        cases: dict[str, tuple[dict[str, str], dict[str, str], int]] = {
            "passing to known failure": (
                {"a-b.yaml": passing},
                {"a-b.yaml": failing},
                3,
            ),
            "removed": ({"a-b.yaml": passing}, {}, 3),
            "passing to disabled": ({"a-b.yaml": passing}, {"_a-b.yaml": passing}, 3),
            "known failure to disabled": (
                {"a-b.yaml": failing},
                {"_a-b.yaml": failing},
                3,
            ),
            "enabled into known failure": (
                {"_a-b.yaml": failing},
                {"a-b.yaml": failing},
                0,
            ),
            "fixed": ({"a-b.yaml": failing}, {"a-b.yaml": passing}, 0),
            "added known failure": ({}, {"a-b.yaml": failing}, 0),
        }
        for label, (old, new, expected) in cases.items():
            with self.subTest(label):
                self.assertEqual(self.exit_code(old, new), expected)

    def test_fail_on_removal_classes(self) -> None:
        passing, failing = scenario_text(None), scenario_text(8)
        cases: dict[str, tuple[dict[str, str], dict[str, str], int]] = {
            "removed": ({"a-b.yaml": passing}, {}, 3),
            "renamed": ({"a-b.yaml": passing}, {"a-c.yaml": passing}, 3),
            "passing to disabled": ({"a-b.yaml": passing}, {"_a-b.yaml": passing}, 3),
            "known failure to disabled": (
                {"a-b.yaml": failing},
                {"_a-b.yaml": failing},
                3,
            ),
            # The end-to-end tests fail on a regression themselves; the removal gate must not fail it twice.
            "passing to known failure": (
                {"a-b.yaml": passing},
                {"a-b.yaml": failing},
                0,
            ),
            "enabled into known failure": (
                {"_a-b.yaml": failing},
                {"a-b.yaml": failing},
                0,
            ),
            "fixed": ({"a-b.yaml": failing}, {"a-b.yaml": passing}, 0),
            "reassigned": ({"a-b.yaml": failing}, {"a-b.yaml": scenario_text(9)}, 0),
            "added": ({}, {"a-b.yaml": failing, "_a-c.yaml": passing}, 0),
            "unchanged": ({"a-b.yaml": passing}, {"a-b.yaml": passing}, 0),
        }
        for label, (old, new, expected) in cases.items():
            with self.subTest(label):
                self.assertEqual(
                    self.exit_code(old, new, "--fail-on-removal"), expected
                )

    def test_removal_signal_is_part_of_regression_signal(self) -> None:
        regressed = diff_of(
            {"a-b.yaml": scenario_text(None)}, {"a-b.yaml": scenario_text(1)}
        )
        self.assertTrue(sc.has_regression(regressed))
        self.assertFalse(sc.has_removal(regressed))
        removed = diff_of({"a-b.yaml": scenario_text(None)}, {})
        self.assertTrue(sc.has_removal(removed))
        self.assertTrue(sc.has_regression(removed))

    def test_both_flags_fail_on_either_signal(self) -> None:
        passing, failing = scenario_text(None), scenario_text(8)
        with tempfile.TemporaryDirectory() as tmp:
            old_file, new_file = Path(tmp) / "old.json", Path(tmp) / "new.json"
            _ = old_file.write_text(report({"a-b.yaml": passing}), encoding="utf-8")
            _ = new_file.write_text(report({"a-b.yaml": failing}), encoding="utf-8")
            code = self.run_cli(
                "diff",
                str(old_file),
                str(new_file),
                "--fail-on-removal",
                "--fail-on-regression",
            )[0]
        self.assertEqual(code, sc.REGRESSION_EXIT)

    def test_removed_and_disabled_rows_carry_their_issue(self) -> None:
        diff = diff_of(
            {
                "a-gone.yaml": scenario_text(11),
                "a-off.yaml": scenario_text(12),
                "a-pass.yaml": scenario_text(None),
            },
            {"_a-off.yaml": scenario_text(12), "a-pass.yaml": scenario_text(None)},
        )
        self.assertEqual(
            [(r["path"], r["issue"]) for r in diff["removed"]], [("a-gone.yaml", 11)]
        )
        self.assertEqual(
            [(r["path"], r["issue"]) for r in diff["disabled"]], [("_a-off.yaml", 12)]
        )
        data = as_doc(sc.render_diff_json(diff))
        removed = cast("list[dict[str, object]]", data["removed"])
        self.assertEqual(removed[0]["issue"], 11)
        text = sc.render_diff_markdown(diff)
        self.assertIn("### Removed\n\n- #11 `a-gone.yaml`", text)
        self.assertIn("### Disabled\n\n- #12 `_a-off.yaml`", text)
        self.assertIn("1 removed (1 known-failure records), 1 disabled", text)

    def test_enabled_row_carries_the_new_issue(self) -> None:
        diff = diff_of({"_a-b.yaml": scenario_text(5)}, {"a-b.yaml": scenario_text(5)})
        self.assertEqual(
            [(r["path"], r["issue"]) for r in diff["enabled"]], [("a-b.yaml", 5)]
        )
        self.assertIn("### Enabled\n\n- #5 `a-b.yaml`", sc.render_diff_markdown(diff))

    def test_removed_passing_scenario_has_no_issue(self) -> None:
        diff = diff_of({"a-b.yaml": scenario_text(None)}, {})
        self.assertIsNone(diff["removed"][0]["issue"])
        text = sc.render_diff_markdown(diff)
        self.assertIn("- `a-b.yaml`", text)
        self.assertNotIn("known-failure records", text)

    def test_reassigned_markdown_line(self) -> None:
        text = sc.render_diff_markdown(
            diff_of({"a-b.yaml": scenario_text(1)}, {"a-b.yaml": scenario_text(2)})
        )
        self.assertIn("### Reassigned\n\n- `a-b.yaml`: #1 to #2", text)

    def test_added_disabled_scenario_is_not_passing(self) -> None:
        text = sc.render_diff_markdown(
            diff_of(
                {},
                {"_a-off.yaml": scenario_text(None), "a-on.yaml": scenario_text(None)},
            )
        )
        self.assertIn("### Added (passing)\n\n- `a-on.yaml`\n", text)
        self.assertIn("### Added (disabled)\n\n- `_a-off.yaml`", text)
        self.assertNotIn("Added (passing)\n\n- `_a-off", text)

    def test_collision_error_names_the_report_file(self) -> None:
        doc = as_doc(report({"a-b.yaml": scenario_text(None)}))
        row = cast("list[dict[str, object]]", doc["scenarios"])[0]
        doc["scenarios"] = [row, {**row, "path": "_a-b.yaml", "active": False}]
        cast("dict[str, object]", doc["totals"])["scenarios"] = 2
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "report.json"
            _ = bad.write_text(json.dumps(doc), encoding="utf-8")
            code, _, err = self.run_cli("diff", str(bad), str(bad))
        self.assertEqual(code, 1)
        self.assertIn(str(bad), err)
        self.assertIn("same scenario", err)

    def test_totals_must_match_rows(self) -> None:
        doc = as_doc(
            report({"a-b.yaml": scenario_text(3), "a-c.yaml": scenario_text(None)})
        )
        totals = cast("dict[str, object]", doc["totals"])
        for key, value in (
            ("scenarios", 5),
            ("active", 1),
            ("knownFailureScenarios", 0),
            ("passingScenarios", 2),
            ("disabled", 1),
        ):
            with self.subTest(key):
                broken = {**doc, "totals": {**totals, key: value}}
                with self.assertRaises(sc.ScorecardError) as caught:
                    _ = sc.parse_report(json.dumps(broken), "old.json")
                self.assertIn("old.json", str(caught.exception))
                self.assertIn(f"totals.{key}", str(caught.exception))


class EndToEndTest(unittest.TestCase):
    def run_cli(self, *args: str) -> tuple[int, str]:
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = sc.main(list(args))
        return code, out.getvalue()

    def test_report_then_diff(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            for name, tree in (("old", OLD_TREE), ("new", NEW_TREE)):
                (base / name).mkdir()
                for path, text in tree.items():
                    _ = (base / name / path).write_text(text, encoding="utf-8")
                code, text = self.run_cli(
                    "--root", str(base / name)
                )  # original invocation, no subcommand
                self.assertEqual(code, 0)
                _ = (base / f"{name}.json").write_text(text, encoding="utf-8")
            old, new = str(base / "old.json"), str(base / "new.json")
            code, text = self.run_cli("diff", old, new, "--format", "markdown")
            self.assertEqual(code, 0)
            self.assertIn("1 regressed", text)
            self.assertEqual(
                self.run_cli("diff", old, new, "--fail-on-regression")[0],
                sc.REGRESSION_EXIT,
            )
            self.assertEqual(
                self.run_cli("diff", new, new, "--fail-on-regression")[0], 0
            )
            code, text = self.run_cli("diff", old, new)
            self.assertEqual(
                json.loads(text),
                json.loads(sc.render_diff_json(diff_of(OLD_TREE, NEW_TREE))),
            )


SCORECARD_CI = REPO / "tools" / "quality" / "scorecard_ci.sh"
SCENARIO_DIR = Path("tests/e2e/resources/scenarios")
CI_BASE_TREE = {
    "a-keep.yaml": scenario_text(None),
    "a-drop.yaml": scenario_text(None),
}


@unittest.skipUnless(
    shutil.which("bash") and shutil.which("git") and shutil.which("tar"),
    "needs bash, git and tar",
)
class ScorecardCiScriptTest(unittest.TestCase):
    """Runs scorecard_ci.sh against a throwaway repository: the base tree is committed, the head is the work tree."""

    def run_script(
        self,
        head: dict[str, str],
        *,
        with_base: bool = True,
        delete_root: bool = False,
        fail_diff: bool = False,
        with_output: bool = True,
    ) -> tuple[subprocess.CompletedProcess[str], str, str]:
        """Return the process, the summary Markdown and the step outputs.

        ``delete_root`` removes the scenario directory from the work tree; ``fail_diff`` makes the tool's ``diff``
        command exit 2, as an internal error would."""
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp) / "repo"
            scenarios = work / SCENARIO_DIR
            scenarios.mkdir(parents=True)
            for name, text in CI_BASE_TREE.items():
                _ = (scenarios / name).write_text(text, encoding="utf-8")
            git_env = {
                "PATH": os.environ.get("PATH", ""),
                "HOME": tmp,
                "GIT_CONFIG_GLOBAL": os.devnull,
                "GIT_CONFIG_NOSYSTEM": "1",
            }

            def git(*args: str) -> str:
                return subprocess.run(
                    [
                        "git",
                        "-c",
                        "user.name=t",
                        "-c",
                        "user.email=t@example.invalid",
                        *args,
                    ],
                    cwd=work,
                    env=git_env,
                    check=True,
                    capture_output=True,
                    text=True,
                ).stdout.strip()

            _ = git("init", "-q")
            _ = git("add", ".")
            _ = git("commit", "-q", "--no-verify", "-m", "base")
            base_sha = git("rev-parse", "HEAD")
            # The head report is read from the work tree; the tool is copied in, uncommitted, at the path the script uses.
            for name in CI_BASE_TREE:
                (scenarios / name).unlink()
            for name, text in head.items():
                _ = (scenarios / name).write_text(text, encoding="utf-8")
            if delete_root:
                shutil.rmtree(scenarios)
            tool_dir = work / "tools" / "quality"
            tool_dir.mkdir(parents=True)
            _ = shutil.copy(
                REPO / "tools" / "quality" / "scenario_scorecard.py", tool_dir
            )
            runner = Path(tmp) / "python"
            fail = 'case " $* " in *" diff "*) exit 2 ;; esac\n' if fail_diff else ""
            _ = runner.write_text(
                f'#!/bin/sh\n{fail}exec "{sys.executable}" "$@"\n', encoding="utf-8"
            )
            runner.chmod(0o755)
            summary, outputs = Path(tmp) / "summary.md", Path(tmp) / "outputs"
            env = {
                **git_env,
                "RUNNER": str(runner),
                "OUT_DIR": str(Path(tmp) / "out"),
                "SUMMARY": str(summary),
                "EVENT_NAME": "push",
                "BASE_SHA": base_sha if with_base else "",
            }
            if with_output:
                env["GITHUB_OUTPUT"] = str(outputs)
            process = subprocess.run(
                ["bash", str(SCORECARD_CI)],
                cwd=work,
                env=env,
                check=False,
                capture_output=True,
                text=True,
            )
            outputs_text = (
                outputs.read_text(encoding="utf-8") if outputs.exists() else ""
            )
            return process, summary.read_text(encoding="utf-8"), outputs_text

    def test_gate_verdicts(self) -> None:
        keep = {"a-keep.yaml": scenario_text(None)}
        cases: dict[str, tuple[dict[str, str], str]] = {
            "removed": (keep, "blocked"),
            "disabled": ({**keep, "_a-drop.yaml": scenario_text(None)}, "blocked"),
            "regressed only": (
                {**keep, "a-drop.yaml": scenario_text(4)},
                "clear",
            ),
            "added": (
                {**CI_BASE_TREE, "a-new.yaml": scenario_text(None)},
                "clear",
            ),
        }
        for label, (head, verdict) in cases.items():
            with self.subTest(label):
                process, summary, outputs = self.run_script(head)
                self.assertEqual(process.returncode, 0, process.stderr)
                self.assertEqual(outputs, f"gate={verdict}\n")
                self.assertIn(f"scorecard gate: {verdict}", process.stdout)
                self.assertIn("## Scenario scorecard delta", summary)
                self.assertIn("Scenario scorecard for this commit", summary)
                self.assertEqual("`scorecard-ack`" in summary, verdict == "blocked")

    def test_removed_scenario_is_listed_with_the_verdict(self) -> None:
        _, summary, _ = self.run_script({"a-keep.yaml": scenario_text(None)})
        self.assertIn("### Removed\n\n- `a-drop.yaml`", summary)
        self.assertLess(summary.index("### Removed"), summary.index("`scorecard-ack`"))

    def test_no_base_claims_nothing(self) -> None:
        process, summary, outputs = self.run_script({}, with_base=False)
        self.assertEqual(process.returncode, 0, process.stderr)
        self.assertEqual(outputs, "gate=skipped\n")
        self.assertIn("delta skipped", summary)
        self.assertNotIn("scorecard-ack", summary)

    def test_deleted_scenario_directory_blocks(self) -> None:
        process, summary, outputs = self.run_script({}, delete_root=True)
        self.assertEqual(process.returncode, 0, process.stderr)
        self.assertEqual(outputs, "gate=blocked\n")
        self.assertIn("is missing, so this change removes every scenario", summary)
        self.assertIn("`scorecard-ack`", summary)

    def test_invalid_head_scenario_claims_nothing(self) -> None:
        process, summary, outputs = self.run_script(
            {**CI_BASE_TREE, "a-bad.yaml": "name: [unclosed\n"}
        )
        self.assertEqual(process.returncode, 0, process.stderr)
        self.assertEqual(outputs, "gate=skipped\n")
        self.assertIn("could not be computed", summary)

    def test_diff_error_claims_nothing(self) -> None:
        process, summary, outputs = self.run_script(
            {"a-keep.yaml": scenario_text(None)}, fail_diff=True
        )
        self.assertEqual(process.returncode, 0, process.stderr)
        self.assertEqual(outputs, "gate=skipped\n")
        self.assertIn("delta could not be rendered", summary)
        self.assertNotIn("## Scenario scorecard delta", summary)

    def test_verdict_is_logged_without_step_outputs(self) -> None:
        process, _, outputs = self.run_script(
            {"a-keep.yaml": scenario_text(None)}, with_output=False
        )
        self.assertEqual(process.returncode, 0, process.stderr)
        self.assertEqual(outputs, "")
        self.assertIn("scorecard gate: blocked", process.stdout)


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
