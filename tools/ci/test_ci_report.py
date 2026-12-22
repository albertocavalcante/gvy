# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for the CI report: small in-memory records, no network and no real time."""

import contextlib
import io
import json
import tempfile
import unittest
from collections.abc import Iterable, Mapping
from pathlib import Path
from typing import cast
from unittest import mock

from tools.ci import ci_observe, ci_report

Record = Mapping[str, object]


def src(run: int, attempt: int = 1, job: str | None = None) -> dict[str, object]:
    return {
        "runId": run,
        "runAttempt": attempt,
        "workflow": "CI",
        "job": job,
        "headSha": "a" * 40,
        "event": "push",
    }


def step(
    run: int,
    job: str,
    name: str,
    number: int,
    conclusion: str,
    seconds: float | None = 1.0,
    attempt: int = 1,
) -> Record:
    return {
        "schemaVersion": 1, "kind": "step", "source": src(run, attempt), "job": job, "step": name,
        "number": number, "conclusion": conclusion, "durationSeconds": seconds,
    }  # fmt: skip


def test_failure(
    run: int, name: str, job: str = "artifact-1", attempt: int = 1
) -> Record:
    return {
        "schemaVersion": 1, "kind": "test-failure", "source": src(run, attempt, job), "suite": "S",
        "className": "C", "name": name, "outcome": "failure", "type": None, "message": "m",
    }  # fmt: skip


def lint(run: int, rule: str, file: str) -> Record:
    return {
        "schemaVersion": 1, "kind": "lint-finding", "source": src(run, 1, "lint"), "tool": "detekt",
        "rule": rule, "file": file, "fileRejected": False, "line": 1, "column": 1, "message": "m",
    }  # fmt: skip


def gradle(run: int, path: str) -> Record:
    module, task = path.strip(":").rsplit(":", 1)
    return {"schemaVersion": 1, "kind": "gradle-task-failure", "source": src(run, 1, "g"), "taskPath": path, "module": module, "task": task}  # fmt: skip


def report(records: Iterable[Record], top: int = 10) -> ci_report.Report:
    return ci_report.build_report(list(records), top=top)


def names(rows: Iterable[ci_report.Ranked]) -> list[tuple[str, int, int]]:
    return [(r.name, r.runs, r.count) for r in rows]


