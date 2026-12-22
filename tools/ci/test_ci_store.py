# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for the incremental daily fact store, through the in-memory fake GitHub."""

import contextlib
import io
import json
import os
import subprocess
import tempfile
import unittest
from collections.abc import Iterable, Sequence
from dataclasses import replace
from datetime import date
from pathlib import Path
from typing import cast, final
from unittest import mock

from tools.ci import ci_observe, ci_report
from tools.ci.ci_observe import GitHubError, RunInfo, StoreError
from tools.ci.test_ci_observe import FakeGitHub, run_info

TODAY = date(2026, 12, 18)


def dated(run_id: int, created: str, attempt: int = 1) -> RunInfo:
    return replace(run_info(run_id, attempt), created_at=created, conclusion="success")


def lines(path: Path) -> list[dict[str, object]]:
    return [json.loads(x) for x in path.read_text("utf-8").splitlines()]


@final
class StoreTest(unittest.TestCase):
    def __init__(self, method: str = "runTest") -> None:
        super().__init__(method)
        self.store = Path()
        self.fake = FakeGitHub()

    def setUp(self) -> None:  # pyright: ignore[reportImplicitOverride] — typing.override requires Python 3.12+
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.store = Path(tmp.name) / "store"
        self.fake = FakeGitHub()
        self.fake.runs = [
            dated(1, "2026-12-02T10:00:00Z"),
            dated(2, "2026-11-30T23:59:59Z"),
        ]

    def run_collect(self, today: date = TODAY) -> int:
        return ci_observe.collect_to_store(
            self.fake, self.store, workflow="ci.yml", limit=10, today=today
        )[1]

    def runs_in(self, name: str, *, kind: str = "facts") -> list[object]:
        """Run ids of the records in a day file: the facts of each run, or only its one ``run`` record."""
        return [
            cast("dict[str, object]", r["source"])["runId"]
            for r in lines(self.store / name)
            if (r["kind"] == "run") == (kind == "run")
        ]

    def put_state(self, text: str) -> None:
        self.store.mkdir(exist_ok=True)
        _ = (self.store / "state.json").write_text(text, "utf-8")

    def state(self) -> dict[str, list[object]]:
        text = (self.store / "state.json").read_text("utf-8")
        return cast("dict[str, dict[str, list[object]]]", json.loads(text))["runs"]

    def test_unreadable_annotations_neither_block_a_run_nor_its_rerun(self) -> None:
        failed = {"id": 9, "name": "j", "conclusion": "failure"}
        self.fake.jobs[(1, 1)] = self.fake.jobs[(1, 2)] = {"jobs": [failed]}
        self.fake.annotations[9] = GitHubError("forbidden")
        for attempt in (1, 2):
            self.fake.runs[0] = dated(1, "2026-12-02T10:00:00Z", attempt)
            _ = self.run_collect()
            self.assertEqual([attempt, "2026-12-02"], self.state()["1"])
            records = lines(self.store / "facts-2026-12-02.ndjson")
            self.assertEqual(attempt, sum(r["kind"] == "job" for r in records))
            self.assertEqual(
                ["annotations-unavailable"],
                [r["reason"] for r in records if r["kind"] == "parse-error"],
            )
        self.fake.job_calls.clear()
        _ = self.run_collect()
        self.assertEqual([], self.fake.job_calls)

    def test_a_rerun_replaces_the_run_record(self) -> None:
        self.fake.jobs[(1, 1)] = {"total_count": 0, "jobs": []}
        _ = self.run_collect()
        self.assertEqual([1], self.runs_in("facts-2026-12-02.ndjson", kind="run"))
        self.assertEqual([], self.runs_in("facts-2026-12-02.ndjson"))
        self.fake.runs[0] = dated(1, "2026-12-02T10:00:00Z", attempt=2)
        _ = self.run_collect()
        (record,) = [
            r
            for r in lines(self.store / "facts-2026-12-02.ndjson")
            if r["kind"] == "run"
        ]
        self.assertEqual(cast("dict[str, object]", record["source"])["runAttempt"], 2)
        self.assertEqual(record["jobCount"], 1)

    def test_first_run_splits_days_and_writes_state(self) -> None:
        _ = self.run_collect()
        self.assertEqual({1}, set(self.runs_in("facts-2026-12-02.ndjson")))
        self.assertEqual({2}, set(self.runs_in("facts-2026-11-30.ndjson")))
        self.assertEqual({"1": [1, "2026-12-02"], "2": [1, "2026-11-30"]}, self.state())

    def test_second_run_with_nothing_new_makes_no_calls(self) -> None:
        _ = self.run_collect()
        before = {p.name: p.read_bytes() for p in self.store.iterdir()}
        self.fake.job_calls.clear()
        self.assertEqual(2, self.run_collect())  # Both runs counted as skipped.
        self.assertEqual([], self.fake.job_calls)
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.store.iterdir()})

    def test_new_attempt_replaces_old_records(self) -> None:
        _ = self.run_collect()
        self.fake.runs[0] = dated(1, "2026-12-02T10:00:00Z", attempt=2)
        self.fake.job_calls.clear()
        _ = self.run_collect()
        self.assertEqual({(1, 1), (1, 2)}, set(self.fake.job_calls))
        records = lines(self.store / "facts-2026-12-02.ndjson")
        attempts = [
            cast("dict[str, object]", r["source"])["runAttempt"]
            for r in records
            if r["kind"] == "job"
        ]
        self.assertEqual([1, 2], sorted(cast("list[int]", attempts)))
        self.assertEqual([2, "2026-12-02"], self.state()["1"])

    def test_moved_creation_day_leaves_no_copy_behind(self) -> None:
        _ = self.run_collect()
        self.fake.runs[0] = dated(1, "2026-12-03T00:00:00Z", attempt=2)
        _ = self.run_collect()
        self.assertEqual([], lines(self.store / "facts-2026-12-02.ndjson"))
        self.assertEqual({1}, set(self.runs_in("facts-2026-12-03.ndjson")))

    def test_incomplete_runs_are_skipped_and_not_recorded(self) -> None:
        self.fake.runs[0] = replace(self.fake.runs[0], status="in_progress")
        _ = self.run_collect()
        self.assertEqual(["2"], list(self.state()))

    def test_failed_run_is_written_but_retried(self) -> None:
        self.fake.jobs[(1, 1)] = GitHubError("boom")
        _ = self.run_collect()
        self.assertEqual(["2"], list(self.state()))
        self.assertEqual(
            ["parse-error", "run"],
            [r["kind"] for r in lines(self.store / "facts-2026-12-02.ndjson")],
        )
        self.fake.jobs.clear()
        self.fake.job_calls.clear()
        _ = self.run_collect()
        self.assertEqual([(1, 1)], self.fake.job_calls)
        self.assertEqual(
            {"run", "job"},
            {str(r["kind"]) for r in lines(self.store / "facts-2026-12-02.ndjson")},
        )
        self.assertEqual(["1", "2"], list(self.state()))

    def test_retry_moves_partial_first_collection_to_creation_day(self) -> None:
        self.fake.runs = [
            replace(dated(1, "", 2), updated_at="2026-12-09T00:00:00Z"),
            dated(2, "2026-12-09T00:00:00Z"),
        ]
        self.fake.jobs[(1, 2)] = GitHubError("transient")
        _ = self.run_collect()
        self.assertEqual(["2"], list(self.state()))
        self.assertCountEqual([1, 1, 2], self.runs_in("facts-2026-12-09.ndjson"))

        self.fake.runs[0] = dated(1, "2026-12-02T10:00:00Z", 2)
        self.fake.jobs.clear()
        _ = self.run_collect()
        self.assertEqual([2], self.runs_in("facts-2026-12-09.ndjson"))
        self.assertEqual([1, 1], self.runs_in("facts-2026-12-02.ndjson"))
        self.assertEqual([2, "2026-12-02"], self.state()["1"])

    def test_a_permanent_error_does_not_make_the_run_refetched_forever(self) -> None:
        attempt = ci_observe.MAX_ATTEMPTS + 1
        self.fake.runs = [dated(1, "2026-12-02T10:00:00Z", attempt)]
        _ = self.run_collect()
        reasons = [
            r["reason"]
            for r in lines(self.store / "facts-2026-12-02.ndjson")
            if r["kind"] == "parse-error"
        ]
        self.assertEqual(["attempts-truncated"], reasons)
        self.assertEqual({"1": [attempt, "2026-12-02"]}, self.state())

    def test_old_runs_are_not_collected_and_state_is_pruned(self) -> None:
        _ = self.run_collect()
        self.fake.runs = [
            dated(3, "2027-04-20T00:00:00Z"),
            dated(4, "2026-12-01T00:00:00Z"),
        ]
        self.fake.job_calls.clear()
        _ = self.run_collect(date(2027, 5, 1))
        self.assertEqual([(3, 1)], self.fake.job_calls)
        self.assertEqual(["3"], list(self.state()))

    def test_missing_created_at_uses_state_then_updated_at_else_skips(self) -> None:
        _ = self.run_collect()
        self.fake.runs = [
            replace(dated(1, "", 2), updated_at="2026-12-09T00:00:00Z"),
            replace(dated(5, ""), updated_at="2026-12-09T00:00:00Z"),
            dated(6, ""),
        ]
        self.fake.job_calls.clear()
        with contextlib.redirect_stderr(io.StringIO()):
            _ = self.run_collect()
        self.assertEqual({(1, 1), (1, 2), (5, 1)}, set(self.fake.job_calls))
        self.assertEqual(
            "2026-12-02", self.state()["1"][1]
        )  # State's day wins over updated_at.
        self.assertEqual("2026-12-09", self.state()["5"][1])
        self.assertNotIn("6", self.state())

    def test_crash_between_data_and_state_neither_loses_nor_duplicates(self) -> None:
        real = ci_observe._atomic_write  # pyright: ignore[reportPrivateUsage]

        def only_data(path: Path, chunks: list[str]) -> None:
            if path.name == "state.json" and json.loads("".join(chunks))["runs"]:
                raise OSError("crash")
            real(path, chunks)

        self.fake.runs[0] = replace(dated(1, ""), updated_at="2026-12-09T00:00:00Z")
        with (
            mock.patch.object(ci_observe, "_atomic_write", only_data),
            self.assertRaises(OSError),
        ):
            _ = self.run_collect()
        self.assertEqual({}, self.state())
        self.assertEqual([1], self.runs_in("facts-2026-12-09.ndjson"))
        self.fake.runs[0] = dated(1, "2026-12-02T10:00:00Z")
        _ = self.run_collect()
        self.assertEqual([], self.runs_in("facts-2026-12-09.ndjson"))
        self.assertEqual([1], self.runs_in("facts-2026-12-02.ndjson"))
        self.assertEqual([2], self.runs_in("facts-2026-11-30.ndjson"))

    def test_interrupted_move_retries_using_the_earlier_known_day(self) -> None:
        self.fake.runs = [replace(dated(1, ""), updated_at="2026-12-09T00:00:00Z")]
        self.fake.jobs[(1, 1)] = GitHubError("transient")
        _ = self.run_collect()
        self.fake.jobs.clear()
        self.fake.runs = [dated(1, "2026-12-02T10:00:00Z")]
        real = ci_observe._atomic_write  # pyright: ignore[reportPrivateUsage]

        def interrupted(path: Path, chunks: list[str]) -> None:
            if path.name == "state.json" and json.loads("".join(chunks))["runs"]:
                raise OSError("crash")
            real(path, chunks)

        with (
            mock.patch.object(ci_observe, "_atomic_write", interrupted),
            self.assertRaises(OSError),
        ):
            _ = self.run_collect()
        self.fake.runs = [replace(dated(1, ""), updated_at="2026-12-10T00:00:00Z")]
        _ = self.run_collect()
        self.assertEqual([1], self.runs_in("facts-2026-12-02.ndjson"))
        self.assertEqual([], self.runs_in("facts-2026-12-09.ndjson"))

    def test_malformed_state_fails_closed(self) -> None:
        ok = '[1, "2026-01-01"]'
        bad = [
            "not json",
            "[]",
            "[" * 100_000,
            '{"version": 2, "runs": {}}',
            '{"version": true, "runs": {}}',
            '{"version": 1.0, "runs": {}}',
            '{"version": 1, "runs": {}, "extra": 1}',
            '{"version": 1, "runs": {}, "pending": {"1": ["2026-13-01"]}}',
            '{"version": 1, "runs": {}, "pending": {"1": ["2026-12-20"]}}',
            '{"version": 1, "runs": {}, "pending": {"1": []}}',
            '{"version": 1, "runs": {}, "pending": {"x": ["2026-12-01"]}}',
            '{"version": 1, "version": 1, "runs": {}}',
            '{"version": 1, "runs": {"x": ' + ok + "}}",
            '{"version": 1, "runs": {"' + "1" * 5000 + '": ' + ok + "}}",
            '{"version": 1, "runs": {"1": [true, "2026-01-01"]}}',
            '{"version": 1, "runs": {"1": [1, "2026-13-01"]}}',
            '{"version": 1, "runs": {"1": [1, "2026-12-20"]}}',
            '{"version": 1, "runs": {"1": [0, "2026-01-01"]}}',
            '{"version": 1, "runs": {"1": [1, "2026-01-01", 3]}}',
        ]
        for text in bad:
            with self.subTest(text=text[:60]):
                self.put_state(text)
                with self.assertRaises(StoreError):
                    _ = self.run_collect()
                self.assertEqual([], self.fake.job_calls)
        self.put_state('{"version": 1, "runs": {}}' + " " * ci_observe.MAX_STATE_BYTES)
        with self.assertRaises(StoreError):
            _ = self.run_collect()

    def test_links_and_devices_are_refused_without_reading(self) -> None:
        outside = self.store.parent / "outside.json"
        _ = outside.write_text('{"version": 1, "runs": {}}', "utf-8")
        self.store.mkdir()
        targets = [outside, Path("/dev/zero")]
        for name in ("state.json", "facts-2026-12-02.ndjson"):
            for target in targets:
                with self.subTest(name=name, target=target):
                    (self.store / name).unlink(missing_ok=True)
                    (self.store / name).symlink_to(target)
                    with self.assertRaises(StoreError) as caught:
                        _ = self.run_collect()
                    self.assertIn(name, str(caught.exception))
                    (self.store / name).unlink()
        self.assertIsNone(ci_observe.read_regular(self.store / "nothing", 10))

    def test_idle_collection_prunes_expired_state(self) -> None:
        self.fake.runs = []
        self.put_state(
            '{"version": 1, "runs": {"5": [1, "2025-01-01"], "6": [1, "2026-12-01"]}}'
        )
        _ = self.run_collect()
        self.assertEqual({"6": [1, "2026-12-01"]}, self.state())

    def test_state_over_the_reader_limit_is_refused_before_any_write(self) -> None:
        runs = {str(n): [1, "2026-12-01"] for n in range(11, 14)}
        self.put_state(json.dumps({"version": 1, "runs": runs}))
        with (
            mock.patch.object(ci_observe, "MAX_STATE_RUNS", 3),
            self.assertRaisesRegex(StoreError, "would exceed"),
        ):
            _ = self.run_collect()
        self.assertEqual([], list(self.store.glob("facts-*")))

    def test_day_file_over_the_reader_limit_is_refused_before_any_write(self) -> None:
        with (
            mock.patch.object(ci_observe, "MAX_DAY_BYTES", 10),
            self.assertRaisesRegex(StoreError, "size limits"),
        ):
            _ = self.run_collect()
        self.assertEqual([], list(self.store.glob("facts-*")))

    def test_a_run_listed_twice_is_collected_once(self) -> None:
        self.fake.runs = [dated(1, "2026-12-02T10:00:00Z")] * 2
        _ = self.run_collect()
        self.assertEqual([1], self.runs_in("facts-2026-12-02.ndjson"))

    def test_fifo_is_refused_as_not_a_regular_file(self) -> None:
        self.store.mkdir()
        fifo = self.store / "pipe"
        os.mkfifo(fifo)
        with self.assertRaisesRegex(StoreError, "not a regular file"):
            _ = ci_observe.read_regular(fifo, 10)

    def test_state_rejects_leading_zero_run_ids(self) -> None:
        self.put_state('{"version": 1, "runs": {"01": [1, "2026-12-02"]}}')
        with self.assertRaisesRegex(StoreError, "malformed run id"):
            _ = self.run_collect()

    def test_future_dated_run_is_not_collected(self) -> None:
        self.fake.runs = [dated(3, "2026-12-30T10:00:00Z")]
        _ = self.run_collect()
        self.assertFalse((self.store / "facts-2026-12-30.ndjson").exists())
        self.assertFalse((self.store / "state.json").exists())

    def test_cli_reports_malformed_state_with_exit_1(self) -> None:
        self.put_state("{")
        err = io.StringIO()

        def runner(
            args: Sequence[str], timeout: float
        ) -> subprocess.CompletedProcess[bytes]:
            _ = timeout
            return subprocess.CompletedProcess(args, 0, b"", b"")

        argv = [
            "collect",
            "--repo",
            "o/r",
            "--workflow",
            "ci.yml",
            "--store",
            str(self.store),
        ]
        with contextlib.redirect_stderr(err):
            code = ci_observe.main(argv, runner)
        self.assertEqual(1, code)
        self.assertIn("state.json", err.getvalue())

    def test_invalid_record_in_a_day_file_fails_closed(self) -> None:
        _ = self.run_collect()
        _ = (self.store / "facts-2026-12-02.ndjson").write_text(
            '{"kind": "job"}\n', "utf-8"
        )
        self.fake.runs[0] = dated(1, "2026-12-02T10:00:00Z", attempt=2)
        with self.assertRaises(StoreError):
            _ = self.run_collect()

    def test_report_reads_newest_days_and_ignores_links(self) -> None:
        _ = self.run_collect()
        _ = (self.store / "other.txt").write_text("ignored", "utf-8")
        (self.store / "facts-2026-12-09.ndjson").symlink_to(
            self.store / "facts-2026-12-02.ndjson"
        )
        for days, expected, note in ((30, [2, 1], ""), (1, [1], "1 older")):
            out, err = io.StringIO(), io.StringIO()
            loaded: ci_report.Records = []
            real = ci_report.load_records

            def spy(
                chunks: Iterable[bytes | None],
            ) -> tuple[ci_report.Records, int, int]:
                result = real(chunks)  # noqa: B023
                loaded.extend(result[0])  # noqa: B023
                return result

            with (
                contextlib.redirect_stdout(out),
                contextlib.redirect_stderr(err),
                mock.patch.object(ci_report, "load_records", spy),
            ):
                code = ci_report.report_command(self.store, "json", 5, days=days)
            self.assertEqual(0, code)
            seen = [
                cast("dict[str, dict[str, int]]", r)["source"]["runId"]
                for r in loaded
                if r["kind"] == "job"
            ]
            self.assertEqual(expected, seen)
            self.assertIn(note, err.getvalue())

    def test_day_files_accepts_only_strict_day_names(self) -> None:
        self.store.mkdir()
        for name in (
            "facts-2026-12-01.ndjson",
            "facts-2026-12-02.ndjson",
            "facts-tmp.ndjson",
            "facts-2026-12.ndjson",
            "facts-2026-12-03.ndjson.bak",
            "facts-2026-13-45.ndjson",
        ):
            _ = (self.store / name).write_text("", "utf-8")
        files, older = ci_report.day_files(self.store, 1)
        self.assertEqual(["facts-2026-12-02.ndjson"], [f.name for f in files])
        self.assertEqual(1, older)
        for days in (0, -1):
            self.assertEqual(([], 2), ci_report.day_files(self.store, days))

    def test_report_reads_one_day_file_at_a_time(self) -> None:
        _ = self.run_collect()
        reads: list[Path] = []
        real = ci_report.read_regular

        def spy_read(path: Path, cap: int) -> bytes | None:
            reads.append(path)
            return real(path, cap)

        def spy_load(
            chunks: Iterable[bytes | None],
        ) -> tuple[ci_report.Records, int, int]:
            it = iter(chunks)
            _ = next(it)
            self.assertEqual(1, len(reads), "second day file read before needed")
            _ = list(it)
            self.assertEqual(2, len(reads))
            return [], 0, 0

        with (
            contextlib.redirect_stdout(io.StringIO()),
            mock.patch.object(ci_report, "read_regular", spy_read),
            mock.patch.object(ci_report, "load_records", spy_load),
        ):
            self.assertEqual(0, ci_report.report_command(self.store, "json", 5))

    def test_report_refuses_symlink_special_and_oversized_files(self) -> None:
        self.store.mkdir()
        target = self.store.parent / "target.ndjson"
        _ = target.write_text("{}\n", "utf-8")
        link = self.store.parent / "link.ndjson"
        link.symlink_to(target)
        big = self.store.parent / "big.ndjson"
        _ = big.write_text("x" * 100, "utf-8")
        fifo = self.store.parent / "pipe.ndjson"
        os.mkfifo(fifo)
        for path in (link, self.store.parent / "missing.ndjson", big, fifo):
            err = io.StringIO()
            with (
                contextlib.redirect_stdout(io.StringIO()),
                contextlib.redirect_stderr(err),
                mock.patch.object(ci_report, "MAX_FILE_BYTES", 10),
            ):
                code = ci_report.report_command(path, "json", 5)
            self.assertEqual(1, code, path.name)
            self.assertIn("cannot read", err.getvalue())

    def test_a_bad_later_day_leaves_earlier_days_and_state_unchanged(self) -> None:
        self.store.mkdir()
        _ = (self.store / "facts-2026-12-02.ndjson").write_text(
            '{"kind": "job"}\n', "utf-8"
        )
        with self.assertRaises(StoreError):
            _ = self.run_collect()
        self.assertFalse((self.store / "facts-2026-11-30.ndjson").exists())
        self.assertFalse((self.store / "state.json").exists())

    def test_retryable_failure_on_new_attempt_preserves_prior_complete_facts(
        self,
    ) -> None:
        _ = self.run_collect()
        self.fake.runs[0] = dated(1, "2026-12-02T10:00:00Z", attempt=2)
        self.fake.jobs[(1, 1)] = GitHubError("transient")
        _ = self.run_collect()
        self.assertEqual([1, "2026-12-02"], self.state()["1"])
        records = lines(self.store / "facts-2026-12-02.ndjson")
        job_attempts = [
            cast("dict[str, object]", r["source"])["runAttempt"]
            for r in records
            if r["kind"] == "job"
        ]
        self.assertEqual([1], job_attempts)
        self.assertTrue(
            any(
                r["kind"] == "parse-error" and r.get("reason") == "github-error"
                for r in records
            )
        )
        # A consecutive retryable failure replaces the prior retryable error instead of accumulating duplicates.
        _ = self.run_collect()
        records_after = lines(self.store / "facts-2026-12-02.ndjson")
        retry_errors = [
            r
            for r in records_after
            if r["kind"] == "parse-error" and r.get("reason") == "github-error"
        ]
        self.assertEqual(1, len(retry_errors))
        self.assertEqual(
            [1],
            [
                cast("dict[str, object]", r["source"])["runAttempt"]
                for r in records_after
                if r["kind"] == "job"
            ],
        )

    def test_retryable_errors_move_between_days_without_losing_complete_facts(
        self,
    ) -> None:
        _ = self.run_collect()
        self.fake.jobs[(1, 2)] = GitHubError("transient")
        for day in ("2026-12-03", "2026-12-04"):
            self.fake.runs[0] = dated(1, f"{day}T00:00:00Z", 2)
            _ = self.run_collect()
            self.assertEqual([1, "2026-12-02"], self.state()["1"])
            self.assertEqual([1], self.runs_in("facts-2026-12-02.ndjson"))
            self.assertEqual(
                ["parse-error"],
                [r["kind"] for r in lines(self.store / f"facts-{day}.ndjson")],
            )
        self.assertEqual([], self.runs_in("facts-2026-12-03.ndjson"))
        self.fake.jobs.clear()
        self.fake.runs[0] = dated(1, "2026-12-05T00:00:00Z", 2)
        _ = self.run_collect()
        for day in ("2026-12-02", "2026-12-03", "2026-12-04"):
            self.assertEqual([], self.runs_in(f"facts-{day}.ndjson"))
        self.assertEqual([1, 1], self.runs_in("facts-2026-12-05.ndjson"))

    def test_day_file_over_record_cap_is_refused_even_when_replacing_its_run(
        self,
    ) -> None:
        _ = self.run_collect()
        self.fake.runs[0] = dated(1, "2026-12-02T10:00:00Z", attempt=2)
        day_path = self.store / "facts-2026-12-02.ndjson"
        single = day_path.read_text("utf-8").splitlines()[0]
        _ = day_path.write_text(f"{single}\n{single}\n{single}\n", "utf-8")
        with (
            mock.patch.object(ci_report, "MAX_RECORDS", 2),
            self.assertRaises(StoreError),
        ):
            _ = self.run_collect()

    def test_out_of_range_state_entry_is_rejected_before_writing(self) -> None:
        self.fake.runs = [dated(1, "2026-12-02T10:00:00Z", attempt=1001)]
        with self.assertRaises(StoreError):
            _ = self.run_collect()
        self.assertEqual([], list(self.store.iterdir()))

        self.fake.runs = [dated(10**16, "2026-12-02T10:00:00Z", attempt=1)]
        with self.assertRaises(StoreError):
            _ = self.run_collect()
        self.assertEqual([], list(self.store.iterdir()))

    def test_atomic_write_fsyncs_parent_directory(self) -> None:
        self.store.mkdir()
        with mock.patch.object(ci_observe, "_fsync_dir") as fsync_dir:
            _ = self.run_collect()
        self.assertGreaterEqual(fsync_dir.call_count, 3)
        for call in fsync_dir.call_args_list:
            self.assertEqual((self.store,), call.args)


if __name__ == "__main__":
    _ = unittest.main()
