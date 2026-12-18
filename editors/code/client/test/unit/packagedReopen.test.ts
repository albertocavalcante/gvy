// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { strict as assert } from "node:assert";
import { createHash } from "node:crypto";
import { routeFor } from "../../src/test/highlighting/activation";
import { verifyReceipt } from "../../src/test/highlighting/live";

describe("Packaged reopen controls", () => {
  const version = "1.148.0";
  const fixture = (source: string) => ({
    id: "Edit",
    source,
    sourceSha256: createHash("sha256").update(source).digest("hex"),
  });
  const edit = fixture("arg\narg\narg\narg\narg");
  const original = [1, 0, 3, 0, 0, 2, 0, 3, 0, 0];
  // Only the first delta changes. The other token must move with it.
  const shifted = [2, ...original.slice(1)];
  const row = (text: string, start: number, data: number[]) => ({
    id: "Edit",
    sourceSha256: fixture(text).sourceSha256,
    version: 1,
    elapsed: [start, start + 500, start + 750],
    beforeProbe: { id: start - 1, data, elapsed: start - 1 },
    responseIds: [start, start + 1, start + 2],
    first: data,
    settled: data,
    repeat: data,
    changed: false,
  });
  const second = {
    ...row("\n" + edit.source, 2000, shifted),
    generation: 2,
    closedAt: 800,
    openedAt: 850,
  };
  const third = {
    ...row(edit.source, 4000, original),
    generation: 3,
    closedAt: 2800,
    openedAt: 2950,
  };
  const receipt = {
    label: "packaged-groovy",
    version,
    starts: 1,
    legend: { tokenTypes: ["variable"], tokenModifiers: [] },
    observations: [row(edit.source, 10, original)],
    reopened: [second, third],
  };
  it("recognizes the editor-driven route without changing the default", () => {
    assert.equal(routeFor("reopen"), "reopen");
    assert.equal(routeFor(undefined), "groovy");
  });
  it("requires evidence before the first probe on each visit only for reopen", () => {
    const { reopened, ...ordinary } = receipt;
    assert.throws(() => verifyReceipt(ordinary, [edit], version));
    const missing = { ...receipt.observations[0], beforeProbe: undefined };
    assert.throws(() =>
      verifyReceipt(
        { ...ordinary, observations: [missing], reopened },
        [edit],
        version,
        true,
      ),
    );
  });
  it("refuses extra generations on ordinary activation routes", () => {
    assert.throws(() => verifyReceipt(receipt, [edit], version));
  });
  const check = (value: unknown) => verifyReceipt(value, [edit], version, true);
  it("accepts version resets and checks both complete shifted and restored streams", () => {
    assert.deepEqual(check(receipt), receipt);
    const nextVersion = {
      ...receipt,
      reopened: [{ ...second, version: 4 }, third],
    };
    assert.deepEqual(check(nextVersion), nextVersion);
    for (const reopened of [
      undefined,
      [],
      [second],
      [third, second],
      [second, third, third],
    ])
      assert.throws(() => check({ ...receipt, reopened }));
  });
  it("rejects reused replies, missing closes, incorrect events and changed sources", () => {
    for (const change of [
      { beforeProbe: undefined },
      { beforeProbe: { ...second.beforeProbe, id: 10 } },
      { beforeProbe: { ...second.beforeProbe, id: 2000 } },
      { beforeProbe: { ...second.beforeProbe, data: original } },
      { beforeProbe: { ...second.beforeProbe, elapsed: 850 } },
      { beforeProbe: { ...second.beforeProbe, elapsed: 2000 } },
      { responseIds: [10, 100, 101] },
      { closedAt: undefined },
      { closedAt: 760 },
      { openedAt: 799 },
      { openedAt: 2000 },
      { openedAt: "wrong" },
      { generation: 3 },
      { sourceSha256: edit.sourceSha256 },
      { id: "Other" },
      { version: 0 },
      { version: 1.2 },
    ])
      assert.throws(() =>
        check({ ...receipt, reopened: [{ ...second, ...change }, third] }),
      );
    for (const change of [
      { closedAt: 2749 },
      { generation: 2 },
      { responseIds: second.responseIds },
    ])
      assert.throws(() =>
        check({ ...receipt, reopened: [second, { ...third, ...change }] }),
      );
  });
  it("rejects stale but decodable positions, partial shifts and first-only drift", () => {
    const partial = [...shifted];
    partial[5] = 1;
    const different = [...shifted];
    different[7] = 2;
    for (const data of [original, partial, different]) {
      assert.throws(() =>
        check({
          ...receipt,
          reopened: [
            { ...second, first: data, settled: data, repeat: data },
            third,
          ],
        }),
      );
    }
    assert.throws(() =>
      check({
        ...receipt,
        reopened: [second, { ...third, first: shifted, changed: true }],
      }),
    );
  });
});
