#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

# Write observe-job.json (job identity for tools/ci/ci_observe.py) into each
# given directory, so an uploaded artifact says which job produced it. The
# artifacts API does not. Never fails the job: without a positive-integer
# CHECK_RUN_ID nothing is written.
#
# Usage: CHECK_RUN_ID=<job.check_run_id> RUN_ATTEMPT=<github.run_attempt> \
#        write-observe-job.sh <directory>...
set -euo pipefail

if [[ ! ${CHECK_RUN_ID:-} =~ ^[1-9][0-9]*$ || ! ${RUN_ATTEMPT:-} =~ ^[1-9][0-9]*$ ]]; then
    echo "::notice::observe-job.json not written: CHECK_RUN_ID or RUN_ATTEMPT is not a positive integer"
    exit 0
fi
for dir in "$@"; do
    # A missing directory means the job produced nothing to upload; creating it would upload an artifact holding
    # only this file.
    if [[ ! -d ${dir} ]]; then
        echo "::notice::observe-job.json not written: ${dir} does not exist"
        continue
    fi
    printf '{"schemaVersion":1,"checkRunId":%s,"runAttempt":%s}\n' \
        "${CHECK_RUN_ID}" "${RUN_ATTEMPT}" >"${dir}/observe-job.json" ||
        echo "::notice::observe-job.json not written to ${dir}"
done
