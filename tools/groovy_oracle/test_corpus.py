# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

import tempfile
import unittest
from pathlib import Path

from tools.groovy_oracle import cli, corpus, lock

URL = "https://groovy-lang.org/releasenotes/groovy-3.0.html#x"
EXPECT = '"2.4" = "reject"\n"3.0" = "accept"'


def case_toml(
    case_id: str = "lambda",
    expect: str = EXPECT,
    extra: str = "",
    since: str = 'compiles_since = "3.0"\nmeaning_since = "3.0"\n',
) -> str:
    return (
        f'schema = 1\nid = "{case_id}"\nintroduced = "3.0"\n\n'
        f'[file."a.groovy"]\nsummary = "s"\nsource = "{URL}"\n{since}{extra}\n'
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
        self.rejects(case_toml(since=""))
        self.rejects(case_toml(since='compiles_since = "9.9"\nmeaning_since = "3.0"\n'))
        self.rejects(case_toml(since='compiles_since = "3.0"\n'))
        self.rejects(case_toml(since='compiles_since = "3.0"\nmeaning_since = "4.0"\n'))
        self.rejects(case_toml().replace(URL, "https://example.com/x"))
        self.rejects(case_toml().replace("schema = 1", "schema = 2"))
        self.rejects(case_toml().replace('introduced = "3.0"', 'introduced = "9.9"'))
        self.rejects(case_toml(), source=False)
        self.rejects("not toml [")

    def test_meaning_contract(self) -> None:
        agree = 'compiles_since = "3.0"\nmeaning_since = "3.0"\n'
        differ = 'compiles_since = "none"\nmeaning_since = "3.0"\n'
        reason = 'meaning_differs = "compiles as a method call"\n'
        # a mismatch needs a reason, an agreement must not have one
        self.rejects(case_toml(since=differ + "discriminating = false\n"))
        self.rejects(case_toml(since=agree + reason))
        self.rejects(
            case_toml(since=differ + reason)
        )  # none must be non-discriminating
        self.rejects(case_toml(since=agree + "discriminating = false\n"))
        self.rejects(
            case_toml(since=differ + 'meaning_differs = ""\ndiscriminating = false\n')
        )
        suite = corpus.load_suite(
            self.new_suite(
                case_toml(since=differ + reason + "discriminating = false\n")
            )
        )
        source = suite.cases[0].files[0]
        self.assertEqual(source.meaning_differs, "compiles as a method call")
        self.assertFalse(source.discriminating)
        self.assertEqual(source.compiles_since, "none")

    def test_meaning_since_may_differ_from_introduced(self) -> None:
        text = case_toml().replace('introduced = "3.0"', 'introduced = "2.4"')
        suite = corpus.load_suite(self.new_suite(text))
        self.assertEqual(suite.cases[0].introduced, "2.4")
        self.assertEqual(suite.cases[0].files[0].meaning_since, "3.0")

    def test_baseline_meaning_is_none(self) -> None:
        text = case_toml(
            since='compiles_since = "none"\nmeaning_since = "none"\ndiscriminating = false\n'
        )
        suite = corpus.load_suite(
            self.new_suite(text.replace('introduced = "3.0"', 'introduced = "2.4"'))
        )
        self.assertEqual(suite.cases[0].files[0].meaning_since, "none")

    def test_unlisted_source_file_is_rejected(self) -> None:
        root = self.new_suite(case_toml())
        _ = (root / "lambda" / "b.groovy").write_text("x\n")
        with self.assertRaises(corpus.CorpusError):
            _ = corpus.load_suite(root)

    def test_required_case_missing(self) -> None:
        root = self.new_suite(case_toml(case_id="other"), name="other")
        with self.assertRaises(corpus.CorpusError):
            _ = corpus.load_suite(root)


def rejected(phase: str | None = None) -> corpus.Observation:
    return corpus.Observation(False, 1, 5, "boom", phase)


def results(
    old: bool = False, new: bool = True, compiles_old: bool = False
) -> corpus.Results:
    """Two-line results: 2.4 (parse `old`, compile `compiles_old`) and 3.0 (both `new`)."""
    accept = corpus.Observation(True)
    return {
        "a.groovy": {
            "2.4": corpus.Verdicts(
                accept if old else rejected(),
                accept if compiles_old else rejected("SEMANTIC_ANALYSIS"),
            ),
            "3.0": corpus.Verdicts(
                accept if new else rejected(), accept if new else rejected("PARSING")
            ),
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
        drifted["a.groovy"]["3.0"] = corpus.Verdicts(
            corpus.Observation(False, 2, 2, "x"), rejected()
        )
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

    def test_compile_drift_is_reported(self) -> None:
        case = self.case()
        problems = corpus.diff_oracle(case, results(), results(compiles_old=True))
        self.assertEqual(len(problems), 1)
        self.assertIn("[2.4]", problems[0])

    def test_derive_compiles_since(self) -> None:
        lines = ["2.4", "3.0"]
        accept = corpus.Observation(True)
        both = corpus.Verdicts(accept, accept)
        no = corpus.Verdicts(rejected(), rejected("PARSING"))
        self.assertEqual(
            corpus.derive_compiles_since(lines, {"2.4": no, "3.0": both}), "3.0"
        )
        self.assertEqual(
            corpus.derive_compiles_since(lines, {"2.4": both, "3.0": both}), "none"
        )
        self.assertEqual(
            corpus.derive_compiles_since(lines, {"2.4": both, "3.0": no}), "never"
        )
        self.assertEqual(
            corpus.derive_compiles_since(lines, {"2.4": no, "3.0": no}), "never"
        )
        # a parse-only acceptance does not count: only compiles decides
        parses = corpus.Verdicts(accept, rejected("CLASS_GENERATION"))
        self.assertEqual(
            corpus.derive_compiles_since(lines, {"2.4": parses, "3.0": both}), "3.0"
        )
        lines3 = ["2.4", "3.0", "4.0"]
        gap = {"2.4": both, "3.0": no, "4.0": both}
        self.assertEqual(corpus.derive_compiles_since(lines3, gap), "4.0")

    def test_check_compiles_since(self) -> None:
        case = self.case()
        lines = ["2.4", "3.0"]
        self.assertEqual(corpus.check_compiles_since(case, results(), lines), [])
        wrong = corpus.check_compiles_since(case, results(compiles_old=True), lines)
        self.assertEqual(len(wrong), 1)
        self.assertIn("derives 'none'", wrong[0])
        self.assertEqual(len(corpus.check_compiles_since(case, {}, lines)), 1)

    def test_set_compiles_since_inserts_and_replaces(self) -> None:
        text = case_toml(since="")
        inserted = corpus.set_compiles_since(text, "a.groovy", "4.0")
        self.assertIn('compiles_since = "4.0"', inserted)
        self.assertEqual(
            corpus.set_compiles_since(inserted, "a.groovy", "none").count(
                "compiles_since ="
            ),
            1,
        )
        self.assertIn(
            'compiles_since = "none"',
            corpus.set_compiles_since(inserted, "a.groovy", "none"),
        )

    def test_parse_oracle_rejects_malformed(self) -> None:
        for text in (
            "[",
            '{"schema": 1}',
            '{"schema": 2}',
            '{"schema": 2, "results": {"a": {"2.4": {"parse": {"accepted": true}}}}}',
            '{"schema": 2, "results": {"a": {"2.4": {"parse": {"accepted": true}, "compile": {"accepted": false}}}}}',
        ):
            with self.subTest(text=text), self.assertRaises(corpus.CorpusError):
                _ = corpus.parse_oracle(text)

    def test_table(self) -> None:
        suite = corpus.load_suite(self.new_suite(case_toml()))
        table = corpus.render_table(suite, {"lambda": results()})
        self.assertIn("| lambda | a.groovy | 3.0 | 3.0 | R/R | A/A |", table)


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
                self.assertEqual(
                    corpus.check_compiles_since(case, committed, suite.lines),
                    [],
                    case.id,
                )
