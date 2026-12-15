# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for the pure CI fact parsers, using excerpts of real failed lint runs as fixtures."""

import json
import unittest
from pathlib import Path
from typing import cast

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
NULL_SOURCE: dict[str, object] = dict.fromkeys(SOURCE)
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


def joined_type(raw: object) -> str:
    """Render a schema `type` as the validator's spec: `string|integer?` (a trailing ? marks null)."""
    names = [str(name) for name in arr(raw)] if isinstance(raw, list) else [str(raw)]
    return "|".join(name for name in names if name != "null") + (
        "?" if "null" in names else ""
    )


def fixture(name: str) -> str:
    return (FIXTURES / name).read_text(encoding="utf-8")


def jobs_fixture() -> object:
    parsed: object = json.loads(fixture("jobs.json"))
    return parsed


def real_log(run_id: str) -> str:
    return fixture(f"console-{run_id}.txt")


class StepFactsTest(unittest.TestCase):
    def test_fixture(self) -> None:
        facts = ci_facts.step_facts(jobs_fixture(), SOURCE)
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
        for value in (
            None,
            "",
            5,
            [],
            {},
            {"jobs": "x"},
            {"jobs": [None, 1, {"name": 3}, {"name": "j"}]},
        ):
            self.assertEqual(ci_facts.step_facts(value, SOURCE), [], value)

    def test_hostile(self) -> None:
        hostile = {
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
        facts = ci_facts.step_facts(hostile, None)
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
        facts = ci_facts.gradle_task_failures(log, SOURCE)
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
        facts = ci_facts.gradle_task_failures(real_log("48996726123"), SOURCE)
        self.assertEqual(
            [f["taskPath"] for f in facts], [":gls:spotlessKotlinCheck", ":gls:detekt"]
        )

    def test_empty(self) -> None:
        self.assertEqual(ci_facts.gradle_task_failures("", SOURCE), [])
        self.assertEqual(ci_facts.gradle_task_failures(None, SOURCE), [])
        self.assertEqual(ci_facts.gradle_task_failures({"x": 1}, SOURCE), [])

    def test_hostile(self) -> None:
        hostile = (
            "\x1b[1m> Task :a:b FAILED\x1b[0m\r\n> Task :c FAILED  \r\n> Task :ignored UP-TO-DATE\r\n"
            f"> Task FAILED\r\n{LONG}\r\n> Task :x:{LONG} FAILED"
        )
        facts = ci_facts.gradle_task_failures(hostile, SOURCE)
        self.assertEqual([f["taskPath"] for f in facts], [":a:b", ":c"])


class DetektFindingsTest(unittest.TestCase):
    def test_real_log_49646323740(self) -> None:
        """Run 49646323740: detekt TooManyFunctions and ReturnCount in :build-tool:detekt, each printed once."""
        facts = ci_facts.detekt_findings(real_log("49646323740"), SOURCE)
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
        facts = ci_facts.detekt_findings(real_log("48996726123"), SOURCE)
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
        self.assertEqual(ci_facts.detekt_findings(real_log("49587093877"), SOURCE), [])

    def test_brackets_in_message_and_path_forms(self) -> None:
        line = "src/A.kt:3:1: Pattern [a-z][0-9] and [b] are bad [MyRule]"
        (fact,) = ci_facts.detekt_findings(line, SOURCE)
        self.assertEqual(
            (fact["rule"], fact["message"], fact["file"]),
            ("MyRule", "Pattern [a-z][0-9] and [b] are bad", "src/A.kt"),
        )
        (script,) = ci_facts.detekt_findings(
            "/home/runner/work/gvy/gvy/build.gradle.kts:1:2: m [R]", SOURCE
        )
        self.assertEqual(script["file"], "build.gradle.kts")
        self.assertEqual(
            ci_facts.repo_relative("D:\\a\\gvy\\gvy\\src\\Main.kt"), "src/Main.kt"
        )
        self.assertEqual(
            ci_facts.repo_relative("/Users/me/proj/Main.kt"), "/Users/me/proj/Main.kt"
        )

    def test_empty(self) -> None:
        self.assertEqual(ci_facts.detekt_findings("", SOURCE), [])
        self.assertEqual(ci_facts.detekt_findings(None, SOURCE), [])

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
        facts = ci_facts.detekt_findings(hostile, SOURCE)
        self.assertEqual(
            [(f["file"], f["message"]) for f in facts], [("A.kt", "ansi message")]
        )


class SpotlessViolationsTest(unittest.TestCase):
    def test_real_log_49587093877(self) -> None:
        """Run 49587093877: one violation, printed twice (What went wrong and the stack trace), reported once."""
        facts = ci_facts.spotless_violations(real_log("49587093877"), SOURCE)
        self.assertEqual(len(facts), 1)
        self.assertEqual(facts[0]["file"], PROCESS_STARTS)
        self.assertEqual(facts[0]["task"], ":build-tool:spotlessKotlinCheck")
        self.assertEqual(facts[0]["tool"], "spotless")

    def test_real_log_49646323740(self) -> None:
        """Run 49646323740: a spotless failure next to the detekt failures; diff lines are not files."""
        facts = ci_facts.spotless_violations(real_log("49646323740"), SOURCE)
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
        facts = ci_facts.spotless_violations(real_log("48996726123"), SOURCE)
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
        facts = ci_facts.spotless_violations(log, SOURCE)
        self.assertEqual([f["file"] for f in facts], ["a/b/src/A.kt", "a/b/src/B.kt"])

    def test_root_task_and_unassociated_task(self) -> None:
        root = "> Task :spotlessKotlinCheck FAILED\nCaused by: org.gradle.api.GradleException: The following files had format violations:\n    src/A.kt\nRun './gradlew spotlessApply' to fix all violations.\n"
        self.assertEqual(
            [
                (f["task"], f["file"])
                for f in ci_facts.spotless_violations(root, SOURCE)
            ],
            [(":spotlessKotlinCheck", "src/A.kt")],
        )
        other = "Execution failed for task ':lintOnly'.\n> The following files had format violations:\n      E.kt\n\nFAILURE: next\n      Not.kt\n"
        self.assertEqual(
            [
                (f["task"], f["file"])
                for f in ci_facts.spotless_violations(other, SOURCE)
            ],
            [(None, "E.kt")],
        )

    def test_empty(self) -> None:
        self.assertEqual(ci_facts.spotless_violations("", SOURCE), [])
        self.assertEqual(ci_facts.spotless_violations(42, SOURCE), [])

    def test_hostile(self) -> None:
        hostile = (
            "\x1b[1mThe following files had format violations:\x1b[0m\r\n    "
            + LONG
            + "\r\n    \t\r\n  Run 'x' to fix these violations.\r\nThe following files had format violations:"
        )
        facts = ci_facts.spotless_violations(hostile, SOURCE)
        self.assertEqual(len(facts), 1)
        self.assertEqual(len(facts[0]["file"]), 8188)


class JunitFailuresTest(unittest.TestCase):
    def test_fixture(self) -> None:
        facts = ci_facts.junit_failures(fixture("junit-failures.xml"), SOURCE)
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
        (fact,) = ci_facts.junit_failures(xml, SOURCE)
        assert fact["kind"] == "test-failure"
        self.assertEqual(len(fact["message"]), 300)
        self.assertTrue(fact["message"].startswith("<b> <raw> & ]]>"))
        self.assertIsNone(fact["type"])

    def test_truncated(self) -> None:
        text = fixture("junit-failures.xml")
        facts = ci_facts.junit_failures(text[: text.index(">trace") + 6], SOURCE)
        self.assertEqual(
            [f["kind"] for f in facts], ["test-failure", "test-failure", "parse-error"]
        )
        self.assertEqual(facts[-1].get("reason"), "unclosed-elements")
        for cut in (
            '<testsuite><testcase name="a"><failure message="x',
            '<testsuite><testcase name="a"><failure><![CDATA[never ends',
        ):
            self.assertEqual(
                ci_facts.junit_failures(cut, SOURCE)[-1].get("reason"), "truncated-xml"
            )

    def test_empty(self) -> None:
        self.assertEqual(ci_facts.junit_failures("", SOURCE), [])
        self.assertEqual(ci_facts.junit_failures("  \n", SOURCE), [])

    def test_hostile(self) -> None:
        def reason(value: object) -> object:
            return ci_facts.junit_failures(value, SOURCE)[0].get("reason")

        self.assertEqual(reason(None), "not-a-string")
        self.assertEqual(reason("plain text, no markup"), "no-xml-elements")
        self.assertEqual(reason("x" * (9 * 1024 * 1024)), "input-too-large")
        hostile = '<testsuite>\r\n<testcase>\r\n<failure message="&#xD800; &#99999999; &bogus; &amp;lt;"/></testcase></testsuite>'
        (fact,) = ci_facts.junit_failures(hostile, SOURCE)
        assert fact["kind"] == "test-failure"
        self.assertEqual(fact["name"], "")
        self.assertEqual(fact["message"], "&#xD800; &#99999999; &bogus; &lt;")
        ci_facts.junit_failures("<" * 100_000 + "<![CDATA[" * 10_000, SOURCE)
        ci_facts.junit_failures('<a b="' + "<testcase " * 50_000, SOURCE)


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
    attempt: int, conclusion: str, job: str = "build", run_id: int = 7, head: str = "h"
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
                    "runId": 7,
                    "headSha": "h",
                    "className": "C",
                    "name": "t",
                    "failedAttempts": [1, 3],
                    "passedAttempt": 2,
                }
            ],
        )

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
        }
        for label, records in cases.items():
            self.assertEqual(ci_facts.flaky_tests(records), [], label)
        for junk in (
            None,
            "x",
            [None, 3, {"kind": "step"}, {"kind": "test-failure", "source": {}}],
        ):
            self.assertEqual(ci_facts.flaky_tests(junk), [])


