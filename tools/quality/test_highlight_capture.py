# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Failure controls for the private highlighting capture boundary."""

from __future__ import annotations

import hashlib
import json
import os
import stat
import tempfile
import unittest
from collections.abc import Iterable
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

from tools.quality import highlight_capture as capture

DIGEST = "a" * 64
OTHER = "b" * 64
BASE = capture.Build("a" * 40, "b" * 40, DIGEST)
HEAD = capture.Build("c" * 40, "d" * 40, OTHER)
CORPUS = Path(__file__).resolve().parents[1] / "perf/bench/corpus/highlighting.json"
INVOICE = capture.Cell("Invoice", 1, "C", "settled", DIGEST, OTHER, 1)
PLAN = capture.Plan("0" * 32, BASE, HEAD, DIGEST, OTHER, (INVOICE,))
RAW = b'{"private":"CANARY /Users/test/private"}'


def observe(job: capture.Job) -> capture.Observation:
    return capture.Observation(job.attempt, job.context, "captured", RAW)


def bundle(plan: capture.Plan = PLAN) -> list[capture.Evidence]:
    return [capture.seal(job, observe(job), 1, 2) for job in capture.schedule(plan)]


def check_rows(plan: capture.Plan, rows: Iterable[capture.Evidence]) -> capture.Audit:
    sealed = tuple(rows)
    return capture.verify(plan, capture.terminal_index(plan, sealed), sealed)


