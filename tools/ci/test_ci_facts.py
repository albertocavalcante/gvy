# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for the pure CI fact parsers, using excerpts of real failed lint runs as fixtures."""

import json
import re
import time
import unittest
from collections.abc import Callable, Mapping
from pathlib import Path
from typing import cast
from unittest import mock

from tools.ci import ci_facts

HERE = Path(__file__).resolve().parent
FIXTURES = HERE / "fixtures" / "ci-facts"
SCHEMA = HERE / "ci-facts.schema.json"
SOURCE: dict[str, object] = {
    "runId": 42,
    "runAttempt": 1,
    "workflow": "CI",
    "job": "lint",
    "headSha": "a" * 40,
    "event": "pull_request",
}
NULL_SOURCE: dict[str, object] = {key: None for key in SOURCE}
LONG = "x" * 200_000
PROCESS_STARTS = (
    "build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/ProcessStarts.kt"
)


def obj(value: object) -> dict[str, object]:
    assert isinstance(value, dict)
    return cast("dict[str, object]", value)


def arr(value: object) -> list[object]:
    assert isinstance(value, list)
    return cast("list[object]", value)


Row = dict[str, object]


def rows(facts: object) -> list[Row]:
    """View parser output as plain dicts so tests can index any record kind."""
    return [dict(obj(fact)) for fact in arr(facts)]


def steps(value: object, source: Mapping[str, object] | None) -> list[Row]:
    return rows(ci_facts.step_facts(value, source))


def gradle(text: object, source: Mapping[str, object] | None) -> list[Row]:
    return rows(ci_facts.gradle_task_failures(text, source))


def detekt(text: object, source: Mapping[str, object] | None) -> list[Row]:
    return rows(ci_facts.detekt_findings(text, source))


def spotless(text: object, source: Mapping[str, object] | None) -> list[Row]:
    return rows(ci_facts.spotless_violations(text, source))


def junit(text: object, source: Mapping[str, object] | None) -> list[Row]:
    return rows(ci_facts.junit_failures(text, source))


def reasons(facts: list[Row]) -> list[object]:
    return [fact["reason"] for fact in facts if fact["kind"] == "parse-error"]


def is_list(value: object) -> bool:
    return isinstance(value, list)


def maybe_arr(value: object) -> list[object]:
    return arr(value) if is_list(value) else []


def joined_type(prop: Mapping[str, object]) -> str:
    """Render a schema property as the validator's spec: `string|integer?` (? marks null), `integer[]`."""
    raw = prop["type"]
    if raw == "array":
        return f"{joined_type(obj(prop['items']))}[]"
    names = [str(name) for name in maybe_arr(raw)] if is_list(raw) else [str(raw)]
    return "|".join(name for name in names if name != "null") + (
        "?" if "null" in names else ""
    )


def fixture(name: str) -> str:
    return (FIXTURES / name).read_text(encoding="utf-8")


def load_json(text: str) -> object:
    """The only place untyped JSON enters the tests; callers narrow with obj() and arr()."""
    parsed: object = cast("object", json.loads(text))
    return parsed


def jobs_fixture() -> object:
    return load_json(fixture("jobs.json"))


def cleaned(text: str) -> str:
    """Run text through the public field sanitiser (every source string goes through it)."""
    return str(ci_facts.make_source({"job": text})["job"])


def real_log(run_id: str) -> str:
    return fixture(f"console-{run_id}.txt")


class JobFactsTest(unittest.TestCase):
    def test_timestamp_rules(self) -> None:
        seconds = ci_facts.seconds_between
        t0 = "2026-12-01T10:00:00Z"
        self.assertEqual(seconds(t0, "2026-12-01T10:01:30Z"), 90)
        self.assertEqual(seconds(t0, t0), 0)
        self.assertEqual(seconds(t0, "2026-12-01T10:01:30+00:00"), 90)
        self.assertEqual(seconds("2026-12-01T10:00:00+00:00", t0), 0)
        for bad in (None, 5, "", "garbage", "2026-12-01 10:00:00Z", "2026-13-01T10:00:00Z",
                    "2026-12-01T10:00:00", "2026-12-01T10:00:00+02:00", "2026-12-01T10:00:00.5Z"):  # fmt: skip
            self.assertIsNone(seconds(t0, bad), bad)
            self.assertIsNone(seconds(bad, t0), bad)
        self.assertIsNone(seconds("2026-12-01T10:01:00Z", t0))  # Reversed.

    def test_fields_and_caps(self) -> None:
        job = {
            "name": "build\x1b[31m",
            "conclusion": "success",
            "created_at": "2026-12-01T10:00:00Z",
            "started_at": "2026-12-01T12:00:00Z",
            "completed_at": "2026-12-01T12:10:00Z",
            "labels": ["self-hosted", 3, "mac\x07", *["l"] * 30],
            "runner_name": "air",
            "runner_group_name": None,
        }
        (fact,) = rows(ci_facts.job_facts({"jobs": [job, {"x": 1}]}, SOURCE))
        self.assertEqual(ci_facts.validate_fact(fact), [])
        self.assertEqual(fact["job"], "build")
        self.assertEqual(fact["queuedSeconds"], 7200)
        self.assertEqual(fact["durationSeconds"], 600)
        labels = arr(fact["runnerLabels"])
        self.assertEqual(labels[:2], ["self-hosted", "mac"])
        self.assertEqual(len(labels), ci_facts.MAX_LABELS)
        self.assertEqual((fact["runnerName"], fact["runnerGroup"]), ("air", None))

    def test_missing_data_is_null_never_a_guess(self) -> None:
        (fact,) = rows(ci_facts.job_facts({"jobs": [{"name": "j"}]}, SOURCE))
        self.assertEqual(ci_facts.validate_fact(fact), [])
        self.assertEqual(fact["runnerLabels"], [])
        for key in ("conclusion", "queuedSeconds", "durationSeconds", "runnerName"):
            self.assertIsNone(fact[key], key)
        self.assertEqual(rows(ci_facts.job_facts("x", SOURCE)), [])

    def test_validator_enforces_strict_types_and_caps(self) -> None:
        (good,) = rows(ci_facts.job_facts({"jobs": [{"name": "j"}]}, SOURCE))
        bad: list[Row] = [
            {**good, "queuedSeconds": float("nan")},
            {**good, "queuedSeconds": True},
            {**good, "runnerLabels": ["a"] * (ci_facts.MAX_LABELS + 1)},
            {**good, "runnerLabels": ["x" * 513]},
            {**good, "runnerLabels": [1]},
            {**good, "runnerLabels": None},
            {**good, "runnerName": "x" * 513},
        ]
        for record in bad:
            self.assertNotEqual(ci_facts.validate_fact(record), [], record)


