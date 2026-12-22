# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Tests for in-memory artifact reading and the NDJSON writer: no network, no real ``gh``, no sleeping."""

import io
import json
import struct
import subprocess
import tempfile
import tracemalloc
import unittest
import warnings
import zipfile
import zlib
from collections import Counter
from collections.abc import Callable, Iterator, Mapping, Sequence
from dataclasses import replace
from pathlib import Path
from typing import cast, final
from unittest import mock

from tools.ci import ci_facts, ci_observe
from tools.ci.ci_observe import (
    ArtifactInfo,
    ArtifactLimits,
    ArtifactListing,
    GhCli,
    GitHubError,
    RunInfo,
)

# Some zipfile versions warn about duplicate or overlapping entries; the tests build both on purpose.
warnings.filterwarnings("ignore", message="Duplicate name|Overlapped entries")
FIXTURES = Path(__file__).resolve().parent / "fixtures" / "ci-facts"
JOBS = cast("object", json.loads((FIXTURES / "jobs.json").read_text("utf-8")))
OK_JOBS: object = {
    "jobs": [
        {
            "name": "build",
            "conclusion": "success",
            "steps": [{"name": "Build", "number": 1, "conclusion": "success"}],
        }
    ]
}
CONSOLE = (FIXTURES / "console-48996726123.txt").read_text("utf-8")
JUNIT = (FIXTURES / "junit-failures.xml").read_text("utf-8")
SMALL = ArtifactLimits(
    compressed=10_000,
    entries=5,
    directory=1_000,
    log=2_000,
    xml=2_000,
    total=3_000,
    ratio=20,
    ratio_floor=500,
)
LOOSE = ArtifactLimits(log=1_000, total=2_500, ratio=10_000, ratio_floor=10_000)
Entries = Mapping[str, str | bytes] | Sequence[tuple[str, str | bytes]]


def make_zip(
    entries: Entries,
    *,
    symlink: str | None = None,
    compression: int = zipfile.ZIP_DEFLATED,
) -> bytes:
    pairs = entries.items() if isinstance(entries, Mapping) else entries
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", compression) as archive:
        for name, data in pairs:
            archive.writestr(name, data)
        if symlink is not None:
            info = zipfile.ZipInfo(symlink)
            info.external_attr = 0o120777 << 16
            archive.writestr(info, "console.log")
    return buffer.getvalue()


def patch(data: bytes, local: tuple[int, bytes], central: tuple[int, bytes]) -> bytes:
    """Overwrite header bytes at an offset in the first local and first central record."""
    out = bytearray(data)
    for marker, (offset, new) in ((b"PK\x03\x04", local), (b"PK\x01\x02", central)):
        at = out.find(marker)
        out[at + offset : at + offset + len(new)] = new
    return bytes(out)


def central_record(name: bytes, offset: int = 0, crc: int = 0, size: int = 0) -> bytes:
    return struct.pack(
        "<4s6HIII5HII", b"PK\x01\x02", 20, 20, 0, 0, 0, 0, crc, size, size,
        len(name), 0, 0, 0, 0, 0, offset,
    ) + name  # fmt: skip


def end_record(count: int, size: int, offset: int) -> bytes:
    return struct.pack("<4sHHHHIIH", b"PK\x05\x06", 0, 0, count, count, size, offset, 0)


def zip64_tail(at: int, count: int, size: int, offset: int, end: bytes) -> bytes:
    """Zip64 end record and locator for a directory ending at ``at``, then the given plain end record."""
    end64 = struct.pack(
        "<4sQHHIIQQQQ", b"PK\x06\x06", 44, 45, 45, 0, 0, count, count, size, offset
    )
    return end64 + struct.pack("<4sIQI", b"PK\x06\x07", 0, at, 1) + end


SATURATED = struct.pack(
    "<4sHHHHIIH", b"PK\x05\x06", 0, 0, *([0xFFFF] * 2), *([0xFFFFFFFF] * 2), 0
)


def raw_zip(
    records: Sequence[bytes], local: bytes = b"", claimed: int | None = None
) -> bytes:
    """Local data plus central records; ``claimed`` lets the end record lie about the entry count."""
    central = b"".join(records)
    count = len(records) if claimed is None else claimed
    return local + central + end_record(count, len(central), len(local))


def stored_local(name: bytes, data: bytes) -> bytes:
    head = struct.pack(
        "<4s5H3I2H", b"PK\x03\x04", 20, 0, 0, 0, 0, zlib.crc32(data), len(data), len(data), len(name), 0
    )  # fmt: skip
    return head + name + data


def to_zip64(data: bytes, count: int) -> bytes:
    """Rewrite the end record of a real archive as zip64 records carrying ``count``."""
    at = data.rfind(b"PK\x05\x06")
    size, offset = struct.unpack("<II", data[at + 12 : at + 20])
    return data[:at] + zip64_tail(at, count, size, offset, SATURATED)


def read(
    data: bytes, limits: ArtifactLimits = ci_observe.DEFAULT_LIMITS
) -> tuple[list[tuple[str, str]], list[str]]:
    problems: list[str] = []
    found = list(
        ci_observe.read_artifact(data, limits=limits, on_problem=problems.append)
    )
    return found, problems


@final
class FakeGitHub:
    def __init__(self) -> None:
        self.runs: list[RunInfo] = []
        self.jobs: dict[tuple[int, int], object] = {}
        self.artifacts: dict[int, list[ArtifactInfo]] = {}
        self.blobs: dict[int, bytes] = {}
        self.downloaded: list[int] = []
        self.workflows: list[str] = []
        self.max_bytes: list[int] = []
        self.totals: dict[int, int] = {}
        self.job_calls: list[tuple[int, int]] = []
        self.annotations: dict[int, object] = {}
        self.annotation_calls: list[int] = []

    def list_runs(self, workflow: str, limit: int) -> list[RunInfo]:
        self.workflows.append(workflow)
        _ = limit  # Ignored on purpose: ``collect`` must enforce the limit itself.
        return self.runs

    def get_jobs(self, run_id: int, attempt: int) -> object:
        self.job_calls.append((run_id, attempt))
        jobs = self.jobs.get((run_id, attempt), OK_JOBS)
        if isinstance(jobs, GitHubError):
            raise jobs
        return jobs

    def get_annotations(self, job_id: int) -> object:
        self.annotation_calls.append(job_id)
        found = self.annotations.get(job_id, [])
        if isinstance(found, GitHubError):
            raise found
        return found

    def list_artifacts(self, run_id: int) -> ArtifactListing:
        items = self.artifacts.get(run_id, [])
        return ArtifactListing(items, self.totals.get(run_id, len(items)))

    def download_artifact(self, artifact_id: int, max_bytes: int) -> bytes:
        self.downloaded.append(artifact_id)
        self.max_bytes.append(max_bytes)
        return self.blobs[artifact_id]


