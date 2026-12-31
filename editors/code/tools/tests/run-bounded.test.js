// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

const assert = require("node:assert/strict");
const { spawn } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { test } = require("node:test");
const {
  descendantsOf,
  formatTree,
  parseArguments,
  parsePosixProcessTable,
  parseWindowsProcessTable,
  processListingCommand,
} = require("../run-bounded");

const CLI = path.join(__dirname, "..", "run-bounded.js");
const MARKER = "run-bounded-fixture-marker";

/**
 * @param {string} dir
 * @returns {string} path of the fixture script
 */
function writeFixtures(dir) {
  const grand = path.join(dir, "grand.js");
  const child = path.join(dir, "child.js");
  fs.writeFileSync(
    grand,
    [
      'const fs = require("node:fs");',
      `fs.appendFileSync(${JSON.stringify(path.join(dir, "grand.pids"))}, process.pid + "\\n");`,
      "setInterval(() => {}, 1000);",
    ].join("\n"),
  );
  fs.writeFileSync(
    child,
    [
      'const fs = require("node:fs");',
      'const { spawn } = require("node:child_process");',
      `const once = process.argv[2] === "once";`,
      `const flag = ${JSON.stringify(path.join(dir, "attempted"))};`,
      "if (once && fs.existsSync(flag)) process.exit(0);",
      "if (once) fs.writeFileSync(flag, 'x');",
      `spawn(process.execPath, [${JSON.stringify(grand)}, ${JSON.stringify(MARKER)}], { stdio: "ignore" });`,
      `fs.appendFileSync(${JSON.stringify(path.join(dir, "child.pids"))}, process.pid + "\\n");`,
      "setInterval(() => {}, 1000);",
    ].join("\n"),
  );
  return child;
}

/**
 * @param {string[]} args
 * @returns {Promise<{ code: number | null, output: string, ms: number }>}
 */
function runCli(args) {
  const started = Date.now();
  return new Promise((resolve) => {
    const child = spawn(process.execPath, [CLI, ...args], {
      stdio: ["ignore", "pipe", "pipe"],
    });
    let output = "";
    child.stdout.on("data", (chunk) => (output += chunk));
    child.stderr.on("data", (chunk) => (output += chunk));
    child.on("close", (code) =>
      resolve({ code, output, ms: Date.now() - started }),
    );
  });
}