class StepFactsTest(unittest.TestCase):
    def test_fixture(self) -> None:
        facts = steps(jobs_fixture(), SOURCE)
        self.assertEqual(len(facts), 4)
        self.assertEqual(
            facts[1],
            {
                "schemaVersion": 1,
                "kind": "step",
                "source": SOURCE,
                "job": "lint",
                "step": "Run Gradle lint",
                "number": 2,
                "conclusion": "failure",
                "durationSeconds": 287,
            },
        )
        self.assertIsNone(facts[2]["durationSeconds"])
        self.assertEqual(facts[2]["conclusion"], "skipped")

    def test_empty(self) -> None:
        for text in (
            "null",
            '""',
            "5",
            "[]",
            "{}",
            '{"jobs": "x"}',
            '{"jobs": [null, 1, {"name": 3}, {"name": "j"}]}',
        ):
            self.assertEqual(steps(load_json(text), SOURCE), [], text)

    def test_hostile(self) -> None:
        hostile = load_json(
            json.dumps(
                {
                    "jobs": [
                        {
                            "name": "j",
                            "steps": [
                                None,
                                {"name": 5},
                                {
                                    "name": "bad",
                                    "number": "3",
                                    "conclusion": 7,
                                    "started_at": "nonsense",
                                    "completed_at": "2026-01-01T00:00:00Z",
                                },
                                {
                                    "name": "reversed",
                                    "started_at": "2026-01-01T00:00:10Z",
                                    "completed_at": "2026-01-01T00:00:00Z",
                                },
                                {
                                    "name": LONG,
                                    "number": True,
                                    "started_at": 12,
                                    "completed_at": {},
                                },
                                {
                                    "name": "mixed zones",
                                    "started_at": "2026-01-01T00:00:00",
                                    "completed_at": "2026-01-01T00:00:01Z",
                                },
                            ],
                        }
                    ]
                }
            )
        )
        facts = steps(hostile, None)
        self.assertEqual(len(facts), 4)
        for fact in facts:
            self.assertIsNone(fact["durationSeconds"])
            self.assertIsNone(fact["number"])
            self.assertIsNone(fact["conclusion"])
            self.assertEqual(fact["source"], NULL_SOURCE)
            self.assertEqual(ci_facts.validate_fact(fact), [])


class GradleTaskFailuresTest(unittest.TestCase):
    def test_module_and_task_splitting(self) -> None:
        log = "> Task :build-tool:spotlessKotlinCheck FAILED\n> Task :parser:native:detekt FAILED\n> Task :licenseCheck FAILED\n"
        facts = gradle(log, SOURCE)
        self.assertEqual(
            [(f["taskPath"], f["module"], f["task"]) for f in facts],
            [
                (
                    ":build-tool:spotlessKotlinCheck",
                    "build-tool",
                    "spotlessKotlinCheck",
                ),
                (":parser:native:detekt", "parser:native", "detekt"),
                (":licenseCheck", "", "licenseCheck"),
            ],
        )
        self.assertEqual(facts[0]["source"], SOURCE)

    def test_real_log_48996726123(self) -> None:
        facts = gradle(real_log("48996726123"), SOURCE)
        self.assertEqual(
            [f["taskPath"] for f in facts], [":gls:spotlessKotlinCheck", ":gls:detekt"]
        )

    def test_empty(self) -> None:
        self.assertEqual(gradle("", SOURCE), [])
        self.assertEqual(gradle(None, SOURCE), [])
        self.assertEqual(gradle({"x": 1}, SOURCE), [])

    def test_hostile(self) -> None:
        hostile = (
            "\x1b[1m> Task :a:b FAILED\x1b[0m\r\n> Task :c FAILED  \r\n> Task :ignored UP-TO-DATE\r\n"
            f"> Task FAILED\r\n{LONG}\r\n> Task :x:{LONG} FAILED"
        )
        facts = gradle(hostile, SOURCE)
        self.assertEqual([f["taskPath"] for f in facts], [":a:b", ":c"])


class DetektFindingsTest(unittest.TestCase):
    def test_real_log_49646323740(self) -> None:
        """Run 49646323740: detekt TooManyFunctions and ReturnCount in :build-tool:detekt, each printed once."""
        facts = detekt(real_log("49646323740"), SOURCE)
        launcher = "build-tool/src/main/kotlin/com/github/albertocavalcante/gvy/build/maven/MavenLauncher.kt"
        self.assertEqual(
            [(f["rule"], f["file"], f["line"], f["column"]) for f in facts],
            [
                ("TooManyFunctions", launcher, 91, 17),
                ("ReturnCount", launcher, 337, 13),
            ],
        )
        self.assertEqual(
            facts[0]["message"],
            "Object 'MavenLauncher' with '13' functions detected. Defined threshold inside objects is set to '13'",
        )
        self.assertEqual(facts[0]["tool"], "detekt")

    def test_real_log_48996726123(self) -> None:
        """Run 48996726123: detekt-formatting Wrapping and ArgumentListWrapping in :gls:detekt."""
        facts = detekt(real_log("48996726123"), SOURCE)
        file = "gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/providers/ResolverFixture.kt"
        self.assertEqual(
            [(f["rule"], f["file"], f["line"], f["column"]) for f in facts],
            [
                ("Wrapping", file, 91, 32),
                ("ArgumentListWrapping", file, 65, 23),
                ("ArgumentListWrapping", file, 65, 41),
                ("ArgumentListWrapping", file, 66, 25),
                ("ArgumentListWrapping", file, 66, 45),
            ],
        )
        self.assertEqual(facts[0]["message"], 'Missing newline after "->"')

    def test_real_log_49587093877_has_none(self) -> None:
        self.assertEqual(detekt(real_log("49587093877"), SOURCE), [])

    def test_brackets_in_message_and_path_forms(self) -> None:
        line = "src/A.kt:3:1: Pattern [a-z][0-9] and [b] are bad [MyRule]"
        (fact,) = detekt(line, SOURCE)
        self.assertEqual(
            (fact["rule"], fact["message"], fact["file"]),
            ("MyRule", "Pattern [a-z][0-9] and [b] are bad", "src/A.kt"),
        )
        (script,) = detekt(
            "/home/runner/work/gvy/gvy/build.gradle.kts:1:2: m [R]", SOURCE
        )
        self.assertEqual(script["file"], "build.gradle.kts")
        self.assertEqual(ci_facts.normalize_path("D:\\a\\gvy\\gvy\\x\\Y.kt"), "x/Y.kt")
        self.assertEqual(ci_facts.normalize_path("src\\Main.kt"), "src/Main.kt")

    def test_empty(self) -> None:
        self.assertEqual(detekt("", SOURCE), [])
        self.assertEqual(detekt(None, SOURCE), [])

    def test_hostile(self) -> None:
        hostile = "\r\n".join(
            [
                "\x1b[31m/home/runner/work/gvy/gvy/A.kt:1:2: ansi message [Rule]\x1b[0m",
                "A.kt:notnumber:2: bad [Rule]",
                "A.kt:1:2: no rule here",
                "A.kt:1:2: empty rule []",
                "B.kt:99999999999999999999:1: huge number [Rule]",
                f"{LONG}.kt:1:1: {LONG} [Rule]",
                "a:" * 5000 + ".kt",
                "",
            ]
        )
        facts = detekt(hostile, SOURCE)
        self.assertEqual(
            [(f["file"], f["message"]) for f in facts], [("A.kt", "ansi message")]
        )