def run_info(run_id: int = 7, attempt: int = 1) -> RunInfo:
    return RunInfo(run_id, attempt, "a" * 40, "pull_request", "failure", "CI")


def jobs_of(*jobs: tuple[int, str, str]) -> object:
    """A jobs response of jobs without any step, as GitHub returns for a job that never started."""
    listed = [{"id": i, "name": n, "conclusion": c, "steps": None} for i, n, c in jobs]
    return {"total_count": len(jobs), "jobs": listed}


def evidence_github() -> FakeGitHub:
    fake = FakeGitHub()
    fake.runs = [run_info()]
    fake.jobs[(7, 1)] = JOBS
    fake.artifacts[7] = [
        ArtifactInfo(1, "gradle-evidence-lint", 100, False),
        ArtifactInfo(2, "unit-test-results", 100, False),
        ArtifactInfo(3, "unrelated", 100, False),
    ]
    fake.blobs[1] = make_zip({"out/console.log": CONSOLE, "other.txt": "x"})
    fake.blobs[2] = make_zip({"reports/TEST-a.Foo.xml": JUNIT})
    fake.blobs[3] = make_zip({"console.log": CONSOLE})
    return fake


def kinds(records: Sequence[Mapping[str, object]]) -> Counter[str]:
    return Counter(str(r["kind"]) for r in records)


def source(record: Mapping[str, object]) -> Mapping[str, object]:
    return cast("Mapping[str, object]", record["source"])


def identity_github(files: Mapping[str, str], claim: str | None = None) -> FakeGitHub:
    """Run 7 with jobs 11 (attempt 1) and 22 (attempt 2) and one test artifact holding ``files`` as well."""
    fake = FakeGitHub()
    fake.runs = [run_info(attempt=2)]
    for attempt, job_id in ((1, 11), (2, 22)):
        step = {"name": "Test", "number": 1, "conclusion": "failure"}
        job = {
            "id": job_id,
            "name": f"unit / {attempt}",
            "conclusion": "failure",
            "steps": [step],
        }
        fake.jobs[(7, attempt)] = {"jobs": [job]}
    fake.artifacts[7] = [ArtifactInfo(1, "unit-test-results", 100, False)]
    entries = {"reports/TEST-a.Foo.xml": JUNIT, **files}
    if claim is not None:
        entries["observe-job.json"] = claim
    fake.blobs[1] = make_zip(entries)
    return fake


def claim(job_id: object, attempt: object, version: object = 1) -> str:
    return json.dumps(
        {"schemaVersion": version, "checkRunId": job_id, "runAttempt": attempt}
    )


def joined(fake: FakeGitHub) -> tuple[set[tuple[object, object]], list[object]]:
    records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
    tests = [source(r) for r in records if r["kind"] == "test-failure"]
    errors = [r["reason"] for r in records if r["kind"] == "parse-error"]
    return {(s["job"], s["runAttempt"]) for s in tests}, errors


class JobJoinTest(unittest.TestCase):
    def test_joined_to_job_name_and_attempt(self) -> None:
        pairs, errors = joined(identity_github({}, claim(11, 1)))
        self.assertEqual(pairs, {("unit / 1", 1)})
        self.assertEqual(errors, [])

    def test_nested_file_is_found(self) -> None:
        fake = identity_github({"test-results/test/observe-job.json": claim(22, 2)})
        self.assertEqual(joined(fake), ({("unit / 2", 2)}, []))

    def test_no_file_keeps_artifact_name(self) -> None:
        self.assertEqual(joined(identity_github({})), ({("unit-test-results", 2)}, []))

    def test_bad_files_fall_back_and_are_counted(self) -> None:
        bad = ["{", "[]", claim(11, 1, 2), claim(11, 1, True), claim(0, 1), claim(11, 0), claim(11, True),
               claim(True, 1), claim("11", 1), claim(11, 1.0), json.dumps({"schemaVersion": 1})]  # fmt: skip
        for text in bad:
            with self.subTest(text=text):
                pairs, errors = joined(identity_github({}, text))
                self.assertEqual(pairs, {("unit-test-results", 2)})
                self.assertEqual(errors, ["job-identity-invalid"])

    def test_two_files_are_ambiguous(self) -> None:
        fake = identity_github({"a/observe-job.json": claim(11, 1)}, claim(11, 1))
        pairs, errors = joined(fake)
        self.assertEqual(pairs, {("unit-test-results", 2)})
        self.assertEqual(errors, ["job-identity-ambiguous"])

    def test_oversized_file_is_not_read(self) -> None:
        fake = identity_github({}, claim(11, 1) + " " * 2000)
        self.assertEqual(
            joined(fake), ({("unit-test-results", 2)}, ["entry-too-large"])
        )

    def test_unknown_id_and_attempt_mismatch_fall_back(self) -> None:
        for text in (claim(33, 1), claim(11, 2), claim(22, 1)):
            with self.subTest(text=text):
                pairs, errors = joined(identity_github({}, text))
                self.assertEqual(pairs, {("unit-test-results", 2)})
                self.assertEqual(errors, ["job-identity-unmatched"])

    def test_artifact_cannot_rename_the_job(self) -> None:
        text = json.dumps(
            {"schemaVersion": 1, "checkRunId": 11, "runAttempt": 1, "name": "evil"}
        )
        self.assertEqual(joined(identity_github({}, text))[0], {("unit / 1", 1)})

    def test_identity_file_is_not_parsed_as_junit(self) -> None:
        records = list(
            ci_observe.collect(
                identity_github({}, claim(11, 1)), workflow="ci.yml", limit=5
            )
        )
        self.assertEqual(kinds(records)["test-failure"], 3)