class RankingTest(unittest.TestCase):
    def test_tests_rank_by_distinct_runs_not_raw_count(self) -> None:
        records = [
            test_failure(1, "wide", f"j{n}") for n in range(5)
        ]  # one run, five matrix legs
        records += [test_failure(2, "narrow"), test_failure(3, "narrow")]
        self.assertEqual(
            names(report(records).tests), [("C > narrow", 2, 2), ("C > wide", 1, 5)]
        )

    def test_ties_are_broken_by_name(self) -> None:
        records = [
            gradle(1, ":b:test"),
            gradle(2, ":a:test"),
            gradle(1, ":a:test"),
            gradle(2, ":b:test"),
        ]
        self.assertEqual(
            [r.name for r in report(records).gradle_tasks], [":a:test", ":b:test"]
        )
        self.assertEqual(
            [r.name for r in report(reversed(records)).gradle_tasks],
            [":a:test", ":b:test"],
        )

    def test_only_the_latest_attempt_decides_failure(self) -> None:
        records = [
            step(1, "j", "s", 1, "failure"), step(1, "j", "s", 1, "success", attempt=2),
            step(2, "j", "s", 1, "success"), step(2, "j", "s", 1, "failure", attempt=2),
            step(3, "j", "s", 1, "cancelled"),
        ]  # fmt: skip
        result = report(records)
        self.assertEqual((result.runs, result.failed_runs), (3, 1))
        self.assertEqual(names(result.first_failures), [("j / s", 1, 1)])

    def test_first_failing_step_is_the_lowest_number_per_job(self) -> None:
        records = [
            step(1, "j", "late", 9, "failure"), step(1, "j", "early", 2, "failure"),
            step(1, "k", "late", 9, "failure"), step(2, "j", "early", 2, "failure"),
        ]  # fmt: skip
        self.assertEqual(
            names(report(records).first_failures),
            [("j / early", 2, 2), ("k / late", 1, 1)],
        )

    def test_aggregate_jobs_are_excluded_from_ranking_and_counted(self) -> None:
        gate = "Validation Check"
        records = [
            step(1, gate, "gate", 3, "failure"), step(1, "j", "s", 2, "failure"),
            step(2, gate, "gate", 3, "failure"), step(2, "j", "s", 2, "failure"),
            step(3, gate, "gate", 3, "failure"),
        ]  # fmt: skip
        result = report(records)
        self.assertEqual(names(result.first_failures), [("j / s", 2, 2)])
        self.assertEqual(
            (result.aggregate_failed_runs, result.aggregate_only_runs), (3, 1)
        )
        text = ci_report.render_text(result)
        self.assertIn("failed in 3 runs; 1 runs failed only there", text)
        self.assertEqual(names(result.aggregate_only_steps), [(f"{gate} / gate", 1, 1)])
        data = cast("dict[str, object]", json.loads(ci_report.render_json(result)))
        self.assertEqual(data["aggregate_only_runs"], 1)
        self.assertEqual(data["aggregate_jobs"], [gate])

    def test_cancelled_runs_are_not_failed_runs(self) -> None:
        gate = "Validation Check"
        records = [
            # Superseded: work jobs cancelled, only the gate fails on them.
            step(1, "j", "s", 2, "cancelled"), step(1, gate, "g", 3, "failure"),
            step(4, "j", "s", 2, "cancelled"), step(4, gate, "g", 3, "failure"),
            # A work step failed and another job was cancelled: still a failed run.
            step(2, "j", "s", 2, "failure"), step(2, "k", "t", 2, "cancelled"),
            # A rerun that was not cancelled: only the latest attempt counts.
            step(3, "j", "s", 2, "cancelled", attempt=1), step(3, "j", "s", 2, "failure", attempt=2),
        ]  # fmt: skip
        result = report(records)
        self.assertEqual(
            (result.failed_runs, result.cancelled_runs, result.cancelled_with_failures),
            (2, 2, 1),
        )
        self.assertEqual(names(result.first_failures), [("j / s", 2, 2)])
        self.assertEqual(result.aggregate_only_runs, 0)
        self.assertIn(
            "1 also cancelled), cancelled without a work failure: 2",
            ci_report.render_text(result),
        )

    def test_aggregate_job_set_can_be_extended(self) -> None:
        records = [step(1, "j", "s", 2, "failure"), step(1, "k", "s", 2, "failure")]
        result = ci_report.build_report(records, aggregate_jobs=frozenset({"j"}))
        self.assertEqual(names(result.first_failures), [("k / s", 1, 1)])
        self.assertEqual(result.aggregate_only_runs, 0)

    def test_gate_fixed_by_a_rerun_and_two_gates(self) -> None:
        gate = "Validation Check"
        records = [
            step(1, gate, "g", 3, "failure", attempt=1), step(1, gate, "g", 3, "success", attempt=2),
            step(1, "j", "s", 2, "failure", attempt=2),
            step(2, gate, "g", 3, "failure"), step(2, "other gate", "h", 1, "failure"),
        ]  # fmt: skip
        result = ci_report.build_report(
            records, aggregate_jobs=frozenset({gate, "other gate"})
        )
        self.assertEqual(names(result.first_failures), [("j / s", 1, 1)])
        self.assertEqual(
            (result.aggregate_failed_runs, result.aggregate_only_runs), (1, 1)
        )
        self.assertEqual(
            names(result.aggregate_only_steps),
            [(f"{gate} / g", 1, 1), ("other gate / h", 1, 1)],
        )

    def test_detekt_rules_list_top_files(self) -> None:
        records = [
            lint(1, "R", "a.kt"),
            lint(1, "R", "a.kt"),
            lint(2, "R", "b.kt"),
            lint(2, "S", "c.kt"),
        ]
        rules = report(records, top=1).detekt_rules
        self.assertEqual([(r.name, r.runs, r.count) for r in rules], [("R", 2, 3)])
        self.assertEqual(names(rules[0].files), [("a.kt", 1, 2)])

    def test_slowest_steps_use_the_median(self) -> None:
        records = [
            step(n, "j", "s", 1, "success", d)
            for n, d in enumerate((1.0, 2.0, 100.0), 1)
        ]
        records += [
            step(9, "j", "t", 2, "success", 50.0),
            step(9, "j", "u", 3, "success", None),
        ]
        timings = [
            (t.name, t.median_seconds, t.samples) for t in report(records).slowest_steps
        ]
        self.assertEqual(timings, [("j / t", 50.0, 1), ("j / s", 2.0, 3)])

    def test_slowest_steps_with_equal_medians_sort_by_name(self) -> None:
        records = [
            step(1, "j", "b", 1, "success", 5.0),
            step(1, "j", "a", 2, "success", 5.0),
        ]
        for ordered in (records, records[::-1]):
            names_ = [t.name for t in report(ordered).slowest_steps]
            self.assertEqual(names_, ["j / a", "j / b"])


