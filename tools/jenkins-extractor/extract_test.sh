#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

# Unit tests for tools/jenkins-extractor/extract.sh helper functions under set -euo pipefail.
# shellcheck disable=SC2310,SC2311,SC2312
set -euo pipefail

script="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/extract.sh"
# shellcheck source=/dev/null
source "${script}"

tmp=$(mktemp -d)
trap 'rm -rf "${tmp}"' EXIT

fails=0
expect() {
    local description="$1"
    local expected="$2"
    local actual="$3"
    if [[ "${expected}" == "${actual}" ]]; then
        echo "ok   - ${description}"
    else
        printf 'FAIL - %s: expected [%s], got [%s]\n' "${description}" "${expected}" "${actual}" >&2
        fails=$((fails + 1))
    fi
}

# --- extract_jenkins_version_from_headers ---

actual=$(printf 'HTTP/1.1 200 OK\r\nX-Jenkins: 2.504.1\r\nContent-Type: application/json\r\n\r\n' | extract_jenkins_version_from_headers)
expect "headers: standard X-Jenkins with CRLF" "2.504.1" "${actual}"

actual=$(printf 'HTTP/2 200\nx-jenkins: 2.479.3  \ncontent-type: text/html\n' | extract_jenkins_version_from_headers)
expect "headers: lowercase x-jenkins with trailing spaces" "2.479.3" "${actual}"

actual=$(printf 'HTTP/1.1 200 OK\r\nX-JENKINS:   2.516.2-rc1\r\n' | extract_jenkins_version_from_headers)
expect "headers: uppercase X-JENKINS with leading spaces" "2.516.2-rc1" "${actual}"

actual=$(printf 'HTTP/1.1 403 Forbidden\r\nContent-Type: text/html\r\nX-Jenkins-Session: deadbeef\r\n\r\n' | extract_jenkins_version_from_headers)
expect "headers: missing X-Jenkins does not fail under pipefail" "" "${actual}"

actual=$(printf 'HTTP/1.1 200 OK\r\nX-Jenkins:   \r\n' | extract_jenkins_version_from_headers)
expect "headers: empty X-Jenkins value returns empty" "" "${actual}"

actual=$(printf 'HTTP/1.1 302 Found\r\nLocation: /login\r\n\r\nHTTP/1.1 200 OK\r\nX-Jenkins: 2.504.2\r\n' | extract_jenkins_version_from_headers)
expect "headers: redirect chain picks header from final response" "2.504.2" "${actual}"

# --- extract_jenkins_version_from_war_output ---

actual=$(printf '2.504.1\r\n' | extract_jenkins_version_from_war_output)
expect "war output: plain version with CRLF" "2.504.1" "${actual}"

actual=$(printf 'Running from: /usr/share/jenkins/jenkins.war\n2.504.3\n' | extract_jenkins_version_from_war_output)
expect "war output: skips non-version lines" "2.504.3" "${actual}"

actual=$(printf 'error: unable to read war\n' | extract_jenkins_version_from_war_output)
expect "war output: non-version text returns empty" "" "${actual}"

# --- extract_jenkins_version_from_config_xml ---

actual=$(cat <<'XML' | extract_jenkins_version_from_config_xml
<?xml version='1.1' encoding='UTF-8'?>
<hudson>
  <version>2.504.4</version>
  <plugins>
    <version>1.0.0</version>
  </plugins>
</hudson>
XML
)
expect "config.xml: extracts top-level Jenkins version" "2.504.4" "${actual}"

actual=$(printf '<hudson><numExecutors>2</numExecutors></hudson>\n' | extract_jenkins_version_from_config_xml)
expect "config.xml: missing version tag returns empty" "" "${actual}"

# --- detect_jenkins_version fallback chain ---

