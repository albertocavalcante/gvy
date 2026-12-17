#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

# Publishes the end-to-end scenario scorecard and its delta against a base commit.
# Informational only: whatever goes wrong, this script reports it and exits 0.
#
# Environment:
#   OUT_DIR   directory for head.json / base.json (default: $RUNNER_TEMP/scenario-scorecard)
#   BASE_SHA  commit to compare against; empty or all zeros skips the comparison
#   SUMMARY   file to append Markdown to (default: $GITHUB_STEP_SUMMARY, else stdout)
#   RUNNER    command that runs the tool (default: the pinned .reuse uv project)
set -uo pipefail

root=tests/e2e/resources/scenarios
out=${OUT_DIR:-${RUNNER_TEMP:-/tmp}/scenario-scorecard}
base_sha=${BASE_SHA:-}
summary=${SUMMARY:-${GITHUB_STEP_SUMMARY:-/dev/stdout}}
read -r -a tool <<<"${RUNNER:-uv run --offline --locked --project .reuse python}"
tool+=(tools/quality/scenario_scorecard.py)

mkdir -p "${out}"
base_tree=$(mktemp -d)
trap 'rm -rf "${base_tree}"' EXIT

note() { printf '%s\n\n' "$1" >>"${summary}"; }

if ! "${tool[@]}" --root "${root}" --format json >"${out}/head.json"; then
  rm -f "${out}/head.json"
  note "Scenario scorecard: the report for this commit could not be computed; see the step log."
  echo "::warning::scenario scorecard unavailable for this commit"
  exit 0
fi

have_base=false
if [[ -z "${base_sha}" || "${base_sha}" =~ ^0+$ ]]; then
  note "Scenario scorecard delta skipped: no base commit is available for this event."
elif { git cat-file -e "${base_sha}^{commit}" 2>/dev/null ||
  git fetch --no-tags --depth=1 --quiet origin "${base_sha}"; } &&
  git archive "${base_sha}" "${root}" | tar -x -C "${base_tree}" &&
  "${tool[@]}" --root "${base_tree}/${root}" --format json >"${out}/base.json"; then
  have_base=true
else
  rm -f "${out}/base.json"
  note "Scenario scorecard delta skipped: the report for base commit \`${base_sha:0:12}\` could not be produced."
fi

if [[ ${have_base} == true ]]; then
  "${tool[@]}" diff "${out}/base.json" "${out}/head.json" --format markdown >"${out}/delta.md" || true
  if [[ -s "${out}/delta.md" ]]; then
    cat "${out}/delta.md" >>"${summary}"
    printf '\n' >>"${summary}"
    # Echoed so the headline is greppable in the job log, which the summary is not.
    grep -m1 -E 'scenarios,.*known failures' "${out}/delta.md" || true
  else
    note "Scenario scorecard delta could not be rendered."
  fi
fi

{
  printf '<details>\n<summary>Scenario scorecard for this commit</summary>\n\n'
  "${tool[@]}" --root "${root}" --format markdown || true
  printf '\n</details>\n'
} >>"${summary}"
exit 0
