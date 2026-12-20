#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

repo=${1:?Usage: download-ci.sh REPO MAIN_SHA EMPTY_OUTPUT_DIR}
sha=${2:?Usage: download-ci.sh REPO MAIN_SHA EMPTY_OUTPUT_DIR}
out=${3:?Usage: download-ci.sh REPO MAIN_SHA EMPTY_OUTPUT_DIR}
[[ "${sha}" =~ ^[0-9a-f]{40}$ ]]
[[ ! -e "${out}" ]] || {
  echo "Output already exists: ${out}" >&2
  exit 1
}
mkdir -m 700 -- "${out}"
cleanup() {
  status=$?
  if [[ "${status}" != 0 ]]; then rm -rf -- "${out}"; fi
}
trap cleanup EXIT

run=$(gh run list -R "${repo}" -w extension.yml --branch main --commit "${sha}" --status success --limit 1 --json databaseId,headSha \
  --jq '.[0] | select(.headSha == "'"${sha}"'") | .databaseId')
if [[ -z "${run}" || "${run}" == null ]]; then
  echo "No successful main Extension CI artifact for ${sha}" >&2
  exit 1
fi
artifact=$(gh api "repos/${repo}/actions/runs/${run}/artifacts" --jq '.artifacts | map(select(.name == "vsix" and .expired == false)) | if length == 1 then .[0] else null end')
artifact_id=$(jq -er '.id' <<<"${artifact}")
artifact_sha=$(jq -er '.workflow_run.head_sha' <<<"${artifact}")
[[ "${artifact_sha}" == "${sha}" ]]
digest=$(jq -er '.digest | select(startswith("sha256:")) | sub("^sha256:"; "")' <<<"${artifact}")
[[ "${digest}" =~ ^[0-9a-f]{64}$ ]]
gh api "repos/${repo}/actions/artifacts/${artifact_id}/zip" >"${out}/vsix.zip"
printf '%s  %s\n' "${digest}" "${out}/vsix.zip" | shasum -a 256 -c -
unzip -tq "${out}/vsix.zip"
vsix_entry=$(unzip -Z1 "${out}/vsix.zip" | grep -E '^[^/]+\.vsix$')
[[ "${vsix_entry}" != *$'\n'* ]]
unzip -p "${out}/vsix.zip" "${vsix_entry}" >"${out}/gvy.vsix"
unzip -p "${out}/gvy.vsix" extension/server/gls.jar >"${out}/gls.jar"
embedded_sha=$(unzip -p "${out}/gls.jar" version.properties | sed -n 's/^gitSha=//p')
[[ "${embedded_sha}" == "${sha}" ]]
unzip -p "${out}/gls.jar" version.properties >"${out}/version.properties"
shasum -a 256 "${out}/gvy.vsix" "${out}/gls.jar" >"${out}/files.sha256"
jq -n --arg repo "${repo}" --arg sha "${sha}" --arg run "${run}" --arg artifact "${artifact_id}" --arg digest "${digest}" \
  '{repository:$repo,gitSha:$sha,runId:$run,artifactId:$artifact,archiveSha256:$digest}' >"${out}/artifact.json"
