// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
// @ts-check

/**
 * Runs a command with a wall-clock limit per attempt. When the limit trips it
 * prints a GitHub Actions warning and a process listing (never the
 * environment), kills the whole process tree and starts the next attempt. A
 * command that exits by itself is never retried, whatever its exit code.
 *
 * Usage:
 *   node tools/run-bounded.js --timeout-seconds <n> --attempts <m> -- <command> [args...]
 */

const os = require("node:os");
const { spawn, spawnSync } = require("node:child_process");

const TIMEOUT_EXIT_CODE = 124;
const USAGE_EXIT_CODE = 2;
const LISTING_TIMEOUT_MS = 30_000;
const TASKKILL_TIMEOUT_MS = 10_000;
const MAX_TIMEOUT_SECONDS = 86_400;
const MAX_ATTEMPTS = 10;
const KILL_WAIT_MS = 10_000;

const USAGE =
  "Usage: node tools/run-bounded.js --timeout-seconds <n> --attempts <m> -- <command> [args...]\n";

/**
 * @typedef {{ pid: number, ppid: number, elapsed: string, command: string }} ProcessRow
 * @typedef {{ timeoutSeconds: number, attempts: number, command: string, args: string[] }} BoundedOptions
 * @typedef {BoundedOptions & { write?: (text: string) => void }} RunOptions
 */

/**
 * @param {string[]} argv arguments after the script name
 * @returns {BoundedOptions}
 */
function parseArguments(argv) {
  const separator = argv.indexOf("--");
  if (separator < 0) {
    throw new Error("missing -- before the command");
  }
  const own = argv.slice(0, separator);
  const rest = argv.slice(separator + 1);
  if (rest.length === 0) {
    throw new Error("missing command after --");
  }
  /** @type {Record<string, number>} */
  const values = {};
  for (let index = 0; index < own.length; index += 2) {
    const name = own[index];
    const value = own[index + 1];
    if (name !== "--timeout-seconds" && name !== "--attempts") {
      throw new Error(`unknown argument ${name}`);
    }
    if (value === undefined || !/^[1-9][0-9]*$/.test(value)) {
      throw new Error(`${name} needs a positive integer`);
    }
    if (name in values) {
      throw new Error(`${name} given twice`);
    }
    values[name] = Number(value);
  }
  if (!values["--timeout-seconds"] || !values["--attempts"]) {
    throw new Error("--timeout-seconds and --attempts are required");
  }
  if (values["--timeout-seconds"] > MAX_TIMEOUT_SECONDS) {
    throw new Error(`--timeout-seconds must be at most ${MAX_TIMEOUT_SECONDS}`);
  }
  if (values["--attempts"] > MAX_ATTEMPTS) {
    throw new Error(`--attempts must be at most ${MAX_ATTEMPTS}`);
  }
  return {
    timeoutSeconds: values["--timeout-seconds"],
    attempts: values["--attempts"],
    command: rest[0],
    args: rest.slice(1),
  };
}

/**
 * Parses `ps -axo pid=,ppid=,etime=,command=` output.
 * @param {string} text
 * @returns {ProcessRow[]}
 */
function parsePosixProcessTable(text) {
  /** @type {ProcessRow[]} */
  const rows = [];
  for (const line of text.split(/\r?\n/)) {
    const match = /^\s*(\d+)\s+(\d+)\s+(\S+)\s*(.*)$/.exec(line);
    if (match) {
      rows.push({
        pid: Number(match[1]),
        ppid: Number(match[2]),
        elapsed: match[3],
        command: match[4],
      });
    }
  }
  return rows;
}

/**
 * Parses the JSON that the Windows PowerShell listing prints.
 * @param {string} text
 * @returns {ProcessRow[]}
 */
function parseWindowsProcessTable(text) {
  const parsed = JSON.parse(text.trim() || "[]");
  const items = Array.isArray(parsed) ? parsed : [parsed];
  return items.map((item) => ({
    pid: Number(item.ProcessId),
    ppid: Number(item.ParentProcessId),
    elapsed: item.Start ? `since ${item.Start}` : "?",
    command: item.CommandLine || "",
  }));
}

/**
 * Descendants of `rootPid` (excluding it) in depth-first order.
 * @param {ProcessRow[]} rows
 * @param {number} rootPid
 * @returns {Array<ProcessRow & { depth: number }>}
 */
