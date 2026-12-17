# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Mutation controls for paired highlighting reports, using only synthetic observations."""

from __future__ import annotations

import json
import unittest
from dataclasses import asdict, replace
from pathlib import Path

from tools.quality import highlight_capture as cap
from tools.quality import highlight_compare as score

SHA = "a" * 64
THEME = "e" * 64
VIEWS = cap.Cell("Invoice", 1, "C", "settled", THEME, SHA, 1)
A = cap.Build("a" * 40, "b" * 40, SHA)
B = cap.Build("b" * 40, "c" * 40, SHA)
PLAN = cap.Plan("0" * 32, A, B, score.RUBRIC, SHA, (VIEWS,))
CORPUS = (
    Path(__file__).resolve().parents[1] / "perf/bench/corpus/highlighting.json"
).read_bytes()


def perfect(cell: cap.Cell = VIEWS) -> score.Trace:
    # Manufacture a positive control from the reviewed requirements. Production adapters must measure each fact.
    requirements = score.targets(CORPUS, cell)
    return score.Trace(
        tokens=tuple(
            score.Token(r.start, r.end, r.expected, r.modifiers)
            for r in requirements
            if r.layer == "role"
        ),
        syntax=tuple((r.key, r.expected) for r in requirements if r.layer == "syntax"),
        paint=(SHA, SHA, "b" * 64)
        if any(r.layer == "style" for r in requirements)
        else None,
        discriminator=True,
    )


def sample(
    job: cap.Job, trace: score.Trace | None, status: str = "captured"
) -> score.Sample:
    payload = b"" if trace is None else trace.encode()
    row = cap.seal(
        job, cap.Observation(job.attempt, job.context, status, payload), 1, 2
    )
    return score.Sample(row, trace)


def report(*samples: score.Sample, plan: cap.Plan = PLAN) -> score.Report:
    index = cap.terminal_index(plan, tuple(item.evidence for item in samples))
    return score.compare(plan, CORPUS, index, samples)


def paired(
    left: score.Trace, right: score.Trace, cell: cap.Cell = VIEWS
) -> score.Report:
    plan = replace(PLAN, cells=(cell,))
    a, b = cap.schedule(plan)
    return report(sample(a, left), sample(b, right), plan=plan)


def verdict(result: score.Report, key: str) -> str:
    (row,) = (r for r in result.rows if r.key == key)
    return row.verdict