def job(
    run: int,
    name: str,
    queued: float | None,
    labels: list[str],
    conclusion: str = "success",
    attempt: int = 1,
) -> Record:
    return {
        "schemaVersion": 1, "kind": "job", "source": src(run, attempt), "job": name, "conclusion": conclusion,
        "queuedSeconds": queued, "durationSeconds": 1.0, "runnerLabels": labels, "runnerName": None,
        "runnerGroup": None,
    }  # fmt: skip


def ended(run: int, name: str, conclusion: str = "failure", attempt: int = 1) -> Record:
    return job(run, name, 1.0, ["l"], conclusion, attempt)


def note(run: int, name: str, message: str, attempt: int = 1) -> Record:
    return {
        "schemaVersion": 1, "kind": "job-annotation", "source": src(run, attempt), "job": name,
        "message": message,
    }  # fmt: skip


def run_record(
    run: int, conclusion: str | None, jobs: int | None, attempt: int = 1
) -> Record:
    return {
        "schemaVersion": 1, "kind": "run", "source": src(run, attempt), "conclusion": conclusion, "jobCount": jobs,
    }  # fmt: skip


BUDGET = "The job was not started because an Actions budget is preventing further use."
PAYMENT = "The job was not started because recent account payments have failed or your spending limit needs to be increased."
DISK = (
    "System.IO.IOException: No space left on device : '/home/runner/_diag/Worker.log'"
)
LOST = "The self-hosted runner lost communication with the server. Verify the machine is running."


class FailedJobTest(unittest.TestCase):
    def test_a_failed_job_without_a_failed_step_fails_the_run(self) -> None:
        records = [
            ended(1, "build"),
            ended(2, "build", "timed_out"),
            ended(3, "build", "success"),
        ]
        result = report(records)
        self.assertEqual((result.runs, result.failed_runs), (3, 2))
        self.assertEqual(
            names(result.first_failures), [("build / (no failed step)", 2, 2)]
        )

    def test_a_job_and_its_failed_step_count_once(self) -> None:
        result = report([ended(1, "j"), step(1, "j", "s", 2, "failure")])
        self.assertEqual(result.failed_runs, 1)
        self.assertEqual(names(result.first_failures), [("j / s", 1, 1)])

    def test_only_the_latest_attempt_of_a_job_counts(self) -> None:
        records = [ended(1, "j", attempt=1), ended(1, "j", "success", attempt=2)]
        records += [ended(2, "j", "success", attempt=1), ended(2, "j", attempt=2)]
        # Attempt 2 has no steps, so the steps of attempt 1 must not decide.
        records += [step(3, "j", "s", 1, "failure"), ended(3, "j", "success", 2)]
        self.assertEqual(report(records).failed_runs, 1)

    def test_superseded_runs_stay_cancelled(self) -> None:
        gate = "Validation Check"
        records = [
            ended(1, "j", "cancelled"), ended(1, gate), step(1, gate, "g", 3, "failure"),
            ended(2, "j", "cancelled"), ended(2, "k"),
            ended(3, "j", "cancelled"),
        ]  # fmt: skip
        result = report(records)
        self.assertEqual(
            (result.failed_runs, result.cancelled_runs, result.cancelled_with_failures),
            (1, 2, 1),
        )

    def test_causes_come_from_annotations_of_failed_work_jobs(self) -> None:
        records = [
            ended(1, "a"), note(1, "a", BUDGET), ended(1, "b"), note(1, "b", BUDGET),
            ended(2, "a"), note(2, "a", PAYMENT), ended(3, "a"), note(3, "a", DISK),
            ended(4, "a"), note(4, "a", "Process completed with exit code 1."), note(4, "a", LOST),
            step(5, "a", "s", 1, "failure"), note(5, "a", "Process completed with exit code 1."),
            ended(6, "a"),
            # Neither a passing job, an earlier attempt nor an aggregate job explains a failure.
            ended(7, "a", "success"), note(7, "a", DISK),
            ended(8, "a", attempt=1), note(8, "a", DISK), ended(8, "a", attempt=2),
            ended(9, "Validation Check"), note(9, "Validation Check", DISK),
        ]  # fmt: skip
        result = report(records)
        self.assertEqual(
            names(result.failure_causes),
            [
                ("cause not known, no failed step", 2, 2),
                ("Actions budget reached", 1, 2),
                ("payment failed or spending limit reached", 1, 1),
                ("runner disk full", 1, 1),
                ("runner lost contact", 1, 1),
                ("step failed", 1, 1),
            ],
        )
        self.assertIn("runner disk full", ci_report.render_text(result))

    def test_an_annotation_explains_a_failed_step(self) -> None:
        records = [step(1, "a", "s", 1, "failure"), note(1, "a", DISK)]
        self.assertEqual(
            names(report(records).failure_causes), [("runner disk full", 1, 1)]
        )

    def test_annotations_explain_only_their_own_job(self) -> None:
        records = [ended(1, "a"), note(1, "a", DISK), ended(1, "b")]
        self.assertEqual(
            names(report(records).failure_causes),
            [("cause not known, no failed step", 1, 1), ("runner disk full", 1, 1)],
        )

    def test_a_rerun_without_jobs_decides_alone(self) -> None:
        records = [
            ended(1, "j"), note(1, "j", DISK), run_record(1, "startup_failure", 0, attempt=2),
            ended(2, "j"), run_record(2, "cancelled", 0, attempt=2),
            # Attempt 2 could not be read, so attempt 1 is the latest evidence.
            ended(3, "j"), run_record(3, "failure", None, attempt=2),
        ]  # fmt: skip
        result = report(records)
        self.assertEqual((result.runs, result.failed_runs), (3, 2))
        self.assertEqual(
            names(result.failure_causes),
            [
                ("cause not known, no failed step", 1, 1),
                ("run failed before any job", 1, 1),
            ],
        )

    def test_a_run_collected_twice_counts_once(self) -> None:
        records = [run_record(1, "startup_failure", 0)] * 2
        self.assertEqual(report(records).failed_runs, 1)

    def test_runs_without_jobs_are_listed_and_failures_among_them_count(self) -> None:
        records = [
            run_record(1, "cancelled", 0), run_record(2, "cancelled", 0), run_record(3, "startup_failure", 0),
            run_record(4, "failure", None), run_record(5, "success", 2), ended(5, "j", "success"),
        ]  # fmt: skip
        result = report(records)
        self.assertEqual((result.runs, result.failed_runs), (5, 1))
        self.assertEqual(result.cancelled_runs, 0)
        self.assertEqual(
            names(result.runs_without_jobs),
            [("cancelled", 2, 2), ("startup_failure", 1, 1)],
        )
        self.assertEqual(
            names(result.failure_causes), [("run failed before any job", 1, 1)]
        )