probe_case=""
curl() {
    local url=""
    local arg
    for arg in "$@"; do
        case "${arg}" in
            http://*|https://*) url="${arg}" ;;
            *) ;;
        esac
    done
    case "${probe_case}:${url}" in
        api_json:*/api/json)
            printf 'HTTP/1.1 200 OK\r\nX-Jenkins: 2.504.1\r\n\r\n'
            ;;
        head_root:*/api/json)
            printf 'HTTP/1.1 403 Forbidden\r\nContent-Type: text/html\r\n\r\n'
            ;;
        head_root:*/)
            printf 'HTTP/1.1 200 OK\r\nx-jenkins: 2.504.2\r\n\r\n'
            ;;
        war_fallback:*|config_fallback:*|all_fail:*)
            printf 'HTTP/1.1 403 Forbidden\r\nContent-Type: text/html\r\n\r\n'
            ;;
        *)
            return 1
            ;;
    esac
}

docker() {
    case "${probe_case}:$*" in
        war_fallback:*jenkins.war\ --version*)
            printf '2.504.3\r\n'
            ;;
        config_fallback:*jenkins.war\ --version*)
            return 1
            ;;
        config_fallback:*config.xml*)
            printf '<hudson>\n  <version>2.504.4</version>\n</hudson>\n'
            ;;
        *)
            return 1
            ;;
    esac
}

probe_case="api_json"
actual=$(detect_jenkins_version "http://localhost:8888" "test-container")
expect "detect_jenkins_version: uses /api/json header first" "2.504.1" "${actual}"

probe_case="head_root"
actual=$(detect_jenkins_version "http://localhost:8888" "test-container")
expect "detect_jenkins_version: falls back to HEAD / header" "2.504.2" "${actual}"

probe_case="war_fallback"
actual=$(detect_jenkins_version "http://localhost:8888" "test-container")
expect "detect_jenkins_version: falls back to jenkins.war --version" "2.504.3" "${actual}"

probe_case="config_fallback"
actual=$(detect_jenkins_version "http://localhost:8888" "test-container")
expect "detect_jenkins_version: falls back to config.xml" "2.504.4" "${actual}"

probe_case="all_fail"
warn_stderr="${tmp}/warn.stderr"
actual=$(detect_jenkins_version "http://localhost:8888" "test-container" 2>"${warn_stderr}")
expect "detect_jenkins_version: defaults to unknown without stderr contamination" "unknown" "${actual}"
if grep -q "defaulting to 'unknown'" "${warn_stderr}"; then
    echo "ok   - detect_jenkins_version: emits warning on stderr when defaulting"
else
    echo "FAIL - detect_jenkins_version: expected warning on stderr" >&2
    fails=$((fails + 1))
fi

# --- count_matches ---

sample_gdsl="${tmp}/sample.groovy"
cat <<'GDSL' >"${sample_gdsl}"
// Sample GDSL
method(name: 'sh', type: 'Object')
method(name: 'echo', type: 'void')
method(name: 'stage', type: 'Object')
GDSL

actual=$(count_matches "method(name:" "${sample_gdsl}")
expect "count_matches: counts multiple matches" "3" "${actual}"

actual=$(count_matches "property(name:" "${sample_gdsl}")
expect "count_matches: zero matches returns single 0 (never 0\\n0)" "0" "${actual}"
if [[ "${actual}" -eq 0 && "${actual}" -lt 5 ]]; then
    echo "ok   - count_matches: zero result is valid integer for arithmetic comparisons"
else
    printf 'FAIL - count_matches: zero result failed integer comparison: [%s]\n' "${actual}" >&2
    fails=$((fails + 1))
fi

empty_file="${tmp}/empty.groovy"
: >"${empty_file}"
actual=$(count_matches "method(name:" "${empty_file}")
expect "count_matches: empty file returns 0" "0" "${actual}"

actual=$(count_matches "method(name:" "${tmp}/does-not-exist.groovy")
expect "count_matches: missing file returns 0 without aborting" "0" "${actual}"

# --- relative output_dir & gradlew -p from repo root, subdir, and outside repo ---

fake_repo="${tmp}/fake-repo"
fake_bin="${tmp}/fake-bin"
outside_dir="${tmp}/outside"
mkdir -p "${fake_repo}/tools/jenkins-extractor" "${fake_bin}" "${outside_dir}"
cp "${script}" "${fake_repo}/tools/jenkins-extractor/extract.sh"
printf 'workflow-cps:1.0\n' >"${fake_repo}/tools/jenkins-extractor/plugins.txt"

