// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { spawnSync } from 'node:child_process';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export interface ReleaseSettings {
  tag_name: string;
  version_no_v: string;
  is_prerelease: boolean;
  is_draft: boolean;
  make_latest: boolean;
  release_name: string;
}

// Match the SemVer subset supported by release tags and VSCE, without dependencies.
export function isReleaseVersion(version: unknown): version is string {
  if (typeof version !== 'string' || version.length > 256) return false;
  const separator = version.indexOf('-');
  const core = separator < 0 ? version : version.slice(0, separator);
  const numbers = core.split('.');
  if (numbers.length !== 3 || numbers.some(number =>
    !/^(0|[1-9][0-9]*)$/.test(number) || !Number.isSafeInteger(Number(number)))) return false;
  if (separator < 0) return true;
  return version.slice(separator + 1).split('.').every(identifier =>
    /^[0-9A-Za-z-]+$/.test(identifier) && !/^0[0-9]+$/.test(identifier));
}

export function releaseVersionFromTag(tag: unknown): string {
  const prefix = ['vscode-groovy-v', 'v'].find(candidate => typeof tag === 'string' && tag.startsWith(candidate));
  const version = prefix && typeof tag === 'string' ? tag.slice(prefix.length) : '';
  if (!isReleaseVersion(version)) {
    throw new Error('Invalid release tag. Expected vX.Y.Z or vscode-groovy-vX.Y.Z with an optional SemVer prerelease');
  }
  return version;
}

// Supported publication is default-off until the real-workspace release gate is met.
export function releaseSettings(input: string, supportedReleases: string, draft: boolean): ReleaseSettings {
  const tag = /^[0-9]/.test(input) ? `v${input}` : input;
  const version = releaseVersionFromTag(tag);
  if (tag.endsWith('.lock')) throw new Error('Invalid release tag refname');
  const separator = version.indexOf('-');
  const prerelease = separator >= 0;
  if (!prerelease && supportedReleases !== 'true') {
    throw new Error('Supported releases are on hold. Explicitly enable GVY_ENABLE_SUPPORTED_RELEASES after owner approval.');
  }

  const identifier = prerelease ? version.slice(separator + 1).split('.')[0] : '';
  const labels: Record<string, string> = { alpha: 'Alpha', beta: 'Beta', rc: 'Release candidate' };
  const label = Object.hasOwn(labels, identifier) ? labels[identifier] : 'Prerelease';
  return {
    tag_name: tag,
    version_no_v: version,
    is_prerelease: prerelease,
    is_draft: draft,
    make_latest: !prerelease && !draft,
    release_name: `Groovy DevTools ${tag}${prerelease ? ` — ${label}` : ''}`,
  };
}

// Resolve the actual remote ref, including a peeled annotated tag. A local
// checkout or stale refs/tags entry is insufficient at the publication boundary.
function remoteTagCommit(tag: string, expected: string): string {
  releaseVersionFromTag(tag);
  if (tag.endsWith('.lock')) throw new Error('Invalid release tag refname');
  if (expected && !/^[0-9a-f]{40}$/.test(expected)) throw new Error('Invalid expected source commit');
  const ref = `refs/tags/${tag}`;
  const peeled = `${ref}^{}`;
  const result = spawnSync('git', ['ls-remote', '--exit-code', '--tags', 'origin', ref, peeled], {
    encoding: 'utf8',
    timeout: 30000,
  });
  if (result.status === 2) throw new Error('Release tag is absent from the remote');
  if (result.status !== 0) throw new Error('Cannot resolve remote release tag');

  const refs = new Map<string, string>();
  for (const line of result.stdout.trimEnd().split('\n')) {
    const [sha, name, ...extra] = line.split('\t');
    if (!/^[0-9a-f]{40}$/.test(sha) || ![ref, peeled].includes(name) || extra.length || refs.has(name)) {
      throw new Error('Invalid remote tag response');
    }
    refs.set(name, sha);
  }
  const refCommit = refs.get(ref);
  if (!refCommit) throw new Error('Release tag is absent from the remote');
  const commit = refs.get(peeled) ?? refCommit;
  if (expected && commit !== expected) throw new Error('Release tag does not match the expected source commit');
  return commit;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    if (process.argv.length === 5 && process.argv[2] === '--tag-commit') {
      console.log(`tag_commit=${remoteTagCommit(process.argv[3], process.argv[4])}`);
    } else if (process.argv.length === 6 && process.argv[2] === '--settings') {
      if (!['true', 'false'].includes(process.argv[5])) throw new Error('Draft flag must be true or false');
      const settings = releaseSettings(process.argv[3], process.argv[4], process.argv[5] === 'true');
      for (const [key, value] of Object.entries(settings)) console.log(`${key}=${value}`);
    } else if (process.argv.length === 3) {
      releaseVersionFromTag(process.argv[2]);
    } else {
      throw new Error('Usage: release-version.mts <release-tag> or --settings <release-tag> <supported-releases> <draft> or --tag-commit <release-tag> <expected-commit-or-empty>');
    }
  } catch (error) {
    console.error(error instanceof Error ? error.message : String(error));
    process.exitCode = 1;
  }
}
