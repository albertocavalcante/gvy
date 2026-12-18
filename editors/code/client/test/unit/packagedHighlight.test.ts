// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { strict as assert } from "node:assert";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { PassThrough } from "node:stream";
import {
  BeforeProbe,
  verifyReceipt,
  verifyArchive,
  responseWitness,
  verifyLaunch,
  observeLaunches,
  assess,
  verifyPackage,
} from "../../src/test/highlighting/live";
import {
  mkdtempSync,
  rmSync,
  writeFileSync,
  mkdirSync,
  symlinkSync,
} from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { createHash } from "node:crypto";

describe("Packaged Groovy highlighting", () => {
  it("checks the whole archive before extraction, even with an unchanged JAR", () => {
    const bytes = Buffer.from("original client + jar");
    const hash = createHash("sha256").update(bytes).digest("hex");
    verifyArchive(bytes, hash);
    assert.throws(() => verifyArchive(Buffer.from("stale client + jar"), hash));
    assert.throws(() => verifyArchive(bytes, ""));
  });
  it("requires one matching server response during each provider probe", () => {
    const frame = (msg: unknown) => {
      const text = JSON.stringify(msg);
      return "Content-Length: " + Buffer.byteLength(text) + "\r\n\r\n" + text;
    };
    const answer = { jsonrpc: "2.0", id: 32, result: { data: [1, 2] } };
    const response = frame(answer);
    const notice = frame({
      jsonrpc: "2.0",
      method: "window/logMessage",
      params: {},
    });
    assert.equal(responseWitness(Buffer.from(notice + response), [1, 2]), 32);
    for (const text of [
      "",
      notice,
      response.slice(0, -1),
      response + response,
      frame({ ...answer, id: null }),
      frame({ ...answer, error: {} }),
      frame({ ...answer, method: "fake" }),
    ])
      assert.throws(() => responseWitness(Buffer.from(text), [1, 2]));
    assert.throws(
      () => responseWitness(Buffer.from(response), [2, 1]),
      /0 matching server responses/,
    );
    assert.throws(
      () => responseWitness(Buffer.from(response + response), [1, 2]),
      /2 matching server responses/,
    );
  });
  it("waits for a complete token answer on the client stream without starting it", async () => {
    const stream = new PassThrough();
    const watch = new BeforeProbe();
    watch.listen(stream);
    assert.equal(stream.readableFlowing, null);
    const client = () => {};
    stream.on("data", client);
    await once(stream, "resume");
    assert.equal(stream.listenerCount("data"), 2);
    const write = (value: object) => {
      const text = JSON.stringify({ jsonrpc: "2.0", ...value });
      return "Content-Length: " + Buffer.byteLength(text) + "\r\n\r\n" + text;
    };
    const data = [0, 1, 1, 0, 0];
    stream.write(
      write({ method: "window/logMessage", params: {} }) +
        write({ id: 3, result: { items: [] } }),
    );
    const answer = write({ id: 4, result: { data } });
    stream.write(answer.slice(0, -1));
    let waiting = true;
    const result = watch.wait(1000).then((value) => {
      waiting = false;
      return value;
    });
    await new Promise((resolve) => setTimeout(resolve, 40));
    assert.equal(waiting, true);
    stream.write(answer.slice(-1));
    assert.deepEqual(await result, { id: 4, data });
    assert.deepEqual(stream.listeners("data"), [client]);
    watch.listen(stream);
    await assert.rejects(watch.wait(1), /Timed out/);
    assert.deepEqual(stream.listeners("data"), [client]);
    watch.listen(stream);
    stream.write(answer + answer);
    await assert.rejects(watch.wait(1000), /matching/);
    watch.listen(stream);
    stream.write(answer + write({ id: 5, result: { data: [0, 2, 1, 0, 0] } }));
    await assert.rejects(watch.wait(1000), /Multiple/);
    watch.listen(stream);
    stream.write(Buffer.alloc(1024 * 1024 + 1));
    await assert.rejects(watch.wait(1000), /oversized/);
    assert.deepEqual(stream.listeners("data"), [client]);
    stream.destroy();
    const idle = new PassThrough();
    watch.listen(idle);
    watch.dispose();
    assert.equal(idle.listenerCount("resume"), 0);
    idle.destroy();
  });
  const jar = "/my package/server/gls.jar";
  const ok = {
    args: ["/jdk/bin/java", "-Xmx512m", "-jar", jar],
    pid: 44,
    state: "running" as const,
  };
  it("requires one running JVM with the exact selected package and heap", () => {
    assert.equal(verifyLaunch([ok], jar), 44);
    for (const attempts of [
      [],
      [ok, ok],
      [{ ...ok, state: "failed" as const }, ok],
      [{ ...ok, state: "exited" as const }],
      [{ ...ok, state: "pending" as const }],
      [{ ...ok, pid: 0 }],
    ])
      assert.throws(() => verifyLaunch(attempts, jar));
    for (const args of [
      ["java", "-jar", jar],
      ["java", "-Xmx512m", "-jar", "/other/gls.jar"],
      [...ok.args, "-jar", jar],
      ["java", "-Xmx512m", "-Xmx3g", "-jar", jar],
      ["not-java", ...ok.args.slice(1)],
    ])
      assert.throws(() => verifyLaunch([{ ...ok, args }], jar));
  });
  it("observes failed attempts and successful exits and stops recording after disposal", async () => {
    const monitor = observeLaunches();
    try {
      const bad = spawn(
        join(tmpdir(), "gvy-missing-java-" + process.pid, "java"),
        ["-jar", jar],
      );
      await once(bad, "error");
      const other = spawn(process.execPath, ["--version"]);
      await once(other, "exit");
      const good = spawn(process.execPath, [
        "-e",
        "process.exit(0)",
        "--",
        "-jar",
        jar,
      ]);
      await once(good, "exit");
      assert.deepEqual(
        monitor.attempts.map((v) => v.state),
        ["failed", "exited"],
      );
    } finally {
      monitor.dispose();
    }
    const after = spawn(process.execPath, [
      "-e",
      "process.exit(0)",
      "--",
      "-jar",
      jar,
    ]);
    await once(after, "exit");
    assert.equal(monitor.attempts.length, 2);
  });
  it("rejects stale bundled bytes and a link outside the package", () => {
    const dir = mkdtempSync(join(tmpdir(), "package-check-"));
    try {
      mkdirSync(join(dir, "server"));
      const file = join(dir, "server/gls.jar");
      const hash = createHash("sha256").update("jar").digest("hex");
      writeFileSync(file, "jar");
      assert.equal(verifyPackage(dir, hash), file);
      writeFileSync(file, "different");
      assert.throws(() => verifyPackage(dir, hash));
      rmSync(file);
      writeFileSync(join(dir, "other"), "jar");
      symlinkSync(join(dir, "other"), file);
      assert.throws(() => verifyPackage(dir, hash));
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
  const legend = {
    tokenTypes: ["variable", "parameter"],
    tokenModifiers: ["declaration"],
  };
  const one = [0, 0, 3, 0, 0],
    two = [0, 0, 3, 1, 1];
  it("retains first probe drift separately from two matched settled answers", () => {
    assert.deepEqual(assess("arg", legend, [one, two, two]), {
      first: one,
      settled: two,
      changed: true,
    });
    assert.deepEqual(assess("arg", legend, [two, two, two]), {
      first: two,
      settled: two,
      changed: false,
    });
  });
  it("rejects missing, empty, malformed, unstable or out-of-bounds deliveries", () => {
    for (const samples of [
      [one],
      [[], one, one],
      [one, [], []],
      [one, one, two],
      [[0, 1, 3, 0, 0], one, one],
      [one, [0], [0]],
      [[0, 0, 1, 2, 0], one, one],
    ])
      assert.throws(() => assess("arg", legend, samples));
    assert.throws(() =>
      assess("arg", { ...legend, tokenTypes: ["v", "v"] }, [one, one, one]),
    );
  });
  it("binds the label, version, startup count, ordered fixtures, legend and all probes", () => {
    const fixtures = [{ id: "Edit", sourceSha256: "hash", source: "arg" }];
    const row = {
      id: "Edit",
      sourceSha256: "hash",
      version: 1,
      elapsed: [12, 512, 762],
      responseIds: [1, 2, 3],
      first: one,
      settled: two,
      repeat: two,
      changed: true,
    };
    const receipt = {
      label: "packaged-groovy",
      version: "1.148.0",
      starts: 1,
      legend,
      observations: [row],
    };
    const check = (value: unknown) =>
      verifyReceipt(value, fixtures, receipt.version);
    assert.deepEqual(check(receipt), receipt);
    for (const broken of [
      { label: "" },
      { version: "1.144.0" },
      { starts: 0 },
      { legend: undefined },
      { observations: [] },
      { observations: [row, row] },
    ])
      assert.throws(() => check({ ...receipt, ...broken }));
    for (const change of [
      { id: "Invoice" },
      { sourceSha256: "wrong" },
      { version: 2 },
      { repeat: one },
      { changed: false },
      { elapsed: [12, 12, 14] },
      { responseIds: [1, 1, 2] },
      { responseIds: [] },
      { elapsed: [12, 11, 14] },
    ])
      assert.throws(() =>
        check({ ...receipt, observations: [{ ...row, ...change }] }),
      );
  });
});