class RunnerWaitTest(unittest.TestCase):
    def test_skipped_jobs_do_not_count(self) -> None:
        records = [job(1, "a", 60.0, ["mac"]), job(2, "b", 0.0, ["mac"], "skipped")]
        waits = report(records).longest_waits
        self.assertEqual([(w.median_seconds, w.samples) for w in waits], [(60.0, 1)])

    def test_groups_by_label_set_with_median_max_and_samples(self) -> None:
        records = [
            job(1, "a", 10.0, ["self-hosted", "mac"]),
            job(2, "b", 7200.0, ["mac", "self-hosted"]),
            job(3, "a", 7300.0, ["mac", "self-hosted"]),
            job(4, "a", 3.0, ["ubuntu-latest"]),
            job(5, "a", None, ["ubuntu-latest"]),
            job(6, "c", 1.0, []),
        ]
        waits = report(records).longest_waits
        self.assertEqual(
            [(w.labels, w.jobs, w.median_seconds, w.max_seconds, w.samples) for w in waits],
            [
                ("mac, self-hosted", "a, b", 7200.0, 7300.0, 3),
                ("ubuntu-latest", "a", 3.0, 3.0, 1),
                ("(none)", "c", 1.0, 1.0, 1),
            ],
        )  # fmt: skip
        self.assertIn("max=7300.0s n=3", ci_report.render_text(report(records)))


class FlakyTest(unittest.TestCase):
    def test_gap_is_stated_when_tests_cannot_be_matched_to_jobs(self) -> None:
        result = report([test_failure(1, "t"), step(1, "build", "s", 1, "failure")])
        self.assertEqual((result.flaky, result.flaky_gap), ((), ci_report.FLAKY_GAP))

    def test_flaky_tests_come_from_ci_facts_when_jobs_match(self) -> None:
        records = [
            step(1, "build", "s", 1, "failure"), test_failure(1, "t", job="build"),
            step(1, "build", "s", 1, "success", attempt=2),
        ]  # fmt: skip
        result = report(records)
        self.assertIsNone(result.flaky_gap)
        self.assertEqual(names(result.flaky), [("C > t", 1, 1)])

    def test_no_test_failures_is_not_a_gap(self) -> None:
        self.assertIsNone(report([step(1, "j", "s", 1, "success")]).flaky_gap)