class SpotlessViolationsTest(unittest.TestCase):
    def test_real_log_49587093877(self) -> None:
        """Run 49587093877: one violation, printed twice (What went wrong and the stack trace), reported once."""
        facts = spotless(real_log("49587093877"), SOURCE)
        self.assertEqual(len(facts), 1)
        self.assertEqual(facts[0]["file"], PROCESS_STARTS)
        self.assertEqual(facts[0]["task"], ":build-tool:spotlessKotlinCheck")
        self.assertEqual(facts[0]["tool"], "spotless")

    def test_real_log_49646323740(self) -> None:
        """Run 49646323740: a spotless failure next to the detekt failures; diff lines are not files."""
        facts = spotless(real_log("49646323740"), SOURCE)
        self.assertEqual(
            [(f["task"], f["file"]) for f in facts],
            [
                (
                    ":build-tool:spotlessKotlinCheck",
                    "build-tool/src/test/kotlin/com/github/albertocavalcante/gvy/build/maven/MavenLauncherHomeEnvironmentTest.kt",
                )
            ],
        )

    def test_real_log_48996726123(self) -> None:
        """Run 48996726123: three hunks in one file (diff between header and end marker) give one record."""
        facts = spotless(real_log("48996726123"), SOURCE)
        self.assertEqual(
            [(f["task"], f["file"]) for f in facts],
            [
                (
                    ":gls:spotlessKotlinCheck",
                    "gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/providers/ResolverFixture.kt",
                )
            ],
        )

    def test_two_files_with_a_diff_between_them(self) -> None:
        log = (
            "Execution failed for task ':a:b:spotlessKotlinCheck' (registered in build file 'build.gradle.kts').\n"
            "> The following files had format violations:\n"
            "      src/A.kt\n          @@ -1 +1 @@\n          -x\n          +y\n"
            "      src/B.kt\n          @@ -1 +1 @@\n          -x\n          +y\n"
            "  Run './gradlew spotlessApply' to fix all violations.\n"
        )
        facts = spotless(log, SOURCE)
        self.assertEqual([f["file"] for f in facts], ["a/b/src/A.kt", "a/b/src/B.kt"])

    def test_root_task_and_unassociated_task(self) -> None:
        root = "> Task :spotlessKotlinCheck FAILED\n> The following files had format violations:\n    src/A.kt\nRun './gradlew spotlessApply' to fix all violations.\n"
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(root, SOURCE)],
            [(":spotlessKotlinCheck", "src/A.kt")],
        )
        other = "Execution failed for task ':lintOnly'.\n> The following files had format violations:\n      E.kt\n\nFAILURE: next\n      Not.kt\n"
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(other, SOURCE)],
            [(None, "E.kt")],
        )

    def test_empty(self) -> None:
        self.assertEqual(spotless("", SOURCE), [])
        self.assertEqual(spotless(42, SOURCE), [])

    def test_hostile(self) -> None:
        hostile = (
            "\x1b[1mThe following files had format violations:\x1b[0m\r\n    "
            + LONG
            + "\r\n    \t\r\n  Run 'x' to fix these violations.\r\nThe following files had format violations:"
        )
        facts = spotless(hostile, SOURCE)
        self.assertEqual(len(facts), 1)
        self.assertIsNone(facts[0]["file"])
        self.assertIs(facts[0]["fileRejected"], True)


class JunitFailuresTest(unittest.TestCase):
    def test_fixture(self) -> None:
        facts = junit(fixture("junit-failures.xml"), SOURCE)
        self.assertEqual(len(facts), 3)  # passing and skipped cases produce no record
        first = facts[0]
        assert first["kind"] == "test-failure"
        self.assertEqual(first["suite"], "demo.ParserTest")
        self.assertEqual(
            (first["name"], first["outcome"]), ("fails on angle", "failure")
        )
        self.assertEqual(first["type"], "org.opentest4j.AssertionFailedError")
        self.assertEqual(first["message"], "expected: <a> but was: <b>")
        second, third = facts[1], facts[2]
        assert second["kind"] == "test-failure" and third["kind"] == "test-failure"
        self.assertEqual(second["outcome"], "error")
        self.assertEqual(second["message"], "boom second line")
        self.assertEqual(third["message"], "plain body text")

    def test_cdata_entities_long_message_and_skipped(self) -> None:
        xml = (
            '<testsuites><testsuite name="s"><testcase classname="c" name="t"><failure>&lt;b&gt; '
            f"<![CDATA[<raw> & ]]]]><![CDATA[>]]>{LONG}</failure></testcase>"
            '<testcase classname="c" name="skip"><skipped message="why"/></testcase>'
            '<testcase classname="c" name="ok"/></testsuite></testsuites>'
        )
        (fact,) = junit(xml, SOURCE)
        assert fact["kind"] == "test-failure"
        self.assertEqual(len(str(fact["message"])), 300)
        self.assertTrue(str(fact["message"]).startswith("<b> <raw> & ]]>"))
        self.assertIsNone(fact["type"])

    def test_truncated(self) -> None:
        text = fixture("junit-failures.xml")
        facts = junit(text[: text.index(">trace") + 6], SOURCE)
        self.assertEqual(
            [f["kind"] for f in facts], ["test-failure", "test-failure", "parse-error"]
        )
        self.assertEqual(facts[-1].get("reason"), "unclosed-elements")
        for cut in (
            '<testsuite><testcase name="a"><failure message="x',
            '<testsuite><testcase name="a"><failure><![CDATA[never ends',
        ):
            self.assertEqual(junit(cut, SOURCE)[-1].get("reason"), "truncated-xml")

    def test_empty(self) -> None:
        self.assertEqual(junit("", SOURCE), [])
        self.assertEqual(junit("  \n", SOURCE), [])

    def test_hostile(self) -> None:
        def reason(value: object) -> object:
            return junit(value, SOURCE)[0].get("reason")

        self.assertEqual(reason(None), "not-a-string")
        self.assertEqual(reason("plain text, no markup"), "no-xml-elements")
        self.assertEqual(reason("x" * (9 * 1024 * 1024)), "input-too-large")
        hostile = '<testsuite>\r\n<testcase>\r\n<failure message="&#xD800; &#99999999; &bogus; &amp;lt;"/></testcase></testsuite>'
        (fact,) = junit(hostile, SOURCE)
        assert fact["kind"] == "test-failure"
        self.assertEqual(fact["name"], "")
        self.assertEqual(fact["message"], "&bogus; &lt;")
        self.assertIsInstance(junit("<" * 100_000 + "<![CDATA[" * 10_000, SOURCE), list)
        self.assertIsInstance(junit('<a b="' + "<testcase " * 50_000, SOURCE), list)


