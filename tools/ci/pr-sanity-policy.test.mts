// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

const read = (path: string): string => readFileSync(new URL(`../../${path}`, import.meta.url), 'utf8');
const ci = read('.github/workflows/ci.yml');
const standalone = read('.github/workflows/sanity-check.yml');
const maintenance = read('.github/workflows/dependency-maintenance.yml');

function job(source: string, name: string): string {
  const match = source.match(new RegExp(`^  ${name}:\\n([\\s\\S]*?)(?=^  [\\w-]+:|(?![\\s\\S]))`, 'm'));
  assert.ok(match, `missing ${name}`);
  return match[1];
}

test('main-targeted PRs use the unconditional CI prerequisite; stacked PRs retain standalone gates', () => {
  for (const workflow of [standalone, maintenance]) {
    assert.match(workflow, /^  pull_request:\n    branches-ignore: \[main\]$/m);
  }
  const paths = job(ci, 'check-paths');
  assert.match(paths, /timeout-minutes: \$\{\{ github\.event_name == 'pull_request' && 15 \|\| 5 \}\}/);
  assert.match(paths, /if: \$\{\{ !cancelled\(\) && github\.event_name == 'pull_request' \}\}/);
  assert.match(paths, /uses: \.\/\.github\/actions\/pr-sanity/);
  assert.match(paths, /node tools\/ci\/dependency-maintenance\.mts/);
  assert.match(job(ci, 'validate'), /^    if: always\(\)$/m);
  assert.match(job(ci, 'validate'), /needs: \[[^\]]*\bcheck-paths\b/);
  assert.match(job(standalone, 'sanity'), /uses: \.\/\.github\/actions\/pr-sanity/);
  assert.match(maintenance, /^  push:\n    branches: \[main\]$/m);
  assert.match(maintenance, /^  schedule:/m);
  assert.match(maintenance, /^  workflow_dispatch:/m);
});

test('shared read-only sanity runs every original gate even after earlier failures, with exact event base', () => {
  const action = read('.github/actions/pr-sanity/action.yml');
  const runs = [
    'bash tools/ci/check-conflict-markers_test.sh',
    'bash tools/ci/check-conflict-markers.sh "$BASE_SHA"',
    'bash tools/ext-latest_test.sh',
    'node --test tools/logging/fixtures.test.mts tools/logging/server-baseline.test.mts',
    'bash tools/ci/check-large-files_test.sh',
    'bash tools/ci/check-large-files.sh "$BASE_SHA"',
  ];
  for (const run of runs) {
    const step = action.split(/^    - /m).find(block => block.includes(run));
    assert.ok(step, run);
    assert.match(step, /if: \$\{\{ !cancelled\(\) && steps\.verify\.outcome == 'success' \}\}/);
    assert.doesNotMatch(step, /continue-on-error/);
  }
  assert.match(action, /name: Verify exact checkout and base\n      id: verify/);
  assert.match(action, /test "\$\(git rev-parse HEAD\)" = "\$GITHUB_SHA"/);
  assert.match(action, /BASE_SHA: \$\{\{ github\.event\.pull_request\.base\.sha \}\}/);
  assert.match(action, /node-version: 24/);
  assert.doesNotMatch(action, /GH_TOKEN|github\.token|secrets\./);
  assert.doesNotMatch(job(ci, 'check-paths'), /pull-requests: write/);
  assert.doesNotMatch(job(standalone, 'sanity'), /pull-requests: write/);
});

test('large-file comments only consume report data after failed sanity on a separate hosted runner', () => {
  const action = read('.github/actions/pr-sanity/action.yml');
  assert.match(action, /uses: actions\/upload-artifact@[0-9a-f]{40}/);
  assert.match(action, /name: Detect large-file report\n      if: \$\{\{ !cancelled\(\) && steps\.verify\.outcome == 'success' \}\}/);
  assert.match(action, /name: Upload large-file report data\n      if: \$\{\{ !cancelled\(\) && steps\.verify\.outcome == 'success' && steps\.report\.outputs\.present == 'true' \}\}/);
  assert.match(action, /large-file-comment-\$\{\{ github\.run_attempt \}\}/);
  for (const [workflow, prerequisite] of [[ci, 'check-paths'], [standalone, 'sanity']] as const) {
    const comment = job(workflow, 'sanity-comment');
    assert.match(comment, new RegExp(`needs: \\[${prerequisite}\\]`));
    assert.ok(comment.includes(`needs.${prerequisite}.result == 'failure'`));
    assert.ok(comment.includes('github.event.pull_request.head.repo.full_name == github.repository'));
    assert.ok(comment.includes(`needs.${prerequisite}.outputs.large_file_report == 'true'`));
    assert.match(comment, /^    runs-on: ubuntu-24\.04$/m);
    assert.match(comment, /^      pull-requests: write$/m);
    assert.doesNotMatch(comment, /checkout@|uses: \.\//);
    assert.match(comment, /uses: actions\/download-artifact@[0-9a-f]{40}/);
    assert.match(comment, /gh pr comment "\$PR_NUMBER" --repo "\$GITHUB_REPOSITORY" --body-file "\$COMMENT_FILE"/);
    assert.match(comment, /PR_NUMBER: \$\{\{ github\.event\.pull_request\.number \}\}/);
  }
  assert.match(job(ci, 'validate'), /needs: \[[^\]]*\bsanity-comment\b/);
});