class LoadTest(unittest.TestCase):
    def test_invalid_lines_are_counted_and_skipped(self) -> None:
        good = json.dumps(gradle(1, ":a:test")).encode()
        bad_fact = json.dumps({"kind": "step"}).encode()
        lines = [
            good,
            b"not json",
            bad_fact,
            b"\n",
            b'{"a": ' + b"9" * 5000 + b"}",
            b"[" * 100_000,
            None,
            good,
        ]
        records, invalid, dropped = ci_report.load_records(lines)
        self.assertEqual((len(records), invalid, dropped), (2, 5, 0))

    def test_over_long_lines_are_skipped_whole(self) -> None:
        good = json.dumps(gradle(1, ":a:test")).encode() + b"\n"
        data = good + b"x" * (ci_report.MAX_LINE_BYTES * 3) + b"\n" + good
        records, invalid, _ = ci_report.load_records(
            ci_report.bounded_lines(io.BytesIO(data))
        )
        self.assertEqual((len(records), invalid), (2, 1))

    def test_record_cap(self) -> None:
        line = json.dumps(gradle(1, ":a:test")).encode()
        with mock.patch.object(ci_report, "MAX_RECORDS", 2):
            records, invalid, dropped = ci_report.load_records([line] * 5)
        self.assertEqual((len(records), invalid, dropped), (2, 0, 3))


class RenderTest(unittest.TestCase):
    def test_text_has_no_control_characters(self) -> None:
        text = ci_report.render_text(report([gradle(1, ":a:\x1b[31mtest\x07\n:b:x")]))
        self.assertTrue(all(c.isprintable() or c == "\n" for c in text))
        self.assertIn(":a:?[31mtest?", text)

    def test_json_is_ascii_and_round_trips(self) -> None:
        text = ci_report.render_json(report([test_failure(1, "caf\u00e9\u2028")]))
        self.assertTrue(text.isascii())
        self.assertEqual(json.loads(text)["tests"][0]["name"], "C > caf\u00e9\u2028")

    def test_empty_report_renders(self) -> None:
        text = ci_report.render_text(report([]))
        self.assertIn("runs: 0, failed: 0", text)
        self.assertIn("  none", text)


class CommandTest(unittest.TestCase):
    def run_cli(self, argv: list[str]) -> tuple[int, str]:
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
            code = ci_observe.main(argv)
        return code, out.getvalue()

    def test_report_subcommand_reads_a_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "facts.ndjson"
            _ = path.write_text(
                json.dumps(gradle(1, ":a:test")) + "\nbroken\n", "utf-8"
            )
            code, text = self.run_cli(
                ["report", "--in", str(path), "--format", "json", "--top", "3"]
            )
            self.assertEqual((code, json.loads(text)["invalid_lines"]), (0, 1))
            code, text = self.run_cli(["report", "--in", str(Path(tmp) / "missing")])
            self.assertEqual((code, text), (1, ""))

    def test_aggregate_job_option_extends_the_set(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "facts.ndjson"
            _ = path.write_text(json.dumps(step(1, "j", "s", 2, "failure")), "utf-8")
            argv = ["report", "--in", str(path), "--format", "json"]
            data = cast("dict[str, object]", json.loads(self.run_cli(argv)[1]))
            self.assertEqual(data["aggregate_only_runs"], 0)
            data = cast(
                "dict[str, object]",
                json.loads(self.run_cli([*argv, "--aggregate-job", "j"])[1]),
            )
            self.assertEqual(data["aggregate_only_runs"], 1)
            self.assertEqual(data["aggregate_jobs"], ["Validation Check", "j"])
            blank = cast(
                "dict[str, object]",
                json.loads(
                    self.run_cli(
                        [*argv, "--aggregate-job", "", "--aggregate-job", " "]
                    )[1]
                ),
            )
            self.assertEqual(blank["aggregate_jobs"], ["Validation Check"])

    def test_top_is_bounded(self) -> None:
        for top in ("0", "101"):
            self.assertEqual(self.run_cli(["report", "--in", "x", "--top", top])[0], 2)


if __name__ == "__main__":
    _ = unittest.main()