def attempt_source(attempt: int, job: str, run_id: int, head: str) -> dict[str, object]:
    return {
        **SOURCE,
        "runAttempt": attempt,
        "job": job,
        "runId": run_id,
        "headSha": head,
    }


def failure(
    attempt: int, job: str = "build", run_id: int = 7, head: str = "h"
) -> dict[str, object]:
    return {
        "kind": "test-failure",
        "source": attempt_source(attempt, job, run_id, head),
        "className": "C",
        "name": "t",
    }


def step(
    attempt: int,
    conclusion: str | None,
    job: str = "build",
    run_id: int = 7,
    head: str = "h",
) -> dict[str, object]:
    return {
        "kind": "step",
        "source": attempt_source(attempt, job, run_id, head),
        "job": job,
        "conclusion": conclusion,
    }


class FlakyTestsTest(unittest.TestCase):
    def test_failed_then_passed_later(self) -> None:
        records = [
            failure(1),
            step(1, "failure"),
            step(2, "success"),
            step(2, "skipped"),
            failure(3),
            step(3, "failure"),
            step(4, "success"),
        ]
        self.assertEqual(
            ci_facts.flaky_tests(records),
            [
                {
                    "schemaVersion": 1,
                    "kind": "flaky-test",
                    "runId": "7",
                    "headSha": "h",
                    "job": "build",
                    "className": "C",
                    "name": "t",
                    "failedAttempts": [1, 3],
                    "passedAttempt": 2,
                }
            ],
        )

    def test_run_id_is_normalised_and_pass_between_failures_is_kept(self) -> None:
        records = [failure(1), failure(3), step(2, "success", run_id=7)]
        records[2]["source"] = {**obj(records[2]["source"]), "runId": "7"}
        (flaky,) = rows(ci_facts.flaky_tests(records))
        self.assertEqual(
            (flaky["runId"], flaky["failedAttempts"], flaky["passedAttempt"]),
            ("7", [1, 3], 2),
        )
        self.assertEqual(ci_facts.validate_fact(flaky), [])

    def test_negative_cases(self) -> None:
        cases: dict[str, list[dict[str, object]]] = {
            "never passed": [failure(1), step(1, "failure")],
            "fails every attempt": [failure(1), failure(2), step(2, "failure")],
            "pass is earlier": [failure(2), step(1, "success"), step(2, "failure")],
            "different job": [failure(1), step(2, "success", "other")],
            "different run": [failure(1), step(2, "success", "build", 8)],
            "different head": [failure(1), step(2, "success", "build", 7, "g")],
            "failing step later": [failure(1), step(2, "success"), step(2, "failure")],
            "fails again in pass": [failure(1), step(2, "success"), failure(2)],
            "no conclusion is unknown": [failure(1), step(2, None)],
            "startup failure is unknown": [failure(1), step(2, "startup_failure")],
            "action required is unknown": [failure(1), step(2, "action_required")],
            "cancelled is unknown": [failure(1), step(2, "cancelled")],
            "timed out is unknown": [failure(1), step(2, "timed_out")],
            "neutral is unknown": [failure(1), step(2, "neutral")],
            "all skipped never succeeded": [failure(1), step(2, "skipped")],
            "unknown beside success": [
                failure(1),
                step(2, "success"),
                step(2, "startup_failure"),
            ],
        }
        for label, records in cases.items():
            self.assertEqual(ci_facts.flaky_tests(records), [], label)
        for text in (
            "null",
            '"x"',
            '[null, 3, {"kind": "step"}, {"kind": "test-failure", "source": {}}]',
        ):
            junk = load_json(text)
            self.assertEqual(ci_facts.flaky_tests(junk), [])


def spotless_block(task: str, *files: str) -> str:
    """A Spotless failure as Gradle prints it, with the Execution failed line first (as in the real logs)."""
    lines = [
        f"Execution failed for task '{task}' (registered in build file 'build.gradle.kts')."
    ]
    lines.append("> The following files had format violations:")
    for file in files:
        lines += [
            f"      {file}",
            "          @@ -1 +1 @@",
            "          -a",
            "          +b",
        ]
    lines.append("  Run './gradlew spotlessApply' to fix all violations.")
    return "\n".join(lines) + "\n"


class TaskPathTest(unittest.TestCase):
    def test_malformed_task_paths_are_ignored(self) -> None:
        for line in (
            "> Task :: FAILED",
            "> Task : FAILED",
            "> Task :a: FAILED",
            "> Task ::a FAILED",
            "> Task :a b FAILED",
            "> Task a:b FAILED",
        ):
            self.assertEqual(gradle(line, SOURCE), [], line)
        self.assertEqual(len(gradle("> Task :a:b-c.d FAILED", SOURCE)), 1)


