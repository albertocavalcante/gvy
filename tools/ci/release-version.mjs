// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

// Match the SemVer subset supported by release tags and VSCE, without dependencies.
export function isReleaseVersion(version) {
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

export function releaseVersionFromTag(tag) {
  const prefix = ['vscode-groovy-v', 'v'].find(candidate => typeof tag === 'string' && tag.startsWith(candidate));
  const version = prefix ? tag.slice(prefix.length) : '';
  if (!isReleaseVersion(version)) {
    throw new Error('Invalid release tag. Expected vX.Y.Z or vscode-groovy-vX.Y.Z with an optional SemVer prerelease');
  }
  return version;
}

// Supported publication is default-off until the real-workspace release gate is met.
export function releaseSettings(input, supportedReleases, draft) {
  const tag = /^[0-9]/.test(input) ? `v${input}` : input;
  const version = releaseVersionFromTag(tag);
  if (tag.endsWith('.lock')) throw new Error('Invalid release tag refname');
  const separator = version.indexOf('-');
  const prerelease = separator >= 0;
  if (!prerelease && supportedReleases !== 'true') {
    throw new Error('Supported releases are on hold. Explicitly enable GVY_ENABLE_SUPPORTED_RELEASES after owner approval.');
  }

  const identifier = prerelease ? version.slice(separator + 1).split('.')[0] : '';
  const labels = { alpha: 'Alpha', beta: 'Beta', rc: 'Release candidate' };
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

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    if (process.argv.length === 6 && process.argv[2] === '--settings') {
      if (!['true', 'false'].includes(process.argv[5])) throw new Error('Draft flag must be true or false');
      const settings = releaseSettings(process.argv[3], process.argv[4], process.argv[5] === 'true');
      for (const [key, value] of Object.entries(settings)) console.log(`${key}=${value}`);
    } else if (process.argv.length === 3) {
      releaseVersionFromTag(process.argv[2]);
    } else {
      throw new Error('Usage: release-version.mjs <release-tag> or --settings <release-tag> <supported-releases> <draft>');
    }
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