function descendantsOf(rows, rootPid) {
  /** @type {Map<number, ProcessRow[]>} */
  const children = new Map();
  for (const row of rows) {
    const siblings = children.get(row.ppid) ?? [];
    siblings.push(row);
    children.set(row.ppid, siblings);
  }
  /** @type {Array<ProcessRow & { depth: number }>} */
  const result = [];
  const seen = new Set([rootPid]);
  /**
   * @param {number} pid
   * @param {number} depth
   */
  const visit = (pid, depth) => {
    for (const child of children.get(pid) ?? []) {
      if (seen.has(child.pid)) continue;
      seen.add(child.pid);
      result.push({ ...child, depth });
      visit(child.pid, depth + 1);
    }
  };
  visit(rootPid, 0);
  return result;
}

/**
 * @param {Array<ProcessRow & { depth: number }>} tree
 * @returns {string}
 */
function formatTree(tree) {
  if (tree.length === 0) return "  (no descendants)";
  return tree
    .map(
      (row) =>
        `${"  ".repeat(row.depth + 1)}pid=${row.pid} ppid=${row.ppid} elapsed=${row.elapsed} ${row.command}`,
    )
    .join("\n");
}

/**
 * @param {ProcessRow[]} rows
 * @returns {string}
 */
function formatTable(rows) {
  return rows
    .map(
      (row) =>
        `  pid=${row.pid} ppid=${row.ppid} elapsed=${row.elapsed} ${row.command}`,
    )
    .join("\n");
}

const WINDOWS_LISTING =
  "Get-CimInstance Win32_Process | Select-Object ProcessId,ParentProcessId," +
  "@{n='Start';e={if ($_.CreationDate) { $_.CreationDate.ToString('o') }}},CommandLine | " +
  "ConvertTo-Json -Compress";

/**
 * Builds the `spawnSync` invocation used to collect the process table.
 * Passing `-InputFormat None` and ignoring stdin prevents Windows PowerShell
 * from stalling on piped stdin setup under load.
 * @param {NodeJS.Platform} [platform]
 * @returns {{
 *   command: string,
 *   args: string[],
 *   options: import("node:child_process").SpawnSyncOptionsWithStringEncoding,
 * }}
 */
function processListingCommand(platform = process.platform) {
  /** @type {import("node:child_process").SpawnSyncOptionsWithStringEncoding} */
  const options = {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
    timeout: LISTING_TIMEOUT_MS,
    maxBuffer: 64 << 20,
  };
  if (platform === "win32") {
    return {
      command: "powershell.exe",
      args: [
        "-NoProfile",
        "-NonInteractive",
        "-InputFormat",
        "None",
        "-Command",
        WINDOWS_LISTING,
      ],
      options,
    };
  }
  return {
    command: "ps",
    args: ["-axo", "pid=,ppid=,etime=,command="],
    options,
  };
}

/**
 * @returns {ProcessRow[]}
 * @throws {Error} when the listing cannot be collected
 */
function collectProcessTable() {
  const windows = process.platform === "win32";
  const { command, args, options } = processListingCommand(process.platform);
  const result = spawnSync(command, args, options);
  if (result.error) throw result.error;
  if (result.status !== 0) {
    throw new Error(`listing exited with status ${result.status}`);
  }
  return windows
    ? parseWindowsProcessTable(result.stdout)
    : parsePosixProcessTable(result.stdout);
}

/**
 * @param {number} rootPid
 * @param {(text: string) => void} write
 * @returns {number[]} descendant pids seen (empty when the listing failed)
 */
function printListing(rootPid, write) {
  try {
    const rows = collectProcessTable();
    const tree = descendantsOf(rows, rootPid);
    write(
      `::group::Process tree under pid ${rootPid}\n${formatTree(tree)}\n::endgroup::\n`,
    );
    write(`::group::Full process table\n${formatTable(rows)}\n::endgroup::\n`);
    return tree.map((row) => row.pid);
  } catch (error) {
    write(
      `Could not collect the process listing: ${error instanceof Error ? error.message : String(error)}\n`,
    );
    return [];
  }
}

/**
 * @param {number} pid
 * @param {number[]} descendants
 */
function killTree(pid, descendants) {
  if (process.platform === "win32") {
    spawnSync("taskkill", ["/T", "/F", "/PID", String(pid)], {
      stdio: "ignore",
      timeout: TASKKILL_TIMEOUT_MS,
    });
    return;
  }
  try {
    process.kill(-pid, "SIGKILL");
  } catch {
    // The group may already be gone.
  }
  for (const descendant of descendants) {
    try {
      process.kill(descendant, "SIGKILL");
    } catch {
      // Already exited.
    }
  }
}