class SpotlessAttributionTest(unittest.TestCase):
    def test_interleaved_blocks_use_their_own_execution_line(self) -> None:
        log = (
            "> Task :a:spotlessKotlinCheck FAILED\n> Task :b:spotlessKotlinCheck FAILED\n"
            + "> Task :a:detekt FAILED\n"
            + spotless_block(":b:spotlessKotlinCheck", "src/B.kt")
            + "> Task :c:compileKotlin FAILED\n"
            + spotless_block(":a:spotlessKotlinCheck", "src/A.kt")
        )
        facts = spotless(log, SOURCE)
        self.assertEqual(
            [(f["task"], f["file"]) for f in facts],
            [
                (":b:spotlessKotlinCheck", "b/src/B.kt"),
                (":a:spotlessKotlinCheck", "a/src/A.kt"),
            ],
        )

    def test_forged_task_line_does_not_override_execution_line(self) -> None:
        log = "> Task :evil:spotlessCheck FAILED\n" + spotless_block(
            ":real:spotlessKotlinCheck", "src/A.kt"
        )
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(log, SOURCE)],
            [(":real:spotlessKotlinCheck", "real/src/A.kt")],
        )

    def test_task_line_is_only_a_fallback(self) -> None:
        log = (
            "> Task :a:spotlessKotlinCheck FAILED\n"
            "> The following files had format violations:\n"
            "    src/A.kt\nRun './gradlew spotlessApply' to fix all violations.\n"
        )
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(log, SOURCE)],
            [(":a:spotlessKotlinCheck", "a/src/A.kt")],
        )

    def test_caused_by_copies_are_skipped_and_never_use_the_fallback(self) -> None:
        caused = "Caused by: org.gradle.api.GradleException: The following files had format violations:\n"
        end = "Run './gradlew spotlessApply' to fix all violations.\n"
        log = (
            "> Task :a:spotlessKotlinCheck FAILED\n> Task :b:spotlessKotlinCheck FAILED\n"
            + spotless_block(":a:spotlessKotlinCheck", "src/A.kt")
            + spotless_block(":b:spotlessKotlinCheck", "src/B.kt")
            + f"{caused}    src/A.kt\n        @@ -1 +1 @@\n        -a\n{end}"
            + f"{caused}    src/B.kt\n{end}"
        )
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(log, SOURCE)],
            [
                (":a:spotlessKotlinCheck", "a/src/A.kt"),
                (":b:spotlessKotlinCheck", "b/src/B.kt"),
            ],
        )
        orphan = (
            "> Task :c:spotlessKotlinCheck FAILED\n" + f"{caused}    src/C.kt\n{end}"
        )
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(orphan, SOURCE)],
            [(None, "src/C.kt")],
        )

    def test_caused_by_copies_are_deduplicated_per_file(self) -> None:
        caused = "Caused by: org.gradle.api.GradleException: The following files had format violations:\n"
        end = "Run './gradlew spotlessApply' to fix all violations.\n"
        log = (
            spotless_block(":a:spotlessKotlinCheck", "src/A.kt", "src/A2.kt")
            + f"{caused}    src/A2.kt\n    src/A.kt\n{end}"
            + f"{caused}    src/A.kt\n{end}"
        )
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(log, SOURCE)],
            [
                (":a:spotlessKotlinCheck", "a/src/A.kt"),
                (":a:spotlessKotlinCheck", "a/src/A2.kt"),
            ],
        )
        partial = log + f"{caused}    src/A.kt\n    src/New.kt\n{end}"
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(partial, SOURCE)][2:],
            [(None, "src/New.kt")],
        )

    def test_execution_line_is_not_reused_by_a_later_block(self) -> None:
        log = spotless_block(":a:spotlessKotlinCheck", "src/A.kt") + (
            "The following files had format violations:\n    src/B.kt\n"
        )
        self.assertEqual(
            [(f["task"], f["file"]) for f in spotless(log, SOURCE)],
            [(":a:spotlessKotlinCheck", "a/src/A.kt"), (None, "src/B.kt")],
        )


class PathTest(unittest.TestCase):
    def test_normalize_path(self) -> None:
        good = {
            "src/A.kt": "src/A.kt",
            "src\\A.kt": "src/A.kt",
            "/home/runner/work/gvy/gvy/src/A.kt": "src/A.kt",
            "D:\\a\\gvy\\gvy\\x\\Y.kt": "x/Y.kt",
        }
        for raw, expected in good.items():
            self.assertEqual(ci_facts.normalize_path(raw), expected, raw)
        for raw in (
            "",
            "/etc/passwd",
            "/Users/me/proj/Main.kt",
            "C:\\x\\Y.kt",
            "D:\\a\\other\\gvy\\x\\Y.kt",
            "a/../../etc/passwd",
            "../../../etc/passwd.kt",
            "a//b",
            "a/./b",
            "a/",
            "x" * 600,
        ):
            self.assertIsNone(ci_facts.normalize_path(raw), raw)

    def test_rejected_paths_in_records(self) -> None:
        (lint,) = detekt("../../../etc/passwd.kt:1:1: m [R]", SOURCE)
        self.assertIsNone(lint["file"])
        self.assertIs(lint["fileRejected"], True)
        self.assertNotIn("/etc/passwd", json.dumps(lint))
        (ok,) = detekt("src/A.kt:1:1: m [R]", SOURCE)
        self.assertIs(ok["fileRejected"], False)
        log = "Execution failed for task ':a:spotlessKotlinCheck'.\n> The following files had format violations:\n"
        log += "      /etc/passwd\n      a/../../etc/passwd\n      src/Ok.kt\n"
        log += "      D:\\a\\gvy\\gvy\\x\\Y.kt\n      C:\\win\\Z.kt\n"
        facts = spotless(log, SOURCE)
        self.assertEqual(
            [(f["file"], f["fileRejected"]) for f in facts],
            [
                (None, True),
                (None, True),
                ("a/src/Ok.kt", False),
                ("x/Y.kt", False),
                (None, True),
            ],
        )
        self.assertNotIn("passwd", json.dumps(facts))


