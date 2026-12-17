// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import {
  existsSync,
  mkdtempSync,
  writeFileSync,
  readFileSync,
  rmSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { strict as assert } from "node:assert";
import {
  usingProfile,
  ShutdownFailure,
  decodeMessages,
  withEditor,
} from "../../src/test/highlighting/pipe";

describe("debug pipe framing", () => {
  it("preserves a profile on unconfirmed shutdown but removes one after an observation error", async () => {
    let owned = "";
    try {
      await assert.rejects(
        usingProfile(async (dir: string) => {
          owned = dir;
          throw new ShutdownFailure("timeout");
        }),
        /profile retained/,
      );
      assert(owned && existsSync(owned));
    } finally {
      if (owned) rmSync(owned, { recursive: true, force: true });
    }
    await assert.rejects(
      usingProfile(async (dir: string) => {
        owned = dir;
        throw Error("no paint");
      }),
      /no paint/,
    );
    assert(owned && !existsSync(owned));
  });
  it("rejects an unavailable executable", async () => {
    await assert.rejects(
      withEditor("/nonexistent/gvy-code", [], async () => undefined),
    );
  });
  it("rejects an early child exit without hanging", async () => {
    await Promise.race([
      assert.rejects(withEditor(process.execPath, [], async () => undefined)),
      new Promise<never>((_, reject) =>
        setTimeout(() => reject(new Error("cleanup hung")), 2000).unref(),
      ),
    ]);
  });
  it("terminates an owned child after its leader exits", async function () {
    if (process.platform !== "darwin" && process.platform !== "linux") {
      await assert.rejects(
        withEditor(process.execPath, [], async () => undefined),
        /process groups unavailable/,
      );
      return;
    }
    this.timeout(9000);
    const dir = mkdtempSync(join(tmpdir(), "gvy-pipe-test-"));
    const script = join(dir, "editor");
    const pidfile = join(dir, "pid");
    writeFileSync(
      script,
      `#!/usr/bin/env node
const code = 'process.on("SIGTERM", () => {}); process.send(process.pid); setTimeout(() => {}, 30000)'
const child = require('node:child_process').spawn(process.execPath,['-e',code],{stdio:['ignore','ignore','ignore','ipc']})
child.once('message', pid => {
  require('node:fs').writeFileSync(process.argv[3],String(pid))
  process.exit(1)
})
`,
      { mode: 0o700 },
    );
    let pid = 0;
    try {
      await assert.rejects(
        withEditor(script, [pidfile], async () => undefined),
      );
      pid = Number(readFileSync(pidfile, "utf8"));
      assert(Number.isSafeInteger(pid) && pid > 1);
      assert.throws(() => process.kill(pid, 0), /ESRCH/);
      pid = 0;
    } finally {
      if (Number.isSafeInteger(pid) && pid > 1) {
        try {
          process.kill(pid, "SIGKILL");
        } catch (error) {
          assert.equal((error as NodeJS.ErrnoException).code, "ESRCH");
        }
      }
      rmSync(dir, { recursive: true, force: true });
    }
  });
  it("decodes split UTF-8 and multiple messages", () => {
    const out: unknown[] = [];
    const decoder = decodeMessages((message) => out.push(message));
    const input = Buffer.from('{"text":"😀"}\0{"id":2}\0');
    decoder.write(input.subarray(0, 11));
    decoder.write(input.subarray(11));
    decoder.end();
    assert.deepEqual(out, [{ text: "😀" }, { id: 2 }]);
  });
  it("rejects malformed, oversized and incomplete messages", () => {
    assert.throws(() => decodeMessages(() => {}).write(Buffer.from("bad\0")));
    assert.throws(() =>
      decodeMessages(() => {}, 4).write(Buffer.from("12345")),
    );
    const d = decodeMessages(() => {});
    d.write(Buffer.from("{"));
    assert.throws(() => d.end());
  });
});