class CollectTest(unittest.TestCase):
    def test_normal_run_with_lint_and_test_artifacts(self) -> None:
        fake = evidence_github()
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        counts = kinds(records)
        self.assertEqual(counts["step"], 4)
        self.assertEqual(counts["gradle-task-failure"], 2)
        self.assertEqual(counts["lint-finding"], 5)
        self.assertEqual(counts["format-violation"], 1)
        self.assertEqual(counts["test-failure"], 3)
        self.assertNotIn("parse-error", counts)
        self.assertEqual(
            fake.downloaded, [1, 2]
        )  # The unrelated artifact is not fetched.
        for record in records:
            self.assertEqual(ci_facts.validate_fact(record), [])
        lint = next(r for r in records if r["kind"] == "gradle-task-failure")
        self.assertEqual(source(lint)["job"], "gradle-evidence-lint")
        self.assertEqual(source(lint)["runId"], 7)

    def test_two_attempts_emit_steps_for_each(self) -> None:
        fake = evidence_github()
        fake.runs = [run_info(attempt=2)]
        fake.jobs[(7, 1)] = JOBS
        fake.jobs[(7, 2)] = OK_JOBS
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        attempts = {source(r)["runAttempt"] for r in records if r["kind"] == "step"}
        self.assertEqual(attempts, {1, 2})
        artifact_record = next(r for r in records if r["kind"] == "gradle-task-failure")
        self.assertEqual(source(artifact_record)["runAttempt"], 2)

    def test_job_facts_cover_green_runs_and_every_attempt(self) -> None:
        fake = evidence_github()
        fake.runs = [run_info(attempt=2)]
        fake.jobs[(7, 2)] = {
            "jobs": [
                {
                    "name": "build",
                    "created_at": "2026-12-01T10:00:00Z",
                    "started_at": "2026-12-01T10:30:00Z",
                    "labels": ["self-hosted"],
                }
            ]
        }
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        job = [r for r in records if r["kind"] == "job"]
        self.assertEqual(len(job), 3)  # Two jobs of attempt 1, one of attempt 2.
        self.assertEqual(
            [(source(r)["runAttempt"], r["queuedSeconds"]) for r in job if r["job"] == "build"],
            [(1, None), (2, 1800)],
        )  # fmt: skip
        self.assertEqual(fake.job_calls, [(7, 1), (7, 2)])  # No extra API calls.
        fake.jobs[(7, 1)] = OK_JOBS
        fake.jobs[(7, 2)] = OK_JOBS
        default = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(
            kinds(default), Counter({"run": 1, "job": 2})
        )  # Green run: queue waits only.
        green = list(
            ci_observe.collect(fake, workflow="ci.yml", limit=5, only_failed=False)
        )
        self.assertEqual(kinds(green), Counter({"run": 1, "step": 2, "job": 2}))

    def test_only_failed_skips_green_runs(self) -> None:
        fake = FakeGitHub()
        fake.runs = [run_info()]
        fake.jobs[(7, 1)] = OK_JOBS
        fake.artifacts[7] = [ArtifactInfo(1, "gradle-evidence-lint", 100, False)]
        fake.blobs[1] = make_zip({"console.log": CONSOLE})
        default = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(kinds(default), Counter({"run": 1, "job": 1}))
        everything = list(
            ci_observe.collect(fake, workflow="ci.yml", limit=5, only_failed=False)
        )
        self.assertEqual(kinds(everything), Counter({"run": 1, "step": 1, "job": 1}))
        self.assertEqual(fake.downloaded, [])

    def test_expired_artifact_is_skipped(self) -> None:
        fake = evidence_github()
        fake.artifacts[7] = [ArtifactInfo(1, "gradle-evidence-lint", 100, True)]
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(fake.downloaded, [])
        self.assertEqual(kinds(records), Counter({"run": 1, "step": 4, "job": 2}))

    def test_artifact_cap_per_run(self) -> None:
        fake = evidence_github()
        fake.artifacts[7] = [
            ArtifactInfo(1, f"gradle-evidence-{n}", 100, False) for n in range(50)
        ]
        _ = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(len(fake.downloaded), ci_observe.MAX_ARTIFACTS_PER_RUN)

    def test_artifacts_beyond_the_cap_are_reported_as_truncated(self) -> None:
        fake = evidence_github()
        fake.artifacts[7] = [
            ArtifactInfo(1, f"gradle-evidence-{n}", 100, False) for n in range(50)
        ]
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        reasons = [r["reason"] for r in records if r["kind"] == "parse-error"]
        self.assertIn("truncated", reasons)

    def test_run_limit(self) -> None:
        fake = evidence_github()
        fake.runs = [run_info(7), run_info(8)]
        fake.jobs[(8, 1)] = JOBS
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=1))
        self.assertEqual({source(r)["runId"] for r in records}, {7})

    def test_attempts_are_clamped_and_reported(self) -> None:
        fake = FakeGitHub()
        fake.runs = [run_info(7, 10**6)]
        records = list(
            ci_observe.collect(fake, workflow="ci.yml", limit=5, only_failed=False)
        )
        self.assertEqual(len(fake.job_calls), ci_observe.MAX_ATTEMPTS)
        self.assertEqual(fake.job_calls[-1], (7, 10**6))
        self.assertEqual(kinds(records)["parse-error"], 1)
        self.assertEqual(records[0]["reason"], "attempts-truncated")

    def test_job_errors_survive_the_failed_run_filter(self) -> None:
        fake = FakeGitHub()
        fake.runs = [run_info(7, 2)]
        fake.jobs = {(7, 1): GitHubError("x"), (7, 2): GitHubError("y")}
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(kinds(records), Counter({"parse-error": 2, "run": 1}))
        self.assertEqual(
            [r["reason"] for r in records if r["kind"] == "parse-error"],
            ["github-error"] * 2,
        )
        # Unknown, not zero: the jobs could not be read.
        self.assertEqual([r["jobCount"] for r in records if r["kind"] == "run"], [None])

    def test_a_run_without_jobs_leaves_a_record(self) -> None:
        fake = FakeGitHub()
        fake.runs = [replace(run_info(), conclusion="cancelled")]
        fake.jobs[(7, 1)] = {"total_count": 0, "jobs": []}
        (record,) = ci_observe.collect(fake, workflow="ci.yml", limit=5)
        self.assertEqual(
            (record["kind"], record["conclusion"], record["jobCount"]),
            ("run", "cancelled", 0),
        )
        self.assertEqual(ci_facts.validate_fact(record), [])

    def test_annotations_are_read_for_failed_jobs_of_the_latest_attempt(self) -> None:
        fake = FakeGitHub()
        fake.runs = [run_info(attempt=2)]
        fake.jobs[(7, 1)] = jobs_of((1, "a", "failure"))
        fake.jobs[(7, 2)] = jobs_of(
            (2, "a", "failure"), (3, "b", "success"), (4, "c", "timed_out")
        )
        fake.annotations[2] = [{"annotation_level": "failure", "message": "disk"}]
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(fake.annotation_calls, [2, 4])
        found = [r for r in records if r["kind"] == "job-annotation"]
        self.assertEqual([(r["job"], r["message"]) for r in found], [("a", "disk")])
        self.assertEqual(source(found[0])["runAttempt"], 2)

    def test_green_runs_request_no_annotations(self) -> None:
        fake = FakeGitHub()
        fake.runs = [run_info()]
        _ = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(fake.annotation_calls, [])

    def test_annotation_requests_are_bounded_and_errors_reported(self) -> None:
        fake = FakeGitHub()
        fake.runs = [run_info()]
        count = ci_observe.MAX_ANNOTATED_JOBS + 1
        fake.jobs[(7, 1)] = jobs_of(
            *((n, f"j{n}", "failure") for n in range(1, count + 1))
        )
        fake.annotations[1] = GitHubError("x")
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(len(set(fake.annotation_calls)), ci_observe.MAX_ANNOTATED_JOBS)
        self.assertEqual(
            [r["reason"] for r in records if r["kind"] == "parse-error"],
            ["annotations-truncated", "annotations-unavailable"],
        )
        # One immediate retry for the failing request, none for the others.
        self.assertEqual(fake.annotation_calls[:3], [1, 1, 2])

    def test_rerun_artifact_names_keep_the_newest(self) -> None:
        fake = evidence_github()
        fake.artifacts[7] = [
            ArtifactInfo(9, "gradle-evidence-lint", 100, False, "2026-01-01T00:00:00Z"),
            ArtifactInfo(1, "gradle-evidence-lint", 100, False, "2026-02-01T00:00:00Z"),
        ]
        _ = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(
            fake.downloaded, [1]
        )  # Newest by time, though its id is lower.

    def test_expired_newest_artifact_hides_older_copies(self) -> None:
        fake = evidence_github()
        fake.artifacts[7] = [
            ArtifactInfo(1, "gradle-evidence-lint", 100, False, "2026-01-01T00:00:00Z"),
            ArtifactInfo(2, "gradle-evidence-lint", 100, True, "2026-02-01T00:00:00Z"),
        ]
        _ = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(fake.downloaded, [])

    def test_unfetched_pages_are_reported(self) -> None:
        fake = evidence_github()
        fake.totals[7] = 150
        fake.jobs[(7, 1)] = {**cast("dict[str, object]", JOBS), "total_count": 150}
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(
            [r["reason"] for r in records if r["kind"] == "parse-error"],
            ["truncated"] * 2,
        )

    def test_oversized_artifact_listing_is_not_downloaded(self) -> None:
        fake = evidence_github()
        fake.artifacts[7] = [
            ArtifactInfo(1, "gradle-evidence-lint", SMALL.compressed + 1, False)
        ]
        records = list(
            ci_observe.collect(fake, workflow="ci.yml", limit=5, limits=SMALL)
        )
        self.assertEqual(fake.downloaded, [])
        self.assertEqual(
            [r["reason"] for r in records if r["kind"] == "parse-error"],
            ["archive-too-large"],
        )

    def test_download_budget(self) -> None:
        fake = evidence_github()
        with mock.patch.object(ci_observe, "MAX_DOWNLOAD_TOTAL", 50):
            records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(fake.downloaded, [])
        reasons = [r["reason"] for r in records if r["kind"] == "parse-error"]
        self.assertEqual(reasons, ["download-budget-exhausted"])

    def test_every_run_without_budget_reports_it(self) -> None:
        fake = evidence_github()
        fake.runs = [run_info(7), run_info(8)]
        fake.jobs[(8, 1)] = JOBS
        fake.artifacts[8] = fake.artifacts[7]
        with mock.patch.object(ci_observe, "MAX_DOWNLOAD_TOTAL", 50):
            records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        failed_runs = {
            cast("dict[str, object]", r["source"])["runId"]
            for r in records
            if r["kind"] == "parse-error" and r["reason"] == "download-budget-exhausted"
        }
        self.assertEqual({7, 8}, failed_runs)

    def test_invalid_record_becomes_parse_error(self) -> None:
        fake = evidence_github()
        bad: dict[str, object] = {
            "schemaVersion": 1,
            "kind": "gradle-task-failure",
            "source": {},
        }
        with mock.patch.object(ci_facts, "gradle_task_failures", return_value=[bad]):
            records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertNotIn(bad, records)
        self.assertIn("invalid-record", [r.get("reason") for r in records])
        for record in records:
            self.assertEqual(ci_facts.validate_fact(record), [])

    def test_github_errors_become_parse_errors(self) -> None:
        fake = evidence_github()

        def broken(_artifact_id: int, _max_bytes: int) -> bytes:
            raise GitHubError("boom")

        with mock.patch.object(fake, "download_artifact", broken):
            records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        self.assertEqual(kinds(records)["parse-error"], 2)

    def test_hostile_zip_in_collect_reports_one_error(self) -> None:
        fake = evidence_github()
        fake.blobs[1] = b"not a zip"
        records = list(ci_observe.collect(fake, workflow="ci.yml", limit=5))
        errors = [r for r in records if r["kind"] == "parse-error"]
        self.assertEqual([e["reason"] for e in errors], ["corrupt-archive"])
        self.assertEqual(kinds(records)["test-failure"], 3)


