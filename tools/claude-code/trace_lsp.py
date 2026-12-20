#!/usr/bin/env python3
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Relay LSP stdio verbatim, recording public-fixture messages and monotonic times."""

import json
import os
import signal
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import IO, TextIO


def relay(
    source: IO[bytes],
    target: IO[bytes],
    direction: str,
    trace: TextIO,
    lock: threading.Lock,
    started: float,
) -> None:
    while True:
        headers = bytearray()
        length = None
        while line := source.readline():
            headers.extend(line)
            if line.lower().startswith(b"content-length:"):
                length = int(line.split(b":", 1)[1])
            if line in (b"\r\n", b"\n"):
                break
        if not line:
            if headers:
                raise ValueError("truncated LSP headers")
            return
        if length is None:
            raise ValueError("missing LSP Content-Length")
        body = source.read(length)
        if len(body) != length:
            raise ValueError("truncated LSP body")
        event = {
            "ms": round((time.monotonic() - started) * 1000, 3),
            "direction": direction,
            "message": json.loads(body),
        }
        with lock:
            _ = trace.write(json.dumps(event, ensure_ascii=False) + "\n")
            trace.flush()
        _ = target.write(headers + body)
        target.flush()


def main() -> int:
    trace_path = Path(os.environ["GVY_WIRE_TRACE"])
    trace_path.parent.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    with (
        trace_path.open("w", encoding="utf-8") as trace,
        trace_path.with_suffix(".stderr").open("wb") as stderr,
    ):
        process = subprocess.Popen(
            sys.argv[1:],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=stderr,
        )
        assert process.stdin is not None and process.stdout is not None
        server_in, server_out = process.stdin, process.stdout
        lock = threading.Lock()

        def client_to_server() -> None:
            try:
                relay(sys.stdin.buffer, server_in, "client", trace, lock, started)
            except (BrokenPipeError, OSError, ValueError) as error:
                print(f"trace client relay: {error}", file=sys.stderr)
            finally:
                try:
                    server_in.close()
                except OSError as error:
                    print(f"trace client pipe close: {error}", file=sys.stderr)
                try:
                    _ = process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.terminate()
                    try:
                        _ = process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        process.kill()

        def stop(_signum: int, _frame: object) -> None:
            process.terminate()

        _ = signal.signal(signal.SIGTERM, stop)
        _ = signal.signal(signal.SIGINT, stop)
        sender = threading.Thread(target=client_to_server, daemon=True)
        sender.start()
        try:
            relay(server_out, sys.stdout.buffer, "server", trace, lock, started)
        except (BrokenPipeError, OSError, ValueError) as error:
            print(f"trace server relay: {error}", file=sys.stderr)
        finally:
            if process.poll() is None:
                process.terminate()
            try:
                exit_code = process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                exit_code = process.wait()
        return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
