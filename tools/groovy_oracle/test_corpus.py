# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

import tempfile
import unittest
from pathlib import Path

from tools.groovy_oracle import cli, corpus, lock

URL = "https://groovy-lang.org/releasenotes/groovy-3.0.html#x"
EXPECT = '"2.4" = "reject"\n"3.0" = "accept"'


def case_toml(case_id: str = "lambda", expect: str = EXPECT, extra: str = "") -> str:
    return (
        f'schema = 1\nid = "{case_id}"\nintroduced = "3.0"\n\n'
        f'[file."a.groovy"]\nsummary = "s"\nsource = "{URL}"\n{extra}\n'
        f'[file."a.groovy".expect]\n{expect}\n'
    )


class SuiteTestCase(unittest.TestCase):
    def new_suite(
        self, text: str | None = None, name: str = "lambda", source: bool = True
    ) -> Path:
        """A fresh two-line suite root; text is the case.toml of case `name`."""
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        _ = (root / "suite.toml").write_text(
            'schema = 1\nlines = ["2.4", "3.0"]\nrequired = ["lambda"]\n'
        )
        if text is not None:
            directory = root / name
            directory.mkdir()
            _ = (directory / "case.toml").write_text(text)
            if source:
                _ = (directory / "a.groovy").write_text("def f = a -> a\n")
        return root


class SchemaTest(SuiteTestCase):
    def test_valid_suite(self) -> None:
        suite = corpus.load_suite(self.new_suite(case_toml()))
        self.assertEqual([c.id for c in suite.cases], ["lambda"])
        self.assertEqual(
            suite.cases[0].files[0].expect, {"2.4": "reject", "3.0": "accept"}
        )

    def rejects(self, text: str, source: bool = True) -> None:
        root = self.new_suite(text, source=source)
        with self.assertRaises(corpus.CorpusError):
            _ = corpus.load_suite(root)

    def test_rejections(self) -> None:
        self.rejects(case_toml(case_id="other"))
        self.rejects(case_toml(expect='"2.4" = "reject"'))
        self.rejects(case_toml(expect='"2.4" = "reject"\n"3.0" = "maybe"'))
        self.rejects(case_toml(extra="surprise = 1"))
        self.rejects(case_toml().replace(URL, "https://example.com/x"))
        self.rejects(case_toml().replace("schema = 1", "schema = 2"))
        self.rejects(case_toml().replace('introduced = "3.0"', 'introduced = "9.9"'))
        self.rejects(case_toml(), source=False)
        self.rejects("not toml [")

    def test_unlisted_source_file_is_rejected(self) -> None:
        root = self.new_suite(case_toml())
        _ = (root / "lambda" / "b.groovy").write_text("x\n")
        with self.assertRaises(corpus.CorpusError):
            _ = corpus.load_suite(root)

    def test_required_case_missing(self) -> None:
        root = self.new_suite(case_toml(case_id="other"), name="other")
        with self.assertRaises(corpus.CorpusError):
            _ = corpus.load_suite(root)


def results(old: bool = False, new: bool = True) -> corpus.Results:
    rejected = corpus.Observation(False, 1, 5, "boom")
    return {
        "a.groovy": {
            "2.4": corpus.Observation(True) if old else rejected,
            "3.0": corpus.Observation(new),
        }
    }


class OracleDiffTest(SuiteTestCase):
    def case(self) -> corpus.Case:
        return corpus.load_suite(self.new_suite(case_toml())).cases[0]

    def test_render_parse_roundtrip(self) -> None:
        case = self.case()
        self.assertEqual(
            corpus.parse_oracle(corpus.render_oracle(case, results())), results()
        )

    def test_diff_reports_drift_and_missing_file(self) -> None:
        case = self.case()
        fresh = results()
        self.assertEqual(corpus.diff_oracle(case, fresh, fresh), [])
        self.assertEqual(len(corpus.diff_oracle(case, fresh, None)), 1)
        drifted = results()
        drifted["a.groovy"]["3.0"] = corpus.Observation(False, 2, 2, "x")
        problems = corpus.diff_oracle(case, fresh, drifted)
        self.assertEqual(len(problems), 1)
        self.assertIn("[3.0]", problems[0])
        extra = {**fresh, "gone.groovy": {}}
        self.assertEqual(len(corpus.diff_oracle(case, fresh, extra)), 1)

    def test_expectation_check(self) -> None:
        case = self.case()
        self.assertEqual(corpus.check_expectations(case, results()), [])
        wrong = corpus.check_expectations(case, results(old=True))
        self.assertEqual(len(wrong), 1)
        self.assertIn("expected reject but oracle says accept", wrong[0])
        self.assertEqual(len(corpus.check_expectations(case, {})), 2)
        self.assertEqual(corpus.check_expectations(case, {}, ["9.9"]), [])

    def test_parse_oracle_rejects_malformed(self) -> None:
        for text in (
            "[",
            '{"schema": 9}',
            '{"schema": 1, "results": {"a": {"2.4": {"accepted": false}}}}',
        ):
            with self.subTest(text=text), self.assertRaises(corpus.CorpusError):
                _ = corpus.parse_oracle(text)

    def test_table(self) -> None:
        suite = corpus.load_suite(self.new_suite(case_toml()))
        table = corpus.render_table(suite, {"lambda": results()})
        self.assertIn("| lambda | a.groovy | R | A |", table)


class CommittedCorpusTest(unittest.TestCase):
    """Offline checks of the real corpus: schema, lock, and agreement of case.toml with oracle.json."""

    def test_committed_suite_is_consistent(self) -> None:
        suite = corpus.load_suite(cli.SUITE_ROOT)
        artifacts = lock.parse_lock(cli.LOCK_FILE.read_text(encoding="utf-8"))
        self.assertEqual([a.line for a in artifacts], list(suite.lines))
        self.assertGreaterEqual(len(artifacts), 4)
        for case in suite.cases:
            committed = cli.committed_oracle(case)
            self.assertIsNotNone(committed, case.id)
            if committed is not None:
                self.assertEqual(
                    corpus.check_expectations(case, committed), [], case.id
                )
