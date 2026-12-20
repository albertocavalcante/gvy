// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import manifest from '../../../../editors/code/package.json';
import { settingsSchema } from '../../scripts/settings-reference.mjs';

export function GET() {
  return new Response(JSON.stringify(settingsSchema(manifest), null, 2) + '\n', {
    headers: { 'Content-Type': 'application/schema+json' },
  });
}
