#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

script="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/install-kernel.sh"

assert_missing_variant() {
  local output status=0
  output=$(bash "${script}" "$@" 2>&1) || status=$?
  if [[ ${status} -ne 1 || ${output} != *'Option --variant requires an argument.'* || ${output} == *'unbound variable'* ]]; then
    printf 'Expected missing variant error (status 1); got status %s:\n%s\n' "${status}" "${output}" >&2
    exit 1
  fi
}

assert_missing_variant --variant
assert_missing_variant --variant ''
assert_missing_variant --user --variant