class ReadArtifactTest(unittest.TestCase):
    def test_selects_only_logs_and_junit_xml(self) -> None:
        data = make_zip(
            {
                "a/console.log": "log",
                "a/TEST-x.xml": "<x/>",
                "a/test-x.xml": "no",
                "a/other.xml": "no",
                "console.log.txt": "no",
            }
        )
        found, problems = read(data)
        self.assertEqual(
            sorted(name for name, _ in found), ["a/TEST-x.xml", "a/console.log"]
        )
        self.assertEqual(problems, [])

    def test_unsafe_names_directories_and_symlinks_are_skipped(self) -> None:
        data = make_zip(
            {
                "../console.log": "x",
                "/abs/console.log": "x",
                "a/../b/TEST-1.xml": "x",
                "C:/console.log": "x",
                "..\\console.log": "x",
                "dir/": "",
                "console.log/": "",
                "ok/console.log": "fine",
            },
            symlink="link/console.log",
        )
        self.assertEqual(read(data), ([("ok/console.log", "fine")], []))

    def test_nul_in_entry_name(self) -> None:
        data = make_zip({"aXb/console.log": "x"}).replace(b"aXb", b"a\x00b")
        self.assertEqual(read(data)[0], [])

    def test_duplicate_names_are_all_yielded_in_order(self) -> None:
        data = make_zip([("console.log", "one"), ("console.log", "two")])
        found = [("console.log", "one"), ("console.log", "two")]
        self.assertEqual(read(data), (found, []))

    def test_too_many_entries_is_found_before_zipfile_is_built(self) -> None:
        data = make_zip({f"d{n}/console.log": "x" for n in range(SMALL.entries + 1)})
        with mock.patch.object(zipfile, "ZipFile", side_effect=AssertionError):
            self.assertEqual(read(data, SMALL), ([], ["too-many-entries"]))

    def test_huge_central_directory_is_rejected_cheaply(self) -> None:
        data = raw_zip([central_record(b"a")] * 200_000, claimed=1)
        self.assertLess(len(data), ci_observe.MAX_COMPRESSED)
        with mock.patch.object(zipfile, "ZipFile", side_effect=AssertionError):
            self.assertEqual(read(data), ([], ["directory-too-large"]))

    def test_forged_zip64_record_cannot_hide_a_huge_directory(self) -> None:
        # zipfile obeys the zip64 record behind a locator although the plain end record claims one small entry.
        central = b"".join([central_record(b"a")] * 700_000)
        tail = zip64_tail(len(central), 700_000, len(central), 0, end_record(1, 47, 0))
        with mock.patch.object(zipfile, "ZipFile", side_effect=AssertionError):
            self.assertEqual(read(central + tail), ([], ["zip64-unsupported"]))

    def test_large_central_directory_is_rejected(self) -> None:
        data = raw_zip([central_record(b"n" * 600)] * 3)
        self.assertEqual(read(data, SMALL), ([], ["directory-too-large"]))

    def test_inconsistent_end_records(self) -> None:
        good = raw_zip([central_record(b"a")])
        lying_count = good[:-22] + end_record(9, 47, 0)  # nine records in 47 bytes
        beyond = good[:-22] + end_record(
            1, 47, 10
        )  # directory runs past the end record
        for blob in (
            b"PK\x05\x06",
            good[:-1],
            lying_count,
            beyond,
            good + b"\x00" * 70_000,
        ):
            self.assertEqual(read(blob), ([], ["corrupt-archive"]), blob[:12])

    def test_zip64_is_unsupported(self) -> None:
        data = make_zip({"a/console.log": "hello"})
        self.assertEqual(read(to_zip64(data, 1)), ([], ["zip64-unsupported"]))
        self.assertEqual(read(data[:-22] + SATURATED), ([], ["zip64-unsupported"]))

    def test_compression_bomb_is_skipped_and_reading_continues(self) -> None:
        data = make_zip({"a/console.log": "\x00" * 1_900, "b/console.log": "ok"})
        self.assertEqual(
            read(data, SMALL), ([("b/console.log", "ok")], ["ratio-exceeded"])
        )

    def test_real_size_beyond_cap_not_header_size(self) -> None:
        data = make_zip({"console.log": "line\n" * 400})
        self.assertEqual(read(data, LOOSE), ([], ["entry-too-large"]))
        lying = patch(
            data, (22, (10).to_bytes(4, "little")), (24, (10).to_bytes(4, "little"))
        )
        found, problems = read(lying, LOOSE)
        self.assertEqual(
            (found, problems), ([], ["corrupt-archive"])
        )  # CRC fails at the declared size.

    def test_per_kind_caps(self) -> None:
        limits = ArtifactLimits(log=100, xml=10)
        data = make_zip(
            {"console.log": "l" * 50, "TEST-a.xml": "x" * 50, "TEST-b.xml": "ok"}
        )
        self.assertEqual(
            read(data, limits),
            ([("console.log", "l" * 50), ("TEST-b.xml", "ok")], ["entry-too-large"]),
        )

    def test_unwanted_entries_are_never_read_or_counted(self) -> None:
        data = make_zip({"big.bin": "\x00" * 100_000, "console.log": "ok"})
        data = patch(
            data, (14, b"\x00" * 4), (16, b"\x00" * 4)
        )  # Break the CRC of the unwanted entry.
        limits = ArtifactLimits(total=2, ratio=1, ratio_floor=1)
        self.assertEqual(read(data, limits), ([("console.log", "ok")], []))

    def test_total_limit_stops_after_yielded_entries(self) -> None:
        entries = {f"{n}/console.log": f"{n}" * 900 for n in range(3)}
        found, problems = read(make_zip(entries), LOOSE)
        self.assertEqual(
            [name for name, _ in found], ["0/console.log", "1/console.log"]
        )
        self.assertEqual(problems, ["total-too-large"])

    def test_overlapping_entries_share_one_local_header(self) -> None:
        body = b"x" * 1_000
        data = raw_zip(
            [central_record(b"console.log", 0, zlib.crc32(body), 1_000)] * 5,
            stored_local(b"console.log", body),
        )
        found, problems = read(data, LOOSE)
        # Shared bytes count every time against the total; some Python versions refuse the overlap outright.
        self.assertLessEqual(len(found), 2)
        self.assertIn(problems, (["total-too-large"], ["corrupt-archive"]))

    def test_compressed_limit(self) -> None:
        limits = ArtifactLimits(compressed=10)
        self.assertEqual(
            read(make_zip({"console.log": "x"}), limits), ([], ["archive-too-large"])
        )

    def test_corrupt_bytes_never_raise(self) -> None:
        good = make_zip({"console.log": "hello " * 100})
        for blob in (b"", b"PK\x03\x04junk", good[: len(good) // 2], good[:-30]):
            self.assertEqual(read(blob), ([], ["corrupt-archive"]), blob[:8])

    def test_corrupt_entry_data(self) -> None:
        data = bytearray(make_zip({"console.log": "hello " * 100}))
        at = data.find(b"PK\x03\x04")
        data[at + 40 : at + 50] = b"\xff" * 10  # Inside the deflate stream.
        self.assertEqual(read(bytes(data)), ([], ["corrupt-archive"]))

    def test_encrypted_entry(self) -> None:
        data = patch(make_zip({"console.log": "secret"}), (6, b"\x01"), (8, b"\x01"))
        self.assertEqual(read(data), ([], ["corrupt-archive"]))

    def test_unknown_compression_method(self) -> None:
        data = patch(make_zip({"console.log": "x"}), (8, b"\x63"), (10, b"\x63"))
        self.assertEqual(read(data), ([], ["corrupt-archive"]))

    def test_bzip2_and_lzma_are_accepted_and_bounded(self) -> None:
        for method in (zipfile.ZIP_BZIP2, zipfile.ZIP_LZMA):
            with self.subTest(method=method):
                ok = make_zip({"console.log": "fine"}, compression=method)
                self.assertEqual(read(ok), ([("console.log", "fine")], []))
                bomb = make_zip({"console.log": "\x00" * 1_900}, compression=method)
                self.assertEqual(read(bomb, SMALL), ([], ["ratio-exceeded"]))

    def test_nested_zip_is_returned_as_text_never_opened(self) -> None:
        inner = make_zip({"console.log": "inner"})
        found, problems = read(make_zip({"TEST-x.xml": inner}))
        self.assertEqual([name for name, _ in found], ["TEST-x.xml"])
        self.assertTrue(found[0][1].startswith("PK"))
        self.assertEqual(problems, [])

    def test_non_utf8_is_replaced(self) -> None:
        found, problems = read(make_zip({"console.log": b"ok \xff\xfe end"}))
        self.assertEqual(found, [("console.log", "ok \ufffd\ufffd end")])
        self.assertEqual(problems, [])

    def test_multibyte_character_split_across_chunks(self) -> None:
        text = "\u00e9" * (ci_observe.CHUNK + 1)
        self.assertEqual(
            read(make_zip({"console.log": text}))[0], [("console.log", text)]
        )

    def peak_memory(
        self, entries: Mapping[str, bytes]
    ) -> tuple[list[int], list[str], int]:
        data = make_zip(entries)
        problems: list[str] = []
        lengths: list[int] = []
        tracemalloc.start()
        try:
            for _, text in ci_observe.read_artifact(
                data, limits=ArtifactLimits(ratio=10**9), on_problem=problems.append
            ):
                lengths.append(len(text))  # Drop each entry before the next is read.
            peak = tracemalloc.get_traced_memory()[1]
        finally:
            tracemalloc.stop()
        return lengths, problems, peak

    def test_peak_memory_of_one_invalid_utf8_log_at_the_cap(self) -> None:
        cap = ci_observe.MAX_LOG_BYTES
        lengths, problems, peak = self.peak_memory({"console.log": b"\xff" * cap})
        self.assertEqual((lengths, problems), ([cap], []))
        self.assertLess(
            peak, 4.5 * cap
        )  # Measured 4.05x: raw bytes plus the decoder's two-stage buffers.

    def test_entries_are_not_held_together(self) -> None:
        size = 4 * 1024 * 1024
        lengths, problems, peak = self.peak_memory(
            {f"TEST-{n}.xml": b"\xff" * size for n in "abc"}
        )
        self.assertEqual((lengths, problems), ([size] * 3, []))
        self.assertLess(
            peak, 8 * size
        )  # Lazy peaks near 24 MiB; holding all three decoded needs about 40.


Call = Sequence[str]


def completed(
    out: bytes = b"", code: int = 0, err: bytes = b""
) -> "subprocess.CompletedProcess[bytes]":
    return subprocess.CompletedProcess(["gh"], code, out, err)


@final
class FakeRunner:
    def __init__(
        self, reply: Callable[[Call], "subprocess.CompletedProcess[bytes]"]
    ) -> None:
        self.calls: list[tuple[Call, float]] = []
        self._reply = reply

    def __call__(
        self, args: Sequence[str], timeout: float
    ) -> "subprocess.CompletedProcess[bytes]":
        self.calls.append((list(args), timeout))
        return self._reply(args)


def json_runner(payload: object) -> FakeRunner:
    return FakeRunner(lambda _args: completed(json.dumps(payload).encode()))


class GhCliTest(unittest.TestCase):
    def test_builds_argument_lists_with_timeouts(self) -> None:
        runs = {
            "workflow_runs": [
                {
                    "id": 5,
                    "run_attempt": 2,
                    "status": "completed",
                    "head_sha": "b" * 40,
                    "event": "push",
                    "conclusion": "failure",
                    "name": "CI",
                },
                {"id": "x"},
            ]
        }
        runner = json_runner(runs)
        gh = GhCli("owner/repo", runner)
        self.assertEqual(
            gh.list_runs("ci.yml", 3),
            [RunInfo(5, 2, "b" * 40, "push", "failure", "CI")],
        )
        args, timeout = runner.calls[0]
        self.assertEqual(args[:4], ["gh", "api", "--method", "GET"])
        self.assertEqual(args[4], "repos/owner/repo/actions/workflows/ci.yml/runs")
        self.assertGreater(timeout, 0)

    def test_list_runs_keeps_status_and_timestamps(self) -> None:
        runs = {
            "workflow_runs": [
                {
                    "id": 7,
                    "run_attempt": 1,
                    "status": "completed",
                    "created_at": "2026-12-02T10:00:00Z",
                    "updated_at": "2026-12-02T11:00:00Z",
                }
            ]
        }
        (run,) = GhCli("o/r", json_runner(runs)).list_runs("ci.yml", 1)
        self.assertEqual(
            ("completed", "2026-12-02T10:00:00Z", "2026-12-02T11:00:00Z"),
            (run.status, run.created_at, run.updated_at),
        )

    def test_malformed_artifact_entry_is_not_counted_as_a_missing_page(self) -> None:
        entries = [
            {"id": 9, "name": "n", "size_in_bytes": 4},
            {"id": "bad", "name": "n", "size_in_bytes": 4},
        ]
        complete = GhCli("o/r", json_runner({"artifacts": entries, "total_count": 2}))
        self.assertEqual(complete.list_artifacts(3).total, 1)
        partial = GhCli("o/r", json_runner({"artifacts": entries, "total_count": 5}))
        self.assertEqual(partial.list_artifacts(3).total, 4)

    def test_jobs_artifacts_and_download(self) -> None:
        listing = {
            "artifacts": [
                {"id": 9, "name": "n", "size_in_bytes": 4, "expired": True},
                {"id": 0, "name": "bad", "size_in_bytes": 1},
            ]
        }
        runner = json_runner(listing)
        gh = GhCli("o/r", runner)
        self.assertEqual(gh.list_artifacts(3).items, [ArtifactInfo(9, "n", 4, True)])
        _ = gh.get_jobs(3, 2)
        self.assertEqual(
            runner.calls[1][0][4], "repos/o/r/actions/runs/3/attempts/2/jobs"
        )
        _ = gh.get_annotations(11)
        self.assertEqual(runner.calls[2][0][4], "repos/o/r/check-runs/11/annotations")
        # One more than is kept, or a cut list would look complete.
        self.assertIn(f"per_page={ci_facts.MAX_ANNOTATIONS + 1}", runner.calls[2][0])
        with self.assertRaises(GitHubError):
            _ = gh.get_annotations(0)
        blob = FakeRunner(lambda _a: completed(b"zipbytes"))
        gh = GhCli("o/r", blob)
        self.assertEqual(gh.download_artifact(9, 100), b"zipbytes")
        self.assertEqual(blob.calls[0][0][-1], "repos/o/r/actions/artifacts/9/zip")
        self.assertEqual((gh.downloads, gh.downloaded_bytes), (1, 8))
        with self.assertRaises(GitHubError):
            _ = gh.download_artifact(9, 3)

    def test_failing_runner(self) -> None:
        gh = GhCli("o/r", FakeRunner(lambda _a: completed(b"", 1, b"HTTP 404\nmore")))
        with self.assertRaisesRegex(GitHubError, r"exit 1\): HTTP 404"):
            _ = gh.list_artifacts(1)

    def test_stderr_is_reduced_to_printable_text(self) -> None:
        gh = GhCli(
            "o/r", FakeRunner(lambda _a: completed(b"", 1, b"bad \x1b[31mred\x07 end"))
        )
        with self.assertRaises(GitHubError) as caught:
            _ = gh.get_jobs(1, 1)
        self.assertNotRegex(str(caught.exception), r"[\x00-\x1f]")

    def test_oserror_without_strerror(self) -> None:
        def reply(_args: Call) -> "subprocess.CompletedProcess[bytes]":
            raise OSError("weird")

        with self.assertRaisesRegex(GitHubError, "weird"):
            GhCli("o/r", FakeRunner(reply)).check_auth()

    def test_run_count_is_enforced_here_and_per_page_is_capped(self) -> None:
        runs = {
            "workflow_runs": [
                {"id": n, "run_attempt": 1, "status": "completed"} for n in range(1, 6)
            ]
        }
        runner = json_runner(runs)
        self.assertEqual(len(GhCli("o/r", runner).list_runs("ci.yml", 2)), 2)
        _ = GhCli("o/r", runner).list_runs("ci.yml", 500)
        self.assertIn("per_page=100", runner.calls[1][0])

    def test_timeout(self) -> None:
        def reply(args: Call) -> "subprocess.CompletedProcess[bytes]":
            raise subprocess.TimeoutExpired(list(args), 1)

        with self.assertRaisesRegex(GitHubError, "timed out"):
            _ = GhCli("o/r", FakeRunner(reply)).get_jobs(1, 1)

    def test_missing_gh(self) -> None:
        def reply(_args: Call) -> "subprocess.CompletedProcess[bytes]":
            raise FileNotFoundError

        with self.assertRaisesRegex(GitHubError, "not found"):
            GhCli("o/r", FakeRunner(reply)).check_auth()

    def test_malformed_json(self) -> None:
        gh = GhCli("o/r", FakeRunner(lambda _a: completed(b"{nope")))
        with self.assertRaisesRegex(GitHubError, "malformed"):
            _ = gh.get_jobs(1, 1)

    def test_unparseable_numbers_and_nesting(self) -> None:
        for body in (b'{"a": ' + b"9" * 5000 + b"}", b"[" * 200_000):
            with self.subTest(size=len(body)):
                gh = GhCli("o/r", FakeRunner(lambda _a, b=body: completed(b)))
                with self.assertRaisesRegex(GitHubError, "malformed"):
                    _ = gh.get_jobs(1, 1)

    def test_unexpected_shapes(self) -> None:
        gh = GhCli("o/r", json_runner([1, 2]))
        with self.assertRaises(GitHubError):
            _ = gh.list_runs("ci.yml", 1)
        with self.assertRaises(GitHubError):
            _ = gh.list_artifacts(1)

    def test_invalid_input_never_reaches_the_runner(self) -> None:
        runner = json_runner({})
        for repo in (
            "",
            "owner",
            "a/b/c",
            "a b/c",
            "a/b;rm",
            "-x/--y\n",
            "a/b ",
            ".x/y",
            "o/.y",
            "o/-y",
        ):
            with self.subTest(repo=repo), self.assertRaises(GitHubError):
                _ = GhCli(repo, runner)
        gh = GhCli("o/r", runner)
        for workflow in ("", "../x", "a b", "ci.yml?x", "-f"):
            with self.subTest(workflow=workflow), self.assertRaises(GitHubError):
                _ = gh.list_runs(workflow, 1)
        bad_ids = (0, -1, True)
        for value in bad_ids:
            with self.subTest(value=value):
                with self.assertRaises(GitHubError):
                    _ = gh.get_jobs(value, 1)
                with self.assertRaises(GitHubError):
                    _ = gh.get_jobs(1, value)
                with self.assertRaises(GitHubError):
                    _ = gh.list_artifacts(value)
                with self.assertRaises(GitHubError):
                    _ = gh.download_artifact(value, 1)
        for text in ("1; ls", "1/../2", 1.5, None):
            with self.subTest(text=text), self.assertRaises(GitHubError):
                _ = gh.list_artifacts(cast("int", text))
        with self.assertRaises(GitHubError):
            _ = gh.list_runs("ci.yml", 0)
        self.assertEqual(runner.calls, [])


class WriteNdjsonTest(unittest.TestCase):
    def test_writes_utf8_lines_and_counts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "facts.ndjson"
            counts = ci_observe.write_ndjson(
                out, [{"kind": "step", "t": "caf\u00e9"}, {"kind": "step"}]
            )
            lines = out.read_text("utf-8").splitlines()
            self.assertEqual(counts, Counter({"step": 2}))
            self.assertEqual(json.loads(lines[0])["t"], "caf\u00e9")
            self.assertIn("caf\u00e9", lines[0])
            self.assertEqual(list(Path(tmp).iterdir()), [out])

    def test_line_separators_are_escaped(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "f.ndjson"
            text = "a\u2028b\u2029c\x85d"
            _ = ci_observe.write_ndjson(out, [{"kind": "k", "t": text}])
            lines = out.read_text("utf-8").splitlines()
            self.assertEqual(len(lines), 1)
            self.assertEqual(json.loads(lines[0])["t"], text)

    def assert_nothing_written(
        self, records: Sequence[object], error: type[Exception]
    ) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "facts.ndjson"
            with self.assertRaises(error):
                _ = ci_observe.write_ndjson(out, records)
            self.assertEqual(list(Path(tmp).iterdir()), [])

    def test_nan_is_rejected_without_leftovers(self) -> None:
        self.assert_nothing_written([{"kind": "k", "v": float("nan")}], ValueError)

    def test_unserialisable_value_is_rejected_without_leftovers(self) -> None:
        self.assert_nothing_written([{"kind": "k", "v": object()}], TypeError)

    def test_records_without_kind_are_rejected_before_any_file(self) -> None:
        for bad in ({"x": 1}, {"kind": ""}, {"kind": 3}, [1], "kind", None):
            with self.subTest(bad=bad):
                self.assert_nothing_written([{"kind": "ok"}, bad], ValueError)

    def test_failure_mid_write_leaves_no_partial_file(self) -> None:
        def records() -> Iterator[Mapping[str, object]]:
            yield {"kind": "step"}
            raise RuntimeError("boom")

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "facts.ndjson"
            _ = out.write_text("old\n", "utf-8")
            with self.assertRaises(RuntimeError):
                _ = ci_observe.write_ndjson(out, records())
            self.assertEqual(out.read_text("utf-8"), "old\n")
            self.assertEqual(list(Path(tmp).iterdir()), [out])

    def test_directory_destination(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "dest"
            out.mkdir()
            with self.assertRaises(OSError):
                _ = ci_observe.write_ndjson(out, [{"kind": "k"}])
            self.assertEqual([p.name for p in Path(tmp).iterdir()], ["dest"])

    def test_symlink_destination_is_replaced_not_followed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "target"
            _ = target.write_text("keep", "utf-8")
            link = Path(tmp) / "link"
            link.symlink_to(target)
            _ = ci_observe.write_ndjson(link, [{"kind": "k"}])
            self.assertFalse(link.is_symlink())
            self.assertEqual(target.read_text("utf-8"), "keep")
            self.assertEqual(json.loads(link.read_text("utf-8"))["kind"], "k")


class MainTest(unittest.TestCase):
    def run_main(self, runner: FakeRunner, out: Path) -> int:
        argv = ["collect", "--repo", "o/r", "--workflow", "ci.yml", "--out", str(out)]
        with mock.patch("sys.stderr", new_callable=io.StringIO):
            return ci_observe.main(argv, runner)

    def test_missing_gh_exits_non_zero(self) -> None:
        def reply(_args: Call) -> "subprocess.CompletedProcess[bytes]":
            raise FileNotFoundError

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "f.ndjson"
            self.assertEqual(self.run_main(FakeRunner(reply), out), 1)
            self.assertFalse(out.exists())

    def test_unauthenticated_exits_non_zero(self) -> None:
        runner = FakeRunner(lambda _a: completed(b"", 1, b"not logged in"))
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self.run_main(runner, Path(tmp) / "f.ndjson"), 1)
        self.assertEqual(len(runner.calls), 1)

    def test_empty_run_list_writes_empty_file(self) -> None:
        def reply(args: Call) -> "subprocess.CompletedProcess[bytes]":
            if "auth" in args:
                return completed()
            return completed(b'{"workflow_runs": []}')

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "f.ndjson"
            self.assertEqual(self.run_main(FakeRunner(reply), out), 0)
            self.assertEqual(out.read_text("utf-8"), "")

    def test_bad_limit(self) -> None:
        for limit in ("0", "101"):
            with self.subTest(limit=limit):
                runner = json_runner({})
                argv = [
                    "collect",
                    "--repo",
                    "o/r",
                    "--workflow",
                    "w",
                    "--out",
                    "x",
                    "--limit",
                    limit,
                ]
                with mock.patch("sys.stderr", new_callable=io.StringIO):
                    self.assertEqual(ci_observe.main(argv, runner), 2)
                self.assertEqual(runner.calls, [])


if __name__ == "__main__":
    _ = unittest.main()