/** @param {number} pid */
function alive(pid) {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

/**
 * @param {string} file
 * @returns {number[]}
 */
function readPids(file) {
  if (!fs.existsSync(file)) return [];
  return fs.readFileSync(file, "utf8").split(/\s+/).filter(Boolean).map(Number);
}

/** @param {number[]} pids */
async function waitUntilDead(pids) {
  const deadline = Date.now() + 10_000;
  while (pids.some(alive) && Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  return pids.filter(alive);
}

/** @param {import("node:test").TestContext} t */
function tempDir(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "run-bounded-test-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
}

test("parseArguments accepts the documented form", () => {
  assert.deepEqual(
    parseArguments([
      "--timeout-seconds",
      "5",
      "--attempts",
      "2",
      "--",
      "pnpm",
      "run",
      "x",
    ]),
    { timeoutSeconds: 5, attempts: 2, command: "pnpm", args: ["run", "x"] },
  );
});

test("parseArguments rejects values that overflow timers", () => {
  assert.throws(() =>
    parseArguments([
      "--timeout-seconds",
      "86401",
      "--attempts",
      "2",
      "--",
      "x",
    ]),
  );
  assert.throws(() =>
    parseArguments(["--timeout-seconds", "5", "--attempts", "11", "--", "x"]),
  );
  assert.equal(
    parseArguments([
      "--timeout-seconds",
      "86400",
      "--attempts",
      "10",
      "--",
      "x",
    ]).attempts,
    10,
  );
});

test("parseArguments rejects invalid input", () => {
  for (const argv of [
    [],
    ["--timeout-seconds", "5", "--attempts", "2"],
    ["--timeout-seconds", "5", "--attempts", "2", "--"],
    ["--timeout-seconds", "0", "--attempts", "2", "--", "x"],
    ["--timeout-seconds", "5", "--", "x"],
    ["--timeout-seconds", "5", "--attempts", "two", "--", "x"],
    ["--bogus", "1", "--timeout-seconds", "5", "--attempts", "2", "--", "x"],
  ]) {
    assert.throws(() => parseArguments(argv), Error, JSON.stringify(argv));
  }
});

test("parsePosixProcessTable reads ps output", () => {
  const rows = parsePosixProcessTable(
    "    1     0 01-02:03:04 /sbin/init splash\n  200   1       00:05 node a.js --flag\n\n",
  );
  assert.deepEqual(rows, [
    { pid: 1, ppid: 0, elapsed: "01-02:03:04", command: "/sbin/init splash" },
    { pid: 200, ppid: 1, elapsed: "00:05", command: "node a.js --flag" },
  ]);
});

test("parseWindowsProcessTable reads one object or an array", () => {
  const one = parseWindowsProcessTable(
    '{"ProcessId":4,"ParentProcessId":0,"Start":"2026-01-01T00:00:00.0000000Z","CommandLine":null}',
  );
  assert.equal(one.length, 1);
  assert.equal(one[0].command, "");
  assert.equal(parseWindowsProcessTable("[]").length, 0);
});

test("processListingCommand ignores stdin and allows CIM startup on Windows", () => {
  const win = processListingCommand("win32");
  assert.equal(win.command, "powershell.exe");
  assert.deepEqual(win.args.slice(0, 5), [
    "-NoProfile",
    "-NonInteractive",
    "-InputFormat",
    "None",
    "-Command",
  ]);
  assert.equal(win.args.length, 6);
  assert.match(win.args[5], /Get-CimInstance Win32_Process/);
  assert.deepEqual(win.options.stdio, ["ignore", "pipe", "pipe"]);
  assert.equal(win.options.encoding, "utf8");
  assert.equal(win.options.timeout, 30_000);

  const posix = processListingCommand("linux");
  assert.equal(posix.command, "ps");
  assert.deepEqual(posix.args, ["-axo", "pid=,ppid=,etime=,command="]);
  assert.deepEqual(posix.options.stdio, ["ignore", "pipe", "pipe"]);
  assert.equal(posix.options.encoding, "utf8");
  assert.equal(posix.options.timeout, 30_000);
});

test("descendantsOf and formatTree build an indented tree", () => {
  const rows = [
    { pid: 1, ppid: 0, elapsed: "1", command: "init" },
    { pid: 10, ppid: 1, elapsed: "1", command: "root" },
    { pid: 11, ppid: 10, elapsed: "1", command: "child" },
    { pid: 12, ppid: 11, elapsed: "1", command: "grandchild" },
    { pid: 13, ppid: 1, elapsed: "1", command: "unrelated" },
  ];
  const tree = descendantsOf(rows, 10);
  assert.deepEqual(
    tree.map((row) => [row.pid, row.depth]),
    [
      [11, 0],
      [12, 1],
    ],
  );
  const lines = formatTree(tree).split("\n");
  assert.match(lines[0], /^ {2}pid=11 /);
  assert.match(lines[1], /^ {4}pid=12 /);
  assert.equal(formatTree([]), "  (no descendants)");
});

test("a fast successful command exits 0", async (t) => {
  const dir = tempDir(t);
  const script = path.join(dir, "ok.js");
  fs.writeFileSync(script, "process.exit(0);");
  const result = await runCli([
    "--timeout-seconds",
    "20",
    "--attempts",
    "2",
    "--",
    process.execPath,
    script,
  ]);
  assert.equal(result.code, 0);
  assert.doesNotMatch(result.output, /::warning::/);
});

test("a failing command is not retried", async (t) => {
  const dir = tempDir(t);
  const counter = path.join(dir, "runs");
  const script = path.join(dir, "fail.js");
  fs.writeFileSync(
    script,
    `require("node:fs").appendFileSync(${JSON.stringify(counter)}, "x");\nprocess.exit(3);`,
  );
  const result = await runCli([
    "--timeout-seconds",
    "20",
    "--attempts",
    "3",
    "--",
    process.execPath,
    script,
  ]);
  assert.equal(result.code, 3);
  assert.equal(fs.readFileSync(counter, "utf8"), "x");
  assert.doesNotMatch(result.output, /::warning::/);
});

test("a stalled command is listed, killed and retried, then exits 124", async (t) => {
  const dir = tempDir(t);
  const child = writeFixtures(dir);
  const result = await runCli([
    "--timeout-seconds",
    "5",
    "--attempts",
    "2",
    "--",
    process.execPath,
    child,
    "stall",
    MARKER,
  ]);
  assert.equal(result.code, 124, result.output);
  assert.ok(result.ms < 120_000, `took ${result.ms} ms`);
  assert.match(
    result.output,
    /::warning::Attempt 1 of 2 timed out after 5 seconds/,
  );
  assert.match(
    result.output,
    /::warning::Attempt 2 of 2 timed out after 5 seconds/,
  );
  assert.match(result.output, /::group::/);
  assert.match(result.output, /::endgroup::/);
  assert.match(
    result.output,
    new RegExp(`pid=\\d+ .*child\\.js stall ${MARKER}`),
  );
  const childPids = readPids(path.join(dir, "child.pids"));
  const grandPids = readPids(path.join(dir, "grand.pids"));
  assert.ok(childPids.length >= 1, "the child never started");
  assert.deepEqual(await waitUntilDead([...childPids, ...grandPids]), []);
});

test("a first attempt that stalls is retried and can succeed", async (t) => {
  const dir = tempDir(t);
  const child = writeFixtures(dir);
  const result = await runCli([
    "--timeout-seconds",
    "5",
    "--attempts",
    "2",
    "--",
    process.execPath,
    child,
    "once",
    MARKER,
  ]);
  assert.equal(result.code, 0, result.output);
  assert.match(result.output, /::warning::Attempt 1 of 2/, result.output);
  assert.doesNotMatch(
    result.output,
    /::warning::Attempt 2 of 2/,
    result.output,
  );
  const pids = [
    ...readPids(path.join(dir, "child.pids")),
    ...readPids(path.join(dir, "grand.pids")),
  ];
  assert.deepEqual(await waitUntilDead(pids), []);
});

test("invalid arguments print usage and exit 2", async () => {
  const result = await runCli(["--attempts", "2"]);
  assert.equal(result.code, 2);
  assert.match(result.output, /Usage:/);
});
