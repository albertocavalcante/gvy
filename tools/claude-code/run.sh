#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
# Run five short native Claude Code sessions against a verified main CI artifact.
set -euo pipefail
umask 077

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
plugin="${script_dir}/../../editors/claude-code"
repo=albertocavalcante/gvy
commit=${1:-$(jq -er .commit "${plugin}/pin.json")}
if [[ ! ${commit} =~ ^[0-9a-f]{40}$ ]]; then
  printf 'Expected a full main commit SHA, got %s\n' "${commit}" >&2
  exit 2
fi
# Case selection and configuration validation run before downloading anything.
cases=${GVY_CASES:-jenkins,gradle,spock,unopened,grails}
IFS=, read -r -a selected_cases <<<"${cases}"
for name in "${selected_cases[@]}"; do
  case "${name}" in
  jenkins | gradle | spock | unopened | grails) ;;
  *)
    printf 'Unknown case: %s\n' "${name}" >&2; exit 2
    ;;
  esac
done
claude_bin=${GVY_CLAUDE_BIN:-claude}
if [[ ${claude_bin##*/} == claude-as ]]; then
  printf '%s\n' 'Use claude directly or a dedicated wrapper that honors HOME and CLAUDE_CONFIG_DIR.' >&2
  exit 2
fi
test_config=
if [[ -n ${GVY_CLAUDE_TEST_CONFIG:-} ]]; then
  test_config=$(cd -- "${GVY_CLAUDE_TEST_CONFIG}" && pwd -P)
  owner_home=$(cd -- "${HOME}" && pwd -P)
  active_config=${CLAUDE_CONFIG_DIR:-${owner_home}/.claude}
  if [[ -d ${active_config} ]]; then
    active_config=$(cd -- "${active_config}" && pwd -P)
  fi
  # Caller must affirm that an existing configuration is dedicated to this replay.
  if [[ ! -f ${test_config}/.gvy-claude-replay || -L ${test_config}/.gvy-claude-replay ||
    ${test_config} == "${owner_home}" || ${test_config} == "${owner_home}/.claude" ||
    ${test_config} == "${owner_home}/.claude/"* || ${test_config} == "${active_config}" ||
    ${test_config} == "${active_config}/"* || ${active_config} == "${test_config}/"* ]]; then
    printf '%s\n' 'Supply a dedicated test config with a .gvy-claude-replay marker, outside your active Claude config.' >&2
    exit 2
  fi
fi
output=${2:?Usage: run.sh <full-main-sha> <empty-output-directory>}
mkdir -p -- "${output}"
output=$(cd -- "${output}" && pwd)
output_contents=$(ls -A "${output}")
if [[ -n ${output_contents} ]]; then
  printf 'Output must be empty: %s\n' "${output}" >&2
  exit 2
fi
scratch=$(mktemp -d "${TMPDIR:-/tmp}/gvy-claude-replay.XXXXXXXX")
trap 'rm -rf -- "$scratch"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -p "${scratch}"/{home,config,cache,corpus}

# Freeze exact main CI run, artifact metadata and archive digest before starting a model.
if [[ -n ${GVY_CI_ARCHIVE:-} ]]; then
  archive=${GVY_CI_ARCHIVE}
  cp "${GVY_CI_METADATA:?Supply the matching GitHub artifact metadata JSON}" "${output}/artifact.json"
  run=$(jq -er .workflow_run.id "${output}/artifact.json")
  artifact=$(jq -er .id "${output}/artifact.json")
else
  # A completed producer can publish the exact artifact before the full workflow finishes.
  run=
  candidates=$(gh api "repos/${repo}/actions/runs?head_sha=${commit}&branch=main&per_page=100" --jq '.workflow_runs[] | select(.name == "Extension CI" and .head_branch == "main") | .id')
  while read -r candidate; do
    [[ -n ${candidate} ]] || continue
    producer=$(gh api "repos/${repo}/actions/runs/${candidate}/jobs?per_page=100" --jq '.jobs[] | select(.name == "Build current server" and .conclusion == "success") | .id')
    [[ -n ${producer} ]] || continue
    artifact=$(gh api "repos/${repo}/actions/runs/${candidate}/artifacts?per_page=100" --jq '[.artifacts[] | select(.name == "current-editor-server" and .expired == false)] | first | .id // empty')
    if [[ -n ${artifact} ]]; then
      run=${candidate}
      break
    fi
  done <<<"${candidates}"
  if [[ -z ${run} ]]; then
    printf 'No available artifact from a successful server producer for main %s\n' "${commit}" >&2
    exit 3
  fi
  gh api "repos/${repo}/actions/artifacts/${artifact}" >"${output}/artifact.json"
  archive="${scratch}/artifact.zip"
  gh api "repos/${repo}/actions/artifacts/${artifact}/zip" >"${archive}"
fi
jq -e --arg sha "${commit}" --argjson run "${run}" '.name == "current-editor-server" and .workflow_run.head_sha == $sha and .workflow_run.head_branch == "main" and .workflow_run.id == $run and (.digest | test("^sha256:[0-9a-f]{64}$"))' "${output}/artifact.json" >/dev/null
zip_sha=$(jq -er '.digest | sub("^sha256:"; "")' "${output}/artifact.json")
printf '%s  %s\n' "${zip_sha}" "${archive}" | shasum -a 256 -c -
mkdir -p "${scratch}/cache/${commit}"
jar="${scratch}/cache/${commit}/gls.jar"
unzip -p "${archive}" gls.jar >"${jar}"
jar_sha=$(shasum -a 256 "${jar}" | cut -d ' ' -f1)
unzip -p "${jar}" version.properties >"${output}/version.properties"
rg -qx "gitSha=${commit}" "${output}/version.properties"
rg -qx 'gitDirty=false' "${output}/version.properties"
rg -qx 'gitBranch=main' "${output}/version.properties"
rg -Fqx "ciRunUrl=https://github.com/${repo}/actions/runs/${run}" "${output}/version.properties"
[[ ${archive} != "${scratch}/artifact.zip" ]] || rm -- "${archive}"

# Use the committed plugin launcher and config, interposing only the wire recorder.
cp -R "${plugin}" "${scratch}/plugin"
jq -n --arg repository "${repo}" --arg commit "${commit}" --argjson run "${run}" --argjson artifact "${artifact}" \
  --arg zip "${zip_sha}" --arg jar "${jar_sha}" \
  '{repository:$repository,commit:$commit,run:$run,artifact:$artifact,zip_sha256:$zip,jar_sha256:$jar}' >"${scratch}/plugin/pin.json"
cp "${scratch}/plugin/pin.json" "${output}/pin.json"
python=$(command -v python3)
manifest="${scratch}/plugin/.claude-plugin/plugin.json"
jq --arg python "${python}" --arg trace "${script_dir}/trace_lsp.py" --arg launcher "${scratch}/plugin/scripts/gvy-server" \
  '.lspServers.gvy.command=$python | .lspServers.gvy.args=[$trace,$launcher] | .lspServers.gvy.startupTimeout=30000' "${manifest}" >"${scratch}/manifest.json"
mv "${scratch}/manifest.json" "${manifest}"
cp "${manifest}" "${output}/trace-manifest.json"

# Use a separate temporary config by default. An explicitly supplied test config may already be authenticated.
# A real model invocation can also use the user's environment-based authentication.
export HOME="${scratch}/home" CLAUDE_CONFIG_DIR="${test_config:-${scratch}/config}" GVY_CLAUDE_CACHE="${scratch}/cache"
"${claude_bin}" --version >"${output}/claude-version.txt"
java=${GVY_CLAUDE_JAVA:-${JAVA_HOME:+${JAVA_HOME}/bin/java}}
java=${java:-java}
"${java}" -Xmx64m -version >"${output}/java-version.txt" 2>&1
"${claude_bin}" plugin validate "${scratch}/plugin" >"${output}/plugin-validation.txt" 2>&1

# Clone only immutable public inputs, never execute repository build scripts.
clone_at() {
  local project=$1 remote=$2 sha=$3 dest="${scratch}/corpus/$1"
  git init -q "${dest}"
  git -C "${dest}" fetch -q --depth 1 "https://github.com/${remote}.git" "${sha}"
  git -C "${dest}" checkout -q --detach FETCH_HEAD
  actual_sha=$(git -C "${dest}" rev-parse HEAD)
  [[ ${actual_sha} == "${sha}" ]]
  printf '%s %s %s\n' "${project}" "${remote}" "${sha}" >>"${output}/corpus.txt"
  scratch_kib=$(du -sk "${scratch}" | cut -f1)
  if [[ ${scratch_kib} -ge 2097152 ]]; then
    printf 'Scratch exceeds 2 GiB limit.\n' >&2
    exit 4
  fi
}
clone_at jenkins jenkins-infra/pipeline-library ad236e68201ee4cd587431b79217f1ecc48f352c
clone_at gradle spring-guides/gs-gradle 878317c9a4a70d9b63ee649a5d5d274a4188ba91
clone_at spock spockframework/spock-example 1b75e0e0d274406afa43fbcda8855de46b41262e
clone_at grails grails-samples/grails-petclinic 9dc17e14402faf11b86574c5330d8a2eacb586c8
if [[ ${GVY_PREPARE_ONLY:-0} == 1 ]]; then
  printf 'Artifact, plugin, corpus prepared; no model invocation. Evidence %s\n' "${output}"
  exit 0
fi

probe() {
  local name=$1 project=$2 tools=$3 turns=$4 prompt=$5
  shift 5
  printf '%s\n' "${prompt}" >"${output}/${name}.prompt.txt"
  local status=0
  (
    cd "${scratch}/corpus/${project}"
    GVY_WIRE_TRACE="${output}/${name}.wire.jsonl" timeout --kill-after=10s 120s "${claude_bin}" -p \
      --model haiku --effort low --plugin-dir "${scratch}/plugin" --tools "${tools}" --allowedTools "${tools}" \
      --strict-mcp-config --no-session-persistence --max-turns "${turns}" --output-format stream-json --verbose \
      --debug-file "${scratch}/${name}.debug.log" "$@" -- "${prompt}"
  ) >"${scratch}/${name}.raw.jsonl" 2>"${scratch}/${name}.err" || status=$?
  printf '%s %s\n' "${name}" "${status}" >>"${output}/exits.txt"
  # Keep protocol and model-visible public-fixture content, dropping account/session IDs and unrelated debug data.
  jq -c 'if .type=="system" and .subtype=="init" then {type,subtype,tools,model} elif .type=="assistant" or .type=="user" then {type,content:.message.content} elif .type=="result" then {type,duration_ms,duration_api_ms,result,num_turns,is_error,usage} else empty end' \
    "${scratch}/${name}.raw.jsonl" >"${output}/${name}.claude.jsonl"
  if [[ -f "${scratch}/${name}.debug.log" ]]; then
    rg 'LSP PROTOCOL|PASSIVE DIAGNOSTICS|LSP Diagnostics:|Received diagnostics|ContentModified error' "${scratch}/${name}.debug.log" >"${output}/${name}.client-lsp.log" || true
  fi
  printf '%s exit=%s\n' "${name}" "${status}"
  if ((status != 0)) || ! jq -e 'select(.type=="result" and .is_error==false)' "${output}/${name}.claude.jsonl" >/dev/null; then
    printf 'Missing successful model result for %s; remaining quota-preserving probes skipped.\n' "${name}" >&2
    exit 5
  fi
}
if [[ ",${cases}," == *",jenkins,"* ]]; then
  probe jenkins jenkins LSP,Read 7 'Use the LSP tool only. Begin without Read: request documentSymbol on extensionless Jenkinsfile. Then on vars/buildPluginWithGradle.groovy at line 13 column 8 (timeoutValue) use goToDefinition, hover, findReferences and documentSymbol. If possible workspaceSymbol for buildPlugin. Return short observations from each call, including failures. Do not run builds or modify files.'
fi
if [[ ",${cases}," == *",gradle,"* ]]; then
  probe gradle gradle LSP,Read 6 "Use LSP only, without Read first: hover at complete/build.gradle line 9 column 5 (mavenCentral), documentSymbol on that file, and hover at line 25 column 5 (implementation). Then documentSymbol on ${scratch}/corpus/grails/grails-app/controllers/org/grails/samples/OwnerController.groovy. Summarize actual results and errors. Do not execute builds or modify files." --add-dir "${scratch}/corpus/grails"
fi
if [[ ",${cases}," == *",spock,"* ]]; then
  probe spock spock LSP,Read,Edit 9 'First use LSP without Read: in src/test/groovy/DataDrivenSpec.groovy at line 43 column 5 (person), request goToDefinition, findReferences, hover and documentSymbol. Then Read the file and use Edit exactly once to replace "person.getSex() == sex" with "person.getSex( == sex", an intentional syntax error in this disposable clone. Use LSP hover at line 43 again. Summarize the actual results and whether an automatic diagnostic was delivered after Edit, quoting its text if present. Do not fix the edit, run builds, search, or use other tools.'
  git -C "${scratch}/corpus/spock" show HEAD:src/test/groovy/DataDrivenSpec.groovy >"${scratch}/corpus/spock/src/test/groovy/DataDrivenSpec.groovy"
fi
if [[ ",${cases}," == *",unopened,"* ]]; then
  probe unopened spock LSP,Read,Edit 6 'Without using LSP first, Read src/test/groovy/HelloSpockSpec.groovy and Edit exactly once replacing "name.size() == length" with "name.size( == length". It is a disposable clone. Then use LSP documentSymbol on src/test/groovy/DataDrivenSpec.groovy (use the full path). Then Read src/test/groovy/HelloSpockSpec.groovy again. Report any automatic syntax diagnostic attached to your context after Edit. Do not fix the change, run builds, or use other tools.'
fi
if [[ ",${cases}," == *",grails,"* ]]; then
  probe grails grails LSP,Read 7 'Use LSP only and do not Read any files: on grails-app/controllers/org/grails/samples/OwnerController.groovy at line 9 column 27 (Owner), request goToDefinition, findReferences, and hover. Request workspaceSymbol with query Owner, using the controller as filePath. Then goToDefinition at line 12 column 34 (createOwner). Tell me whether the available LSP tool schema supports rename; if it does, do not apply edits. Summarize exact destinations, references, error/empty responses and symbol query in short bullets.'
fi
printf 'Evidence %s\n' "${output}"
