#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

script_dir=$(dirname -- "${BASH_SOURCE[0]}")
script_dir=$(cd -- "${script_dir}" && pwd)
test_dir=$(mktemp -d)
trap 'rm -rf "${test_dir}"' EXIT
mkdir "${test_dir}/bin"
cat >"${test_dir}/bin/curl" <<'STUB'
#!/bin/sh
case "$*" in
    *"-X DELETE"*)
        case "$*" in
            *--fail-with-body*) ;;
            *) echo 'DELETE missing --fail-with-body' >&2; exit 99 ;;
        esac
        case "$*" in
            */runners/102)
                printf '{"message":"Not Found"}\n'
                exit 22
                ;;
            *)
                exit 0
                ;;
        esac
        ;;
esac
case "${RUNNER_TEST_RESPONSE-}" in
    fail) echo 'offline' >&2; exit 22 ;;
    invalid) printf 'not json\n' ;;
    offline_two)
        printf '{"runners":[{"id":101,"name":"runner-ok","status":"offline","labels":[{"name":"test"}]},{"id":102,"name":"runner-404","status":"offline","labels":[{"name":"test"}]}]}\n'
        ;;
    offline_ok)
        printf '{"runners":[{"id":201,"name":"runner-a","status":"offline","labels":[{"name":"test"}]},{"id":202,"name":"runner-b","status":"offline","labels":[{"name":"test"}]}]}\n'
        ;;
    *) printf '{"runners":[]}\n' ;;
esac
STUB
chmod +x "${test_dir}/bin/curl"
export PATH="${test_dir}/bin:${PATH}"
export GITHUB_REPOSITORY=owner/repo GITHUB_TOKEN=test LABEL_NAME=test MODE=check
export GITHUB_OUTPUT="${test_dir}/output" GITHUB_STEP_SUMMARY="${test_dir}/summary"
export RUNNER_TEST_RESPONSE=fail
if "${BASH}" "${script_dir}/runner-status.sh" >"${test_dir}/log" 2>&1; then
    echo 'API failure was not reported.' >&2
    exit 1
fi
grep -Fq 'Failed to fetch runners' "${test_dir}/log"
export RUNNER_TEST_RESPONSE=invalid
if "${BASH}" "${script_dir}/runner-status.sh" >"${test_dir}/log" 2>&1; then
    echo 'Invalid API JSON was accepted.' >&2
    exit 1
fi
export RUNNER_TEST_RESPONSE=empty
"${BASH}" "${script_dir}/runner-status.sh" >"${test_dir}/log" 2>&1
grep -Fxq 'runner_count=0' "${GITHUB_OUTPUT}"
grep -Fxq 'has_runners=false' "${GITHUB_OUTPUT}"
echo 'Runner check rejects API failures and malformed JSON.'

# prune-offline: failed DELETE is not counted as deleted and is reported in summary.
: >"${GITHUB_OUTPUT}"
: >"${GITHUB_STEP_SUMMARY}"
MODE=prune-offline RUNNER_TEST_RESPONSE=offline_two "${BASH}" "${script_dir}/runner-status.sh" >"${test_dir}/log" 2>&1
grep -Fxq 'pruned_count=1' "${GITHUB_OUTPUT}"
grep -Fq 'Deleted 1 of 2 offline runner(s)' "${GITHUB_STEP_SUMMARY}"
grep -Fq 'runner-404 (ID: 102)' "${GITHUB_STEP_SUMMARY}"
grep -Fq 'Failed to delete runner runner-404 (ID: 102)' "${test_dir}/log"
echo 'Runner prune-offline reports failed deletes in job summary.'

# prune-offline: successful deletes report full count and no failure section.
: >"${GITHUB_OUTPUT}"
: >"${GITHUB_STEP_SUMMARY}"
MODE=prune-offline RUNNER_TEST_RESPONSE=offline_ok "${BASH}" "${script_dir}/runner-status.sh" >"${test_dir}/log" 2>&1
grep -Fxq 'pruned_count=2' "${GITHUB_OUTPUT}"
grep -Fq 'Deleted 2 of 2 offline runner(s)' "${GITHUB_STEP_SUMMARY}"
if grep -Fq 'Failed to Delete' "${GITHUB_STEP_SUMMARY}"; then
    echo 'Successful prune must not emit failure section.' >&2
    exit 1
fi
echo 'Runner prune-offline counts successful deletes accurately.'