class CompareTest(unittest.TestCase):
    def test_same_total_hides_a_new_loss(self) -> None:
        trace = perfect()
        i = trace.tokens
        result = paired(
            replace(trace, tokens=i[:1] + i[2:]), replace(trace, tokens=i[:3] + i[4:])
        )
        self.assertEqual(verdict(result, "property-type"), "improved")
        self.assertEqual(verdict(result, "return-type"), "regressed")
        self.assertTrue(result.blocked)
        self.assertIn("property-type", result.markdown())
        self.assertIn("regressed", result.markdown())
        self.assertEqual(json.loads(result.json())["rows"][0]["case"], "Invoice")

    def test_same_paint_wrong_role_and_changed_failure(self) -> None:
        original = perfect()
        first, *rest = original.tokens
        wrong = replace(original, tokens=(replace(first, kind="method"), *rest))
        partial = replace(
            original, tokens=(replace(first, start=first.start + 1), *rest)
        )
        result = paired(original, wrong)
        self.assertEqual(verdict(result, "class"), "regressed")
        self.assertEqual(verdict(result, "parameter-style"), "preserved")
        self.assertEqual(verdict(paired(wrong, partial), "class"), "changed-failure")
        self.assertEqual(verdict(paired(wrong, wrong), "class"), "existing-failure")
        self.assertTrue(paired(wrong, wrong).blocked)

    def test_style_collision_and_unproven_attribution(self) -> None:
        trace = perfect()
        broken = replace(trace, paint=("b" * 64, SHA, "b" * 64))
        self.assertEqual(verdict(paired(broken, trace), "parameter-style"), "improved")
        for unknown in (
            replace(trace, discriminator=False),
            replace(trace, paint=(SHA,) * 3),
            replace(trace, paint=None),
        ):
            self.assertEqual(
                verdict(paired(trace, unknown), "parameter-style"), "inconclusive"
            )
        repainted = replace(trace, paint=("c" * 64, "c" * 64, "d" * 64))
        result = paired(trace, repainted)
        self.assertEqual(verdict(result, "parameter-style"), "preserved")
        self.assertTrue(any(r.paint_changed for r in result.rows))

    def test_missing_or_invalid_receipts_retain_inventory(self) -> None:
        a, b = cap.schedule(PLAN)
        left, right = sample(a, perfect()), sample(b, perfect())
        index = cap.terminal_index(PLAN, (left.evidence, right.evidence))
        for rows in (
            (left,),
            (right, right),
            (left, replace(right, trace=replace(perfect(), tokens=()))),
        ):
            result = score.compare(PLAN, CORPUS, index, rows)
            self.assertTrue(result.blocked)
            self.assertEqual(len(result.rows), len(score.targets(CORPUS, VIEWS)))
            self.assertEqual(verdict(result, "class"), "inconclusive")
        for changed in (
            replace(PLAN, tools=THEME),
            replace(PLAN, cells=(replace(VIEWS, theme=SHA),)),
        ):
            self.assertTrue(
                score.compare(changed, CORPUS, index, (left, right)).blocked
            )

    def test_unhealthy_base_cannot_award_an_improvement_or_hide_candidate_failure(
        self,
    ) -> None:
        a, b = cap.schedule(PLAN)
        candidate = sample(b, replace(perfect(), tokens=()))
        for left in (
            sample(a, None, "observer-error"),
            sample(a, replace(perfect(), healthy=False)),
        ):
            result = report(left, candidate)
            (row,) = (r for r in result.rows if r.key == "property-type")
            self.assertEqual((row.verdict, row.candidate), ("inconclusive", "missing"))
            self.assertTrue(result.blocked)

    def test_forbidden_intersections_and_required_modifiers(self) -> None:
        safety = replace(VIEWS, case="Safety", variant="lsp", theme=None)
        original = perfect(safety)
        overlay = replace(
            original, tokens=(score.Token(0, 2, "class"), *original.tokens)
        )
        self.assertEqual(
            verdict(paired(original, overlay, safety), "emoji-comment"), "regressed"
        )
        status = replace(safety, case="Status")
        expected = perfect(status)
        changed = tuple(
            replace(t, modifiers=("static",)) if t.kind == "property" else t
            for t in expected.tokens
        )
        self.assertEqual(
            verdict(paired(expected, replace(expected, tokens=changed), status), "ok"),
            "regressed",
        )

    def test_syntax_and_role_coverage_stay_separate(self) -> None:
        syntax = replace(VIEWS, stage="syntax", variant="B", theme=None, case="Pattern")
        trace = perfect(syntax)
        missing = replace(trace, syntax=trace.syntax[1:])
        self.assertEqual(
            verdict(paired(trace, missing, syntax), "body"), "inconclusive"
        )
        wrong = replace(trace, syntax=(("body", "string"), *trace.syntax[1:]))
        result = paired(trace, wrong, syntax)
        self.assertEqual(verdict(result, "body"), "regressed")
        self.assertNotIn("role", {r.layer for r in result.rows})

    def test_missing_observer_is_not_a_product_timeout(self) -> None:
        a, b = cap.schedule(PLAN)
        lost = sample(b, None, "interrupted")
        pending = score.Trace(deadline=True)
        self.assertEqual(
            verdict(report(sample(a, perfect()), lost), "delivery"), "inconclusive"
        )
        timed = sample(b, pending, "delivery-timeout")
        result = report(sample(a, perfect()), timed)
        self.assertEqual(verdict(result, "delivery"), "regressed")
        self.assertEqual(verdict(result, "property-type"), "inconclusive")
        for invalid in (
            replace(pending, healthy=False),
            replace(pending, control=False),
            replace(pending, dispatched=False),
            score.Trace(),
        ):
            result = report(
                sample(a, perfect()), sample(b, invalid, "delivery-timeout")
            )
            self.assertEqual(verdict(result, "delivery"), "inconclusive")

    def test_delivery_improvement_requires_repeat_and_leaves_paint_unscored(
        self,
    ) -> None:
        a, b = cap.schedule(PLAN)
        timed = score.Trace(deadline=True, signature=SHA)
        lost = sample(a, timed, "delivery-timeout")
        self.assertEqual(
            verdict(report(lost, sample(b, perfect())), "delivery"), "inconclusive"
        )
        both = report(lost, sample(b, timed, "delivery-timeout"))
        self.assertTrue(both.blocked)
        self.assertEqual(verdict(both, "delivery"), "existing-failure")
        plan = replace(PLAN, cells=(VIEWS, replace(VIEWS, replicate=2)))
        samples = tuple(
            sample(job, timed, "delivery-timeout")
            if job.side == "base"
            else sample(job, perfect())
            for job in cap.schedule(plan)
        )
        result = report(*samples, plan=plan)
        self.assertEqual(
            [r.verdict for r in result.rows if r.key == "delivery"], ["improved"] * 2
        )
        self.assertTrue(result.blocked)
        self.assertEqual(
            [r.verdict for r in result.rows if r.key == "parameter-style"],
            ["inconclusive"] * 2,
        )
        self.assertEqual(result.json(), report(*reversed(samples), plan=plan).json())

    def test_invalid_inputs_and_private_data_never_reach_output(self) -> None:
        trace = perfect()
        with self.assertRaises(cap.Invalid):
            _ = score.targets(CORPUS + b" ", VIEWS)
        with self.assertRaises(cap.Invalid):
            _ = score.compare(replace(PLAN, rubric=THEME), CORPUS, b"", ())
        for token in (
            score.Token(0, 99999, "class"),
            score.Token(0, 2, "CANARY /Users/test"),
            trace.tokens[0],
        ):
            result = paired(trace, replace(trace, tokens=(*trace.tokens, token)))
            self.assertTrue(result.blocked)
            self.assertNotIn("CANARY", result.markdown())
            self.assertNotIn("CANARY", result.json())

    def test_rendered_lexical_control_requires_observations(self) -> None:
        for variant in ("A", "B"):
            cell = replace(VIEWS, variant=variant)
            blank = score.Trace()
            self.assertTrue(paired(blank, blank, cell).blocked)
            trace = perfect(cell)
            self.assertFalse(paired(trace, trace, cell).blocked)
            self.assertTrue(
                paired(
                    trace, replace(trace, tokens=(score.Token(0, 1, "class"),)), cell
                ).blocked
            )

    def test_undo_and_partial_suffix_guard(self) -> None:
        partial = replace(VIEWS, case="Edit", version=2, variant="lsp", theme=None)
        trace = perfect(partial)
        self.assertEqual(len(trace.tokens), 2)
        stale = replace(trace, tokens=(*trace.tokens, score.Token(62, 66, "method")))
        result = paired(trace, stale, partial)
        self.assertTrue(result.blocked)
        self.assertEqual(verdict(result, "removed-trim"), "regressed")
        self.assertEqual(len(perfect(replace(partial, version=3)).tokens), 4)

    def test_timeout_signature_must_match_the_repeat(self) -> None:
        plan = replace(PLAN, cells=(VIEWS, replace(VIEWS, replicate=2)))
        for first, second in ((None, None), (SHA, THEME)):
            timed = iter([first, second])
            samples = tuple(
                sample(
                    job,
                    score.Trace(deadline=True, signature=next(timed)),
                    "delivery-timeout",
                )
                if job.side == "base"
                else sample(job, perfect())
                for job in cap.schedule(plan)
            )
            result = report(*samples, plan=plan)
            self.assertEqual(
                [r.verdict for r in result.rows if r.key == "delivery"],
                ["inconclusive"] * 2,
            )

    def test_whole_corpus_preserves_separate_denominators(self) -> None:
        cells = tuple(replace(VIEWS, case=name) for name in cap.CASES)
        plan = replace(
            PLAN,
            cells=(
                *cells,
                *(replace(c, stage="syntax", variant="A", theme=None) for c in cells),
            ),
        )
        samples = tuple(sample(job, perfect(job.cell)) for job in cap.schedule(plan))
        result = report(*samples, plan=plan)
        self.assertFalse(result.blocked)
        for layer, count in (
            ("role", 40),
            ("syntax", 26),
            ("forbidden", 11),
            ("style", 5),
            ("delivery", 14),
        ):
            self.assertEqual(sum(row.layer == layer for row in result.rows), count)

    def test_report_keeps_theme_groups_and_explicit_role_requirements(self) -> None:
        second = replace(VIEWS, theme="f" * 64)
        plan = replace(PLAN, cells=(VIEWS, second))
        result = report(
            *(sample(job, perfect(job.cell)) for job in cap.schedule(plan)), plan=plan
        )
        counts = {
            "role": {"preserved": 10},
            "style": {"preserved": 1},
            "delivery": {"preserved": 1},
        }
        self.assertEqual(
            json.loads(result.json())["groups"],
            [{"cell": asdict(cell), "counts": counts} for cell in plan.cells],
        )
        self.assertIn("count-declaration", result.markdown())
        self.assertIn("eeeeeeeeeeee", result.markdown())
        self.assertIn("ffffffffffff", result.markdown())
        self.assertIn("parameter", result.markdown())

    def test_different_wrong_token_modifiers_are_a_changed_failure(self) -> None:
        original = perfect()
        first, *rest = original.tokens
        old = replace(original, tokens=(replace(first, kind="variable"), *rest))
        new = replace(
            original,
            tokens=(replace(first, kind="variable", modifiers=("readonly",)), *rest),
        )
        self.assertEqual(verdict(paired(old, new), "class"), "changed-failure")

    def test_unsupported_and_malformed_probes_fail_closed(self) -> None:
        syntax = replace(VIEWS, variant="A", theme=None, stage="syntax")
        trace = perfect(syntax)
        duplicate = replace(trace, syntax=(*trace.syntax, trace.syntax[0]))
        self.assertTrue(paired(trace, duplicate, syntax).blocked)
        cell = replace(VIEWS, case="Safety")
        emoji = perfect(cell)
        for token in (
            score.Token(3, 4, "class"),
            score.Token(0, 1, "class", ("private",)),
        ):
            result = paired(emoji, replace(emoji, tokens=(token, *emoji.tokens)), cell)
            self.assertEqual(verdict(result, "delivery"), "inconclusive")
