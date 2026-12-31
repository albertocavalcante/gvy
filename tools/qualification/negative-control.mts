// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { createConnection, createServer } from "node:net";
import { createSocket } from "node:dgram";
import { once } from "node:events";
import { isErrnoException, writeJson } from "./io.mts";

const [resultPath] = process.argv.slice(2);
const tcp = await new Promise<string | undefined>((resolve) => {
  const socket = createConnection({ host: "198.51.100.1", port: 9 });
  socket.setTimeout(1500, () => {
    socket.destroy();
    resolve("TIMEOUT");
  });
  socket.once("connect", () => {
    socket.destroy();
    resolve("UNEXPECTED_SUCCESS");
  });
  socket.once("error", (error) =>
    resolve(isErrnoException(error) ? error.code : undefined),
  );
});
const udp = await new Promise<string>((resolve) => {
  const socket = createSocket("udp4");
  const timer = setTimeout(() => {
    socket.close();
    resolve("TIMEOUT");
  }, 1500);
  socket.send(Buffer.from("negative-control"), 9, "198.51.100.1", (error) => {
    clearTimeout(timer);
    socket.close();
    resolve((isErrnoException(error) ? error.code : undefined) ?? "UNEXPECTED_SUCCESS");
  });
});
const server = createServer((socket) => socket.end());
server.listen(0, "::1");
await once(server, "listening");
const address = server.address();
if (!address || typeof address === "string")
  throw new Error("Expected IPv6 loopback server address");
const socket = createConnection({ host: "::1", port: address.port });
await once(socket, "connect");
socket.destroy();
await new Promise<void>((resolve) => server.close(() => resolve()));
await writeJson(resultPath, { tcp, udp, ipv6Loopback: true });