/**
 * @param {string} value
 * @returns {string}
 */
function quoteForWindowsShell(value) {
  if (value !== "" && !/[\s"&|<>^()%!]/.test(value)) return value;
  return `"${value.replace(/(\\*)"/g, '$1$1\\"').replace(/(\\+)$/, "$1$1")}"`;
}

/**
 * Runs one attempt.
 * @param {BoundedOptions} options
 * @param {number} attempt
 * @param {(text: string) => void} write
 * @returns {Promise<{ timedOut: boolean, code: number }>}
 */
function runAttempt(options, attempt, write) {
  return new Promise((resolve) => {
    const windows = process.platform === "win32";
    const child = windows
      ? spawn(
          [options.command, ...options.args]
            .map(quoteForWindowsShell)
            .join(" "),
          { stdio: "inherit", shell: true },
        )
      : spawn(options.command, options.args, {
          stdio: "inherit",
          detached: true,
        });
    let settled = false;
    /** @type {Array<["SIGINT" | "SIGTERM", () => void]>} */
    const handlers = [];
    let timedOut = false;
    /** @type {ReturnType<typeof setTimeout> | undefined} */
    let killWait;
    /** @param {{ timedOut: boolean, code: number }} outcome */
    const settle = (outcome) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      clearTimeout(killWait);
      for (const [name, handler] of handlers) process.off(name, handler);
      resolve(outcome);
    };
    const timer = setTimeout(() => {
      if (child.exitCode !== null || child.signalCode !== null) return;
      timedOut = true;
      write(
        `::warning::Attempt ${attempt} of ${options.attempts} timed out after ${options.timeoutSeconds} seconds: ${[options.command, ...options.args].join(" ")}\n`,
      );
      const pid = child.pid;
      if (pid !== undefined) {
        killTree(pid, printListing(pid, write));
      }
      killWait = setTimeout(() => {
        // The kill did not take: stop waiting for this child so the helper can still exit.
        child.unref();
        settle({ timedOut: true, code: TIMEOUT_EXIT_CODE });
      }, KILL_WAIT_MS);
    }, options.timeoutSeconds * 1000);
    for (const name of /** @type {const} */ (["SIGINT", "SIGTERM"])) {
      const handler = () => {
        if (child.pid !== undefined) killTree(child.pid, []);
        process.exit(128 + (os.constants.signals[name] ?? 1));
      };
      handlers.push([name, handler]);
      process.on(name, handler);
    }
    child.once("error", (error) => {
      write(`Could not start ${options.command}: ${error.message}\n`);
      settle({ timedOut: false, code: 127 });
    });
    child.once("exit", (code, signal) => {
      if (settled) return;
      if (timedOut) {
        settle({ timedOut: true, code: TIMEOUT_EXIT_CODE });
        return;
      }
      const signalNumber = signal ? os.constants.signals[signal] : undefined;
      settle({
        timedOut: false,
        code: code ?? 128 + (signalNumber ?? 1),
      });
    });
  });
}

/**
 * @param {RunOptions} options
 * @returns {Promise<number>} the process exit code
 */
async function runBounded(options) {
  const write = options.write ?? ((text) => process.stdout.write(text));
  for (let attempt = 1; attempt <= options.attempts; attempt += 1) {
    const outcome = await runAttempt(options, attempt, write);
    if (!outcome.timedOut) return outcome.code;
  }
  write(
    `::error::All ${options.attempts} attempts timed out after ${options.timeoutSeconds} seconds each\n`,
  );
  return TIMEOUT_EXIT_CODE;
}

if (require.main === module) {
  /** @type {BoundedOptions} */
  let parsed;
  try {
    parsed = parseArguments(process.argv.slice(2));
  } catch (error) {
    process.stderr.write(
      `${error instanceof Error ? error.message : String(error)}\n${USAGE}`,
    );
    process.exit(USAGE_EXIT_CODE);
  }
  // Set the exit code and let the loop drain: process.exit() can drop a queued
  // listing when stdout is a pipe.
  runBounded(parsed).then((code) => {
    process.exitCode = code;
  });
}

module.exports = {
  parseArguments,
  parsePosixProcessTable,
  parseWindowsProcessTable,
  processListingCommand,
  descendantsOf,
  formatTree,
  runBounded,
};