class CaptureTest(unittest.TestCase):
    def test_real_corpus_and_independent_sides(self) -> None:
        self.assertEqual(
            hashlib.sha256(CORPUS.read_bytes()).hexdigest(), capture.CORPUS_SHA256
        )
        rows = bundle()
        self.assertEqual(
            [j.side for j in capture.schedule(PLAN)], ["base", "candidate"]
        )
        self.assertNotEqual(rows[0].receipt, rows[1].receipt)
        self.assertTrue(check_rows(PLAN, reversed(rows)).complete)
        for row in rows:
            self.assertNotIn(b"CANARY", row.receipt)
            self.assertNotIn(b"/Users", row.receipt)
        cells = (
            replace(INVOICE, case="Edit"),
            replace(INVOICE, case="Edit", version=2),
            replace(INVOICE, case="Edit", version=3),
            replace(INVOICE, theme=OTHER),
        )
        self.assertEqual(
            len({j.attempt for j in capture.schedule(replace(PLAN, cells=cells))}), 8
        )

    def test_reject_invalid_plan_before_invoking_observer(self) -> None:
        for cells in (
            (),
            (INVOICE, INVOICE),
            (INVOICE,) * (capture.MAX_CELLS + 1),
            (replace(INVOICE, version=True),),
            (replace(INVOICE, case="../../private"),),
            (replace(INVOICE, theme="/Users/private"),),
            (replace(INVOICE, theme=None),),
            (replace(INVOICE, version=2),),
            (replace(INVOICE, variant="A", stage="first"),),
        ):
            with self.assertRaises(capture.Invalid):
                _ = capture.schedule(replace(PLAN, cells=cells))
        with self.assertRaises(capture.Invalid):
            _ = capture.schedule(replace(PLAN, base=replace(BASE, tree="unknown")))
        for variant, stage in (
            ("A", "syntax"),
            ("B", "syntax"),
            ("lsp", "first"),
            ("lsp", "settled"),
        ):
            cell = replace(INVOICE, theme=None, variant=variant, stage=stage)
            self.assertTrue(
                check_rows(
                    replace(PLAN, cells=(cell,)), bundle(replace(PLAN, cells=(cell,)))
                ).complete
            )

    def test_never_shrink_denominator_or_accept_an_old_capture(self) -> None:
        a, b = bundle()
        for rows in (
            [],
            [a],
            [a, a],
            [a, b, b],
            [a, replace(b, payload=RAW[:-1])],
            [replace(a, payload=b"x" * len(RAW)), b],
        ):
            with self.assertRaises(capture.Invalid):
                _ = check_rows(PLAN, rows)
        for plan in (
            replace(PLAN, nonce="1" * 32),
            replace(PLAN, tools=DIGEST),
            replace(PLAN, candidate=BASE),
            replace(PLAN, cells=(replace(INVOICE, theme=OTHER),)),
            replace(PLAN, cells=(replace(INVOICE, profile=DIGEST),)),
        ):
            with self.assertRaises(capture.Invalid):
                _ = check_rows(plan, [a, b])

    def test_strict_receipt_bytes_and_fixed_diagnostics(self) -> None:
        a, b = bundle()

        def changed(**fields: object) -> bytes:
            return json.dumps(
                {**json.loads(a.receipt), **fields},
                sort_keys=True,
                separators=(",", ":"),
            ).encode()

        for data in (
            b"{",
            b"\xff",
            a.receipt[:-1],
            b" " * 65537,
            b"[" * 8000 + b"]" * 8000,
            b'{"start":1,' + a.receipt[1:],
            changed(secret="/Users/private CANARY"),
            changed(start=True),
            changed(end=0),
            changed(status="<script>"),
            changed(size=len(RAW) + 1),
            changed(version=2),
        ):
            with self.assertRaisesRegex(
                capture.Invalid, "^invalid highlight evidence$"
            ):
                _ = check_rows(PLAN, [replace(a, receipt=data), b])

    def test_invalid_json_does_not_attach_private_exception_context(self) -> None:
        a, b = bundle()
        with self.assertRaises(capture.Invalid) as error:
            _ = check_rows(PLAN, [replace(a, receipt=b"{CANARY"), b])
        self.assertIsNone(error.exception.__context__)

    def test_failure_status_never_certifies_measurement(self) -> None:
        a, b = capture.schedule(PLAN)
        for status in (
            "delivery-timeout",
            "interrupted",
            "cancelled",
            "observer-error",
        ):
            data = RAW if status == "delivery-timeout" else b""
            failed = capture.seal(
                a, capture.Observation(a.attempt, a.context, status, data), 0, 123
            )
            result = check_rows(PLAN, [failed, capture.seal(b, observe(b), 124, 140)])
            self.assertFalse(result.complete)
            self.assertEqual(result.blocked, (a.attempt,))

    def test_diagnostic_retry_never_erases_the_original(self) -> None:
        job, other = capture.schedule(PLAN)
        lost = capture.seal(
            job, capture.Observation(job.attempt, job.context, "runner-lost", b""), 1, 2
        )
        retry = job.retry()
        restored = capture.seal(retry, observe(retry), 3, 4)
        success = capture.seal(other, observe(other), 3, 4)
        for rows in ([lost, success], [lost, success, restored]):
            self.assertFalse(check_rows(PLAN, rows).complete)
        for rows in (
            [restored, success],
            [*bundle(), restored],
            [lost, success, restored, restored],
            [lost, success, capture.seal(retry, observe(retry), 1, 2)],
        ):
            with self.assertRaises(capture.Invalid):
                _ = check_rows(PLAN, rows)
        with self.assertRaises(capture.Invalid):
            _ = retry.retry()

    def test_reject_wrong_actual_observation_and_limits(self) -> None:
        a, b = capture.schedule(PLAN)
        for observation in (
            observe(b),
            replace(observe(a), context=b.context),
            replace(observe(a), payload=b""),
            replace(observe(a), status="not-seen"),
            replace(observe(a), payload=b"x" * (capture.MAX_BYTES + 1)),
        ):
            with self.assertRaises(capture.Invalid):
                _ = capture.seal(a, observation, 0, 1)
        with (
            patch.object(capture, "MAX_TOTAL", len(RAW)),
            self.assertRaises(capture.Invalid),
        ):
            _ = check_rows(PLAN, bundle())