class ValidateFactTest(unittest.TestCase):
    def all_records(self) -> list[object]:
        records: list[object] = []
        for source in (SOURCE, NULL_SOURCE):
            records += ci_facts.step_facts(jobs_fixture(), source)
            records += ci_facts.junit_failures(fixture("junit-failures.xml"), source)
            for run_id in ("49587093877", "49646323740", "48996726123"):
                log = real_log(run_id)
                records += ci_facts.gradle_task_failures(log, source)
                records += ci_facts.detekt_findings(log, source)
                records += ci_facts.spotless_violations(log, source)
        records += ci_facts.junit_failures("<testsuite>", SOURCE)
        return records

    def test_every_fixture_record_is_valid(self) -> None:
        records = self.all_records()
        for record in records:
            self.assertEqual(ci_facts.validate_fact(record), [], record)
        kinds = {record["kind"] for record in records if isinstance(record, dict)}
        self.assertEqual(kinds, set(ci_facts.FIELD_TYPES))

    def test_rejects_malformed(self) -> None:
        good = dict(ci_facts.gradle_task_failures("> Task :a:b FAILED", SOURCE)[0])
        lint = dict(ci_facts.detekt_findings("A.kt:1:2: m [R]", SOURCE)[0])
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
            {
                **dict(ci_facts.step_facts(jobs_fixture(), SOURCE)[0]),
                "durationSeconds": float("nan"),
            },
        ]
        for record in bad:
            self.assertNotEqual(ci_facts.validate_fact(record), [], record)
        del good["task"]
        self.assertNotEqual(ci_facts.validate_fact(good), [])

    def test_schema_and_validator_agree(self) -> None:
        schema = obj(json.loads(SCHEMA.read_text(encoding="utf-8")))
        defs = obj(schema["$defs"])
        refs = [str(obj(ref)["$ref"]) for ref in arr(schema["oneOf"])]
        kinds = sorted(ref.rsplit("/", 1)[1] for ref in refs)
        self.assertEqual(kinds, sorted(ci_facts.FIELD_TYPES))
        for kind in kinds:
            definition = obj(defs[kind])
            props = obj(definition["properties"])
            expected = ["schemaVersion", "kind", "source", *ci_facts.FIELD_TYPES[kind]]
            self.assertEqual(
                sorted(map(str, arr(definition["required"]))), sorted(expected), kind
            )
            self.assertEqual(sorted(props), sorted(expected), kind)
            self.assertIs(definition["additionalProperties"], False)
            for field, spec in ci_facts.FIELD_TYPES[kind].items():
                prop = obj(props[field])
                self.assertEqual(spec, joined_type(prop["type"]), f"{kind}.{field}")
                allowed = ci_facts.ENUMS.get(f"{kind}.{field}")
                self.assertEqual(prop.get("enum"), list(allowed) if allowed else None)
        source_props = obj(obj(defs["source"])["properties"])
        self.assertEqual(list(source_props), list(ci_facts.SOURCE_KEYS))
        for key, spec in ci_facts.SOURCE_TYPES.items():
            self.assertEqual(spec, joined_type(obj(source_props[key])["type"]), key)


if __name__ == "__main__":
    unittest.main()