class SanitisingTest(unittest.TestCase):
    def assert_clean(self, facts: list[Row]) -> None:
        for fact in facts:
            for value in fact.values():
                if isinstance(value, str):
                    self.assertIsNone(re.search(r"[\x00-\x1f\x7f-\x9f]", value), fact)

    def test_junit_references_and_literal_escapes(self) -> None:
        xml = (
            '<testsuite name="s&#x1b;[31m"><testcase classname="c&#0;" name="n&#7;m">'
            '<failure type="T&#x1b;]0;x&#7;"><![CDATA[a\x1b[31mred\x1b[0m \x07bell \x1b]0;title\x07done \x85\x7f]]>'
            "&#x1b;[31m&#0;&#1;&#xD800;&#x110000;</failure></testcase></testsuite>"
        )
        (fact,) = junit(xml, SOURCE)
        self.assert_clean([fact])
        self.assertEqual(fact["suite"], "s[31m")
        self.assertEqual(fact["className"], "c")
        self.assertEqual(fact["name"], "nm")
        self.assertEqual(fact["message"], "ared bell done [31m")
        self.assertEqual(fact["type"], "T]0;x")

    def test_other_string_fields(self) -> None:
        line = "src/\x07A.kt:1:1: \x1b]0;t\x07hi\x1b[31m there\x00 [Ru\x7f]"
        self.assertEqual(detekt(line, SOURCE), [])
        (fact,) = detekt(
            "src/A\x07.kt:1:1: \x1b]0;t\x07hi\x1b[31m there\x01 [Rule]", SOURCE
        )
        self.assertEqual(fact["message"], "hi there")
        self.assertIsNone(
            fact["file"]
        )  # A control character rejects the path; it is not cleaned.
        dirty = {"job": "j\x1b[1m\x07", "workflow": "w\x00"}
        self.assertEqual(
            steps(
                {"jobs": [{"name": "a\x07b", "steps": [{"name": "s\x1b[2K"}]}]}, dirty
            )[0]["job"],
            "ab",
        )
        self.assertEqual(ci_facts.make_source(dirty)["job"], "j")

    def test_strings_are_capped_with_an_ellipsis(self) -> None:
        (fact,) = detekt(f"A.kt:1:1: {'x' * 1000} [R{'u' * 600}]", SOURCE)
        self.assertEqual(len(str(fact["message"])), 512)
        self.assertTrue(str(fact["message"]).endswith("…"))
        self.assertEqual(len(str(fact["rule"])), 512)
        self.assertEqual(ci_facts.validate_fact(fact), [])
        (case,) = junit(
            f'<testsuite><testcase name="{"x" * 1000}"><failure message="{"x" * 1000}"/></testcase></testsuite>',
            SOURCE,
        )
        self.assertEqual(len(str(case["name"])), 512)
        self.assertEqual(len(str(case["message"])), 300)
        self.assertEqual(ci_facts.validate_fact(case), [])


class InvisibleCharactersTest(unittest.TestCase):
    def test_bidi_and_invisible_characters_are_removed(self) -> None:
        for point in (
            "&#x202e;",
            "&#xfeff;",
            "&#x2028;",
            "&#x200b;",
            "&#x2066;",
            "&#x2069;",
            "&#x200f;",
        ):
            xml = f'<testsuite name="s"><testcase name="a{point}b"><failure message="x{point}y"/></testcase></testsuite>'
            (fact,) = junit(xml, SOURCE)
            # U+2028 is whitespace, so the message collapse turns it into a space before cleaning.
            expected = "x y" if point == "&#x2028;" else "xy"
            self.assertEqual((fact["name"], fact["message"]), ("ab", expected), point)
        (lint,) = detekt("A.kt:1:1: ev\u202eil\ufeff [R]", SOURCE)
        self.assertEqual(lint["message"], "evil")
        (lint,) = detekt("A\u202e.kt:1:1: m [R]", SOURCE)
        self.assertIs(lint["fileRejected"], True)

    def test_osc_sequences(self) -> None:
        # Terminated (BEL or ST): the whole sequence goes. Unterminated: only the introducer goes.
        self.assertEqual(cleaned("ab\x1b]0;t\x07cd"), "abcd")
        self.assertEqual(cleaned("ab\x1b]0;t\x1b\\cd"), "abcd")
        self.assertEqual(cleaned("ab\x1b]0;title never ends"), "ab0;title never ends")
        self.assertEqual(cleaned("ab\x1b]0;t\x1b[31mcd"), "ab0;tcd")
        self.assertEqual(cleaned("ab\x1b]0;t\ncd"), "ab0;tcd")

    def test_unterminated_osc_does_not_swallow_the_finding(self) -> None:
        (lint,) = detekt("/a.kt:1:1: m x\x1b]0;unterminated [Foo]", SOURCE)
        self.assertEqual((lint["rule"], lint["message"]), ("Foo", "m x0;unterminated"))
        (lint,) = detekt("/a.kt:1:1: m x\x1b]0;title\x07 [Foo]", SOURCE)
        self.assertEqual((lint["rule"], lint["message"]), ("Foo", "m x"))
        (lint,) = detekt("/a.kt:1:1: m x\x1b]0;title\x1b\\ [Foo]", SOURCE)
        self.assertEqual((lint["rule"], lint["message"]), ("Foo", "m x"))

    def test_paths_with_controls_are_rejected_not_cleaned(self) -> None:
        self.assertIsNone(ci_facts.normalize_path("a\x00b.kt"))
        self.assertIsNone(ci_facts.normalize_path("a\x1b[31mb.kt"))
        (lint,) = detekt("a\x00b.kt:1:1: m [R]", SOURCE)
        self.assertEqual((lint["file"], lint["fileRejected"]), (None, True))
        facts = spotless(
            "> The following files had format violations:\n      a\x00b.kt\nRun 'x' to fix all violations.\n",
            SOURCE,
        )
        self.assertEqual(
            [(f["file"], f["fileRejected"]) for f in facts], [(None, True)]
        )


