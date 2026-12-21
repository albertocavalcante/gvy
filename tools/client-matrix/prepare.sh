#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

scenario=${1:?Usage: prepare.sh SCENARIOS_JSON EMPTY_WORKSPACE_DIR}
workspace=${2:?Usage: prepare.sh SCENARIOS_JSON EMPTY_WORKSPACE_DIR}
jq -e '.version == 1 and (.projects | type == "array" and length > 0)' "${scenario}" >/dev/null
projects=$(jq -ce '.projects[]' "${scenario}")
[[ ! -e "${workspace}" ]] || {
  echo "Workspace already exists: ${workspace}" >&2
  exit 1
}
scratch=$(mktemp -d)
created=false
cleanup() {
  status=$?
  rm -rf -- "${scratch}"
  if [[ "${created}" == true && "${status}" != 0 ]]; then
    rm -rf -- "${workspace}"
  fi
}
trap cleanup EXIT
mkdir -m 700 -- "${workspace}"
created=true

# Fetch each pinned public snapshot without executing its build or checking out
# any hooks/configuration. Only the named source file enters the workspace.
while IFS= read -r project; do
  id=$(jq -er '.id' <<<"${project}")
  file=$(jq -er '.file' <<<"${project}")
  [[ "${id}" =~ ^[a-zA-Z0-9_-]+$ && "${file}" =~ ^[a-zA-Z0-9_-]+\.groovy$ ]]
  mkdir -- "${workspace}/${id}"
  if jq -e 'has("source")' <<<"${project}" >/dev/null; then
    repo=$(jq -er '.source.repo' <<<"${project}")
    commit=$(jq -er '.source.commit' <<<"${project}")
    path=$(jq -er '.source.path' <<<"${project}")
    [[ "${repo}" == https://github.com/* && "${commit}" =~ ^[0-9a-f]{40}$ ]]
    git init -q "${scratch}/${id}"
    git -C "${scratch}/${id}" fetch -q --depth=1 "${repo}" "${commit}"
    fetched_sha=$(git -C "${scratch}/${id}" rev-parse FETCH_HEAD)
    [[ "${fetched_sha}" == "${commit}" ]]
    git -C "${scratch}/${id}" show "${commit}:${path}" >"${workspace}/${id}/${file}"
    printf '%s %s %s\n' "${id}" "${commit}" "${path}"
  else
    jq -jer '.text | strings' <<<"${project}" >"${workspace}/${id}/${file}"
  fi
done <<<"${projects}"