cat >"${fake_repo}/gradlew" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >"${FAKE_GRADLE_LOG:?}"
STUB
chmod +x "${fake_repo}/gradlew"

cat >"${fake_bin}/docker" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
cat >"${fake_bin}/curl" <<'STUB'
#!/usr/bin/env bash
url=""
for arg in "$@"; do
    case "${arg}" in
        http://*|https://*) url="${arg}" ;;
    esac
done
case "${url}" in
    */api/json)
        printf 'HTTP/1.1 200 OK\r\nX-Jenkins: 2.504.1\r\n\r\n'
        ;;
    */pipeline-syntax/gdsl)
        printf '// GDSL\nmethod(name: "sh", type: "Object")\n'
        ;;
    */pipeline-syntax/globals)
        printf '<html><body>globals</body></html>\n'
        ;;
esac
STUB
chmod +x "${fake_bin}/docker" "${fake_bin}/curl"

fake_repo_real=$(cd "${fake_repo}" && pwd)
for label_dir in \
    "repo-root:${fake_repo_real}" \
    "extractor-dir:${fake_repo_real}/tools/jenkins-extractor" \
    "outside-repo:${outside_dir}"; do
    label="${label_dir%%:*}"
    run_cwd="${label_dir#*:}"
    run_cwd_real=$(cd "${run_cwd}" && pwd)
    gradle_log="${tmp}/gradle-${label}.log"
    (
        cd "${run_cwd_real}"
        PATH="${fake_bin}:${PATH}" FAKE_GRADLE_LOG="${gradle_log}" \
            bash "${fake_repo_real}/tools/jenkins-extractor/extract.sh" "out-${label}" >/dev/null 2>&1
    )
    expected_out="${run_cwd_real}/out-${label}"
    gradle_args=$(cat "${gradle_log}")
    case "${gradle_args}" in
        *"-p ${fake_repo_real} :tools:jenkins-extractor:convertGdsl"*) r="ok" ;;
        *) r="missing -p: ${gradle_args}" ;;
    esac
    expect "extract.sh (${label}): passes -p repo_root to gradlew" "ok" "${r}"
    case "${gradle_args}" in
        *"-PgdslFile=${expected_out}/gdsl-output.groovy"*"-PoutputDir=${expected_out}/json"*) r="ok" ;;
        *) r="wrong paths: ${gradle_args}" ;;
    esac
    expect "extract.sh (${label}): resolves relative output_dir to absolute path" "ok" "${r}"
    if [[ -f "${expected_out}/gdsl-output.groovy" && -f "${expected_out}/extraction-info.json" ]]; then
        r="ok"
    else
        r="missing output files"
    fi
    expect "extract.sh (${label}): writes outputs in caller relative directory" "ok" "${r}"
done

# Ensure CDPATH=. does not duplicate the resolved output_dir path.
outside_real=$(cd "${outside_dir}" && pwd)
cdpath_log="${tmp}/gradle-cdpath.log"
(
    cd "${outside_real}"
    CDPATH='.' PATH="${fake_bin}:${PATH}" FAKE_GRADLE_LOG="${cdpath_log}" \
        bash "${fake_repo_real}/tools/jenkins-extractor/extract.sh" "out-cdpath" >/dev/null 2>&1
)
expected_cdpath_out="${outside_real}/out-cdpath"
cdpath_args=$(cat "${cdpath_log}")
case "${cdpath_args}" in
    *"-PgdslFile=${expected_cdpath_out}/gdsl-output.groovy -PoutputDir=${expected_cdpath_out}/json"*) r="ok" ;;
    *) r="unexpected args under CDPATH=.: ${cdpath_args}" ;;
esac
expect "extract.sh (CDPATH=.): resolves output_dir cleanly without duplicated path" "ok" "${r}"

if [[ "${fails}" -gt 0 ]]; then
    echo "${fails} assertion(s) failed" >&2
    exit 1
fi
echo "all assertions passed"