class BoundsTest(unittest.TestCase):
    def test_step_facts_do_not_amplify_a_huge_job_name(self) -> None:
        job = {
            "name": "j" * 1_000_000,
            "steps": [{"name": "s" * 100_000} for _ in range(2000)],
        }
        started = time.perf_counter()
        facts = steps({"jobs": [job]}, SOURCE)
        self.assertLess(
            time.perf_counter() - started, 2.0
        )  # Complexity guard; it took 14 s per-step.
        self.assertEqual(len(facts), 2000)
        self.assertEqual({len(str(f["job"])) for f in facts}, {512})
        self.assertEqual({len(str(f["step"])) for f in facts}, {512})

    def test_step_and_job_caps(self) -> None:
        many_jobs = load_json(
            json.dumps({"jobs": [{"name": str(n), "steps": []} for n in range(10)]})
        )
        many_steps = load_json(
            json.dumps(
                {"jobs": [{"name": "j", "steps": [{"name": "s"}] * 2 + [None] * 10}]}
            )
        )
        with mock.patch.object(ci_facts, "MAX_RECORDS", 3):
            self.assertEqual(reasons(steps(many_jobs, SOURCE)), ["too-many-records"])
            junk_steps = steps(many_steps, SOURCE)
            self.assertEqual(
                (len(junk_steps), reasons(junk_steps)), (3, ["too-many-records"])
            )
            junk = load_json(
                json.dumps({"jobs": [{"name": "j", "steps": [{"name": "s"}] * 10}]})
            )
            self.assertEqual(len(steps(junk, SOURCE)), 4)

    def test_xml_tag_scan_is_not_quadratic(self) -> None:
        xml = '<testsuite><testcase name="a" ' + "b" * 2_000_000 + "><failure/>"
        started = time.perf_counter()
        facts = junit(xml, SOURCE)
        elapsed = time.perf_counter() - started
        self.assertLess(
            elapsed, 2.0
        )  # Complexity guard only: the quadratic scanner took more than 20 s.
        self.assertIn("tag-too-long", reasons(facts))
        for shape in (
            "<t " + 'a=" ' * 20_000 + ">",
            "<t " + "a=b " * 15_000 + ">",
            "<t " + "=" * 60_000 + ">",
        ):
            started = time.perf_counter()
            self.assertIsInstance(
                junit(f"<testsuite>{shape}</testsuite>", SOURCE), list
            )
            self.assertLess(time.perf_counter() - started, 2.0)

    def test_scanning_continues_after_an_oversized_tag(self) -> None:
        xml = (
            f'<testsuite name="s"><testcase name="skipped" {"b" * 70_000}><failure/></testcase>'
            '<testcase classname="c" name="t"><failure message="m"/></testcase></testsuite>'
        )
        facts = junit(xml, SOURCE)
        self.assertEqual(
            [f["name"] for f in facts if f["kind"] == "test-failure"], ["t"]
        )
        self.assertEqual(reasons(facts), ["tag-too-long"])

    def test_attributes_with_quotes_and_odd_spacing(self) -> None:
        xml = "<testsuite name = 's' ><testcase  classname='c' name=\"n\" ><failure message = \"a'b\" type=T /></testcase></testsuite>"
        (fact,) = junit(xml, SOURCE)
        self.assertEqual(
            (fact["className"], fact["name"], fact["message"], fact["type"]),
            ("c", "n", "a'b", None),
        )

    def test_record_cap(self) -> None:
        cases: list[tuple[str, Callable[[], list[Row]]]] = [
            ("gradle", lambda: gradle("> Task :a FAILED\n" * 10, SOURCE)),
            ("detekt", lambda: detekt("A.kt:1:1: m [R]\n" * 10, SOURCE)),
            (
                "spotless",
                lambda: spotless(
                    "The following files had format violations:\n"
                    + "".join(f"    f{n}.kt\n" for n in range(10)),
                    SOURCE,
                ),
            ),
            (
                "junit",
                lambda: junit(
                    "<testsuite>"
                    + "".join(
                        f'<testcase name="t{n}"><failure/></testcase>'
                        for n in range(10)
                    )
                    + "</testsuite>",
                    SOURCE,
                ),
            ),
            (
                "steps",
                lambda: steps(
                    {
                        "jobs": [
                            {
                                "name": "j",
                                "steps": [{"name": str(n)} for n in range(10)],
                            }
                        ]
                    },
                    SOURCE,
                ),
            ),
        ]
        for label, run in cases:
            with mock.patch.object(ci_facts, "MAX_RECORDS", 3):
                facts = run()
            self.assertEqual(len(facts), 4, label)
            self.assertEqual(reasons(facts), ["too-many-records"], label)
            self.assertEqual(facts[-1]["kind"], "parse-error", label)

    def test_log_cap(self) -> None:
        log = "".join(f"> Task :t{n} FAILED\n" for n in range(50))
        with mock.patch.object(ci_facts, "MAX_LOG", 100):
            facts = gradle(log, SOURCE)
            self.assertEqual(reasons(detekt(log, SOURCE)), ["input-truncated"])
            self.assertEqual(reasons(spotless(log, SOURCE)), ["input-truncated"])
        self.assertEqual(reasons(facts), ["input-truncated"])
        self.assertTrue(0 < len(facts) < 10)
        self.assertEqual(reasons(gradle(log, SOURCE)), [])

    def test_every_line_ending_is_understood(self) -> None:
        log = "> Task :a FAILED\r\n> Task :b FAILED\r> Task :c FAILED\n> Task :d FAILED"
        self.assertEqual([f["task"] for f in gradle(log, SOURCE)], ["a", "b", "c", "d"])


def annotation(message: object, level: str = "failure") -> Row:
    return {"annotation_level": level, "message": message, "path": ".github"}


class RunFactTest(unittest.TestCase):
    def job_count(self, jobs_json: object) -> object:
        fact = ci_facts.run_fact(jobs_json, SOURCE, conclusion="cancelled")
        self.assertEqual(ci_facts.validate_fact(fact), [])
        self.assertEqual(fact["conclusion"], "cancelled")
        return fact["jobCount"]

    def test_counts_jobs_and_never_guesses(self) -> None:
        self.assertEqual(self.job_count({"total_count": 0, "jobs": []}), 0)
        self.assertEqual(self.job_count({"jobs": [{"name": "a"}]}), 1)
        # The listing is one page; the total GitHub states is the larger, true count.
        self.assertEqual(self.job_count({"total_count": 150, "jobs": [None]}), 150)
        for unknown in (None, "x", {}, {"jobs": None}, {"total_count": 0}):
            self.assertIsNone(self.job_count(unknown), unknown)


class AnnotationFactsTest(unittest.TestCase):
    def messages(self, *items: object) -> list[object]:
        facts = rows(ci_facts.annotation_facts(list(items), SOURCE, job="build"))
        for fact in facts:
            self.assertEqual(ci_facts.validate_fact(fact), [])
            self.assertEqual(fact["job"], "build")
        return [fact["message"] for fact in facts]

    def test_only_failure_annotations_with_text_are_kept(self) -> None:
        self.assertEqual(
            self.messages(
                annotation("No space left on device"),
                annotation("label will migrate", "notice"),
                annotation("cache miss", "warning"),
                annotation(""),
                annotation(None),
                "x",
            ),
            ["No space left on device"],
        )

    def test_message_is_the_cleaned_and_bounded_first_line(self) -> None:
        self.assertEqual(
            self.messages(annotation("\n\x1b[31mlost\x07\r\n   at Frame()")), ["lost"]
        )
        # A lone surrogate cannot be written as UTF-8.
        self.assertEqual(self.messages(annotation("a\ud800b")), ["ab"])
        (long,) = self.messages(annotation("x" * 100_000))
        self.assertEqual(len(str(long)), ci_facts.MAX_FIELD)

    def test_annotations_are_capped_and_a_bad_response_is_reported(self) -> None:
        many = [annotation(str(n)) for n in range(ci_facts.MAX_ANNOTATIONS + 1)]
        facts = rows(ci_facts.annotation_facts(many, SOURCE, job="j"))
        self.assertEqual(len(facts), ci_facts.MAX_ANNOTATIONS + 1)
        self.assertEqual(facts[-1]["reason"], "annotations-truncated")
        bad = rows(ci_facts.annotation_facts({"message": "x"}, SOURCE, job="j"))
        self.assertEqual([f["reason"] for f in bad], ["annotations-invalid"])