@unittest.skipUnless(os.name == "posix", "private writer uses POSIX modes")
class WriterTest(unittest.TestCase):
    def new_root(self) -> Path:
        return Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()

    def test_plan_precedes_first_request_and_only_index_commits_run(self) -> None:
        root = self.new_root()

        def probe(job: capture.Job) -> capture.Observation:
            (run,) = root.iterdir()
            self.assertTrue((run / "plan.json").is_file())
            self.assertEqual(
                json.loads((run / "index.json").read_bytes())["state"], "incomplete"
            )
            self.assertEqual(
                json.loads((run / job.attempt / "receipt.json").read_bytes())["status"],
                "interrupted",
            )
            return observe(job)

        run = capture.record(PLAN, root, probe)
        self.assertEqual(
            json.loads((run / "index.json").read_bytes())["state"], "captured"
        )
        self.assertEqual(stat.S_IMODE(run.stat().st_mode), 0o700)
        rows: list[capture.Evidence] = []
        for job in capture.schedule(PLAN):
            folder = run / job.attempt
            self.assertEqual(stat.S_IMODE((folder / "payload").stat().st_mode), 0o600)
            rows.append(
                capture.Evidence(
                    (folder / "receipt.json").read_bytes(),
                    (folder / "payload").read_bytes(),
                )
            )
        self.assertTrue(check_rows(PLAN, rows).complete)
        self.assertFalse(any(b"CANARY" in p.read_bytes() for p in run.rglob("*.json")))
        self.assertFalse(list(run.rglob("*.tmp")))
        index = (run / "index.json").read_bytes()
        self.assertTrue(capture.verify(PLAN, index, tuple(rows)).complete)
        with self.assertRaises(capture.Invalid):
            _ = capture.verify(PLAN, b"", tuple(rows))
        with self.assertRaises(capture.Invalid):
            _ = capture.verify(PLAN, index[:-1], tuple(rows))

    def test_worker_death_and_invalid_context_remain_incomplete(self) -> None:
        root = self.new_root()

        def crash(_job: capture.Job) -> capture.Observation:
            raise KeyboardInterrupt

        with self.assertRaises(KeyboardInterrupt):
            _ = capture.record(PLAN, root, crash)
        (first,) = root.iterdir()
        with self.assertRaises(capture.Invalid):
            _ = capture.record(
                replace(PLAN, nonce="2" * 32),
                root,
                lambda job: replace(observe(job), context=OTHER),
            )
        self.assertEqual(len(list(root.iterdir())), 2)
        for run in root.iterdir():
            self.assertEqual(
                json.loads((run / "index.json").read_bytes())["state"], "incomplete"
            )
            (receipt,) = run.glob("*/receipt.json")
            self.assertEqual(json.loads(receipt.read_bytes())["status"], "interrupted")
        self.assertTrue(first.exists())
        with self.assertRaises(capture.Invalid):
            _ = capture.record(PLAN, root, observe)

    def test_refuse_unsafe_output_root(self) -> None:
        root = self.new_root()
        link = root / "alias"
        link.symlink_to(root, target_is_directory=True)
        with self.assertRaises(capture.Invalid):
            _ = capture.record(PLAN, link, observe)
        (root / ".git").touch()
        with self.assertRaises(capture.Invalid):
            _ = capture.record(PLAN, root, observe)

    def test_publish_error_leaves_failed_receipt(self) -> None:
        root = self.new_root()
        publish = os.replace

        def fail_commit(source: Path, destination: Path) -> None:
            if (
                destination.name == "receipt.json"
                and (destination.parent / "payload").exists()
            ):
                raise OSError("simulated write failure")
            publish(source, destination)

        with patch("os.replace", new=fail_commit), self.assertRaises(capture.Invalid):
            _ = capture.record(PLAN, root, observe)
        (run,) = root.iterdir()
        (receipt,) = run.glob("*/receipt.json")
        self.assertEqual(json.loads(receipt.read_bytes())["status"], "interrupted")
        self.assertEqual(
            json.loads((run / "index.json").read_bytes())["state"], "incomplete"
        )
        self.assertFalse(list(run.rglob("*.tmp")))

    def test_exception_does_not_disclose_observer_data(self) -> None:
        root = self.new_root()

        def fail(_job: capture.Job) -> capture.Observation:
            raise RuntimeError("CANARY /Users/test/private")

        with self.assertRaisesRegex(
            capture.Invalid, "^invalid highlight evidence$"
        ) as error:
            _ = capture.record(PLAN, root, fail)
        self.assertIsNone(error.exception.__context__)
        self.assertFalse(any(b"CANARY" in p.read_bytes() for p in root.rglob("*.json")))

    def test_missing_final_index_cannot_pass_despite_complete_rows(self) -> None:
        root = self.new_root()
        publish = os.replace

        def fail_commit(source: Path, destination: Path) -> None:
            if destination.name == "index.json" and destination.exists():
                raise OSError("simulated index failure")
            publish(source, destination)

        with patch("os.replace", new=fail_commit), self.assertRaises(capture.Invalid):
            _ = capture.record(PLAN, root, observe)
        (run,) = root.iterdir()
        rows = tuple(
            capture.Evidence(p.read_bytes(), (p.parent / "payload").read_bytes())
            for p in run.glob("*/receipt.json")
        )
        self.assertEqual(len(rows), 2)
        with self.assertRaises(capture.Invalid):
            _ = capture.verify(PLAN, (run / "index.json").read_bytes(), rows)
