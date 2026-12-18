#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

# Publishes the end-to-end scenario scorecard and its delta against a base commit.
# Whatever goes wrong, this script reports it and exits 0. It also states a verdict for the removal gate and leaves
# enforcing it to the workflow (pull requests only, see tests/e2e/README.md):
#   gate=blocked  the delta has a removed or disabled scenario
#   gate=clear    the delta has neither
#   gate=blocked  also when the scenario directory itself is gone (every scenario removed)
#   gate=skipped  no delta could be computed (no base, or a tool error), so nothing is claimed
# The verdict goes to $GITHUB_OUTPUT when set, and to the log as "scorecard gate: <verdict>".
#
# Environment:
#   OUT_DIR   directory for head.json / base.json (default: $RUNNER_TEMP/scenario-scorecard)
#   BASE_SHA  commit to compare against (push events); must be 40 lowercase hex digits and not all zeros
#   EVENT_NAME  with "pull_request", the base is the first parent of GITHUB_SHA (the merge commit that was
#             tested), not BASE_SHA, so a base branch that moved after the merge ref was built is not credited to the PR
#   SUMMARY   file to append Markdown to (default: $GITHUB_STEP_SUMMARY, else stdout)
#   GITHUB_ACTIONS  set to "true" by GitHub Actions; only then may the script fetch (shallow) from origin.
#             Elsewhere it never touches the clone, so a base or merge commit must already be present.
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
ack_hint="On a pull request the Smoke Test job fails unless the pull request has the \`scorecard-ack\` label \
(see tests/e2e/README.md)."
emit_gate() {
  echo "scorecard gate: ${gate}"
  if [[ -n ${GITHUB_OUTPUT:-} ]]; then
    printf 'gate=%s\n' "${gate}" >>"${GITHUB_OUTPUT}" || true
  fi
}

gate=skipped
if ! "${tool[@]}" --root "${root}" --format json >"${out}/head.json"; then
  rm -f "${out}/head.json"
  if [[ ! -d ${root} ]]; then
    # Deleting the whole directory removes every scenario; that is the gate's case, not a tool error.
    gate=blocked
    note "**Scenario scorecard gate:** \`${root}\` is missing, so this change removes every scenario. ${ack_hint}"
  else
    # An unreadable or invalid scenario file fails the end-to-end tests themselves.
    note "Scenario scorecard: the report for this commit could not be computed; see the step log."
  fi
  echo "::warning::scenario scorecard unavailable for this commit"
  emit_gate
  exit 0
fi

base_desc="the base commit"
# Never rewrite a developer's clone: shallow fetches are for CI checkouts only.
can_fetch=false
[[ ${GITHUB_ACTIONS:-} == true ]] && can_fetch=true
if [[ ${EVENT_NAME:-} == pull_request ]]; then
  if [[ ${GITHUB_SHA:-} =~ ^[0-9a-f]{40}$ && ${can_fetch} == true ]] &&
    git fetch --no-tags --depth=2 --quiet origin "${GITHUB_SHA}" 2>/dev/null; then
    base_sha=$(git rev-parse --verify --quiet "${GITHUB_SHA}^1" || true)
  else
    base_sha=
  fi
  base_desc="first parent of the tested merge"
fi

have_base=false
if [[ ! ${base_sha} =~ ^[0-9a-f]{40}$ || ${base_sha} =~ ^0+$ ]]; then
  note "Scenario scorecard delta skipped: no valid base commit is available for this event."
elif { git cat-file -e "${base_sha}^{commit}" 2>/dev/null ||
  { [[ ${can_fetch} == true ]] && git fetch --no-tags --depth=1 --quiet origin "${base_sha}"; }; } &&
  git archive "${base_sha}" "${root}" | tar -x -C "${base_tree}" &&
  "${tool[@]}" --root "${base_tree}/${root}" --format json >"${out}/base.json"; then
  have_base=true
  echo "scorecard base: ${base_sha} (${base_desc})"
else
  rm -f "${out}/base.json"
  note "Scenario scorecard delta skipped: the report for base commit \`${base_sha:0:12}\` could not be produced."
fi

if [[ ${have_base} == true ]]; then
  # Exit 3 is the removal verdict, not an error; anything else but 0 leaves the gate skipped.
  diff_status=0
  "${tool[@]}" diff "${out}/base.json" "${out}/head.json" --format markdown --fail-on-removal \
    >"${out}/delta.md" || diff_status=$?
  case ${diff_status} in
  0) gate=clear ;;
  3) gate=blocked ;;
  *) rm -f "${out}/delta.md" ;;
  esac
  if [[ -s "${out}/delta.md" ]]; then
    cat "${out}/delta.md" >>"${summary}"
    printf '\n' >>"${summary}"
    # Echoed so the headline is greppable in the job log, which the summary is not.
    grep -m1 -E 'scenarios,.*known failures' "${out}/delta.md" || true
  else
    note "Scenario scorecard delta could not be rendered."
  fi
fi

if [[ ${gate} == blocked ]]; then
  note "**Scenario scorecard gate:** this change removes or disables the scenarios listed above. ${ack_hint}"
fi
emit_gate

{
  printf '<details>\n<summary>Scenario scorecard for this commit</summary>\n\n'
  "${tool[@]}" --root "${root}" --format markdown || true
  printf '\n</details>\n'
} >>"${summary}"
exit 0