class ValidateFactTest(unittest.TestCase):
    def all_records(self) -> list[object]:
        records: list[object] = []
        for source in (SOURCE, NULL_SOURCE):
            records += steps(jobs_fixture(), source)
            records += rows(ci_facts.job_facts(jobs_fixture(), source))
            records += rows(
                [ci_facts.run_fact(jobs_fixture(), source, conclusion="failure")]
            )
            records += rows(
                ci_facts.annotation_facts([annotation("m")], source, job="j")
            )
            records += junit(fixture("junit-failures.xml"), source)
            for run_id in ("49587093877", "49646323740", "48996726123"):
                log = real_log(run_id)
                records += gradle(log, source)
                records += detekt(log, source)
                records += spotless(log, source)
        records += junit("<testsuite>", SOURCE)
        records += ci_facts.flaky_tests(
            [failure(1), step(1, "failure"), step(2, "success")]
        )
        return records

    def test_every_fixture_record_is_valid(self) -> None:
        records = self.all_records()
        for record in records:
            self.assertEqual(ci_facts.validate_fact(record), [], record)
        kinds = {obj(record)["kind"] for record in records}
        self.assertEqual(kinds, set(ci_facts.FIELD_TYPES))

    def test_rejects_malformed(self) -> None:
        good = dict(gradle("> Task :a:b FAILED", SOURCE)[0])
        lint = dict(detekt("A.kt:1:2: m [R]", SOURCE)[0])
        flaky = dict(
            rows(
                ci_facts.flaky_tests(
                    [failure(1), step(1, "failure"), step(2, "success")]
                )
            )[0]
        )
        self.assertEqual(ci_facts.validate_fact(flaky), [])
        bad: list[object] = [
            None,
            "x",
            [],
            {},
            {**good, "schemaVersion": 2},
            {**good, "schemaVersion": True},
            {**good, "kind": "nope"},
            {**good, "source": None},
            {**good, "source": {**SOURCE, "runAttempt": "1"}},
            {**good, "source": {"runId": 1}},
            {**good, "extra": 1},
            {**good, "task": 3},
            {**good, "module": None},
            {**lint, "line": 1.5},
            {**lint, "line": True},
            {**lint, "tool": "ktlint"},
            {**lint, "fileRejected": "yes"},
            {**lint, "fileRejected": None},
            {**lint, "file": 3},
            {**lint, "rule": "r" * 513},
            {
                **dict(junit(fixture("junit-failures.xml"), SOURCE)[0]),
                "message": "m" * 301,
            },
            {**flaky, "source": SOURCE},
            {**flaky, "failedAttempts": [1, "2"]},
            {**flaky, "failedAttempts": 1},
            {**flaky, "kind": "flaky"},
            {
                **dict(steps(jobs_fixture(), SOURCE)[0]),
                "durationSeconds": float("nan"),
            },
            # Beyond float range: math.isfinite would raise OverflowError instead of rejecting it.
            {**dict(steps(jobs_fixture(), SOURCE)[0]), "durationSeconds": 10**400},
            {
                **dict(steps(jobs_fixture(), SOURCE)[0]),
                "kind": 10**5000,
            },  # repr would raise.
            {**dict(steps(jobs_fixture(), SOURCE)[0]), "kind": "k" * 100_000},
        ]
        for record in bad:
            self.assertNotEqual(ci_facts.validate_fact(record), [], record)
        del good["task"]
        self.assertNotEqual(ci_facts.validate_fact(good), [])

    def test_schema_and_validator_agree(self) -> None:
        schema = obj(load_json(SCHEMA.read_text(encoding="utf-8")))
        defs = obj(schema["$defs"])
        refs = [str(obj(ref)["$ref"]) for ref in arr(schema["oneOf"])]
        kinds = sorted(ref.rsplit("/", 1)[1] for ref in refs)
        self.assertEqual(kinds, sorted(ci_facts.FIELD_TYPES))
        for kind in kinds:
            definition = obj(defs[kind])
            props = obj(definition["properties"])
            envelope = ["schemaVersion", "kind"]
            if kind not in ci_facts.NO_SOURCE_KINDS:
                envelope.append("source")
            expected = [*envelope, *ci_facts.FIELD_TYPES[kind]]
            self.assertEqual(
                sorted(map(str, arr(definition["required"]))), sorted(expected), kind
            )
            self.assertEqual(sorted(props), sorted(expected), kind)
            self.assertIs(definition["additionalProperties"], False)
            for field, spec in ci_facts.FIELD_TYPES[kind].items():
                prop = obj(props[field])
                self.assertEqual(spec, joined_type(prop), f"{kind}.{field}")
                allowed = ci_facts.ENUMS.get(f"{kind}.{field}")
                self.assertEqual(prop.get("enum"), list(allowed) if allowed else None)
                limit = ci_facts.MAX_LENGTHS.get(f"{kind}.{field}", ci_facts.MAX_FIELD)
                holder = obj(prop["items"]) if spec.endswith("[]") else prop
                self.assertEqual(
                    holder.get("maxLength"),
                    limit if "string" in spec else None,
                    f"{kind}.{field}",
                )
                if spec == "string[]":
                    self.assertEqual(prop.get("maxItems"), ci_facts.MAX_LABELS)
        source_props = obj(obj(defs["source"])["properties"])
        self.assertEqual(list(source_props), list(ci_facts.SOURCE_KEYS))
        for key, spec in ci_facts.SOURCE_TYPES.items():
            prop = obj(source_props[key])
            self.assertEqual(spec, joined_type(prop), key)
            self.assertEqual(prop.get("maxLength"), 512 if "string" in spec else None)
        self.assertNotIn("mjs", str(schema["description"]))


if __name__ == "__main__":
    _ = unittest.main()
