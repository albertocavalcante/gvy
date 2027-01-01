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

if [[ "${fails}" -gt 0 ]]; then
    echo "${fails} assertion(s) failed" >&2
    exit 1
fi
echo "all assertions passed"
