// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { createServer, type Server } from "node:http";
import { randomBytes } from "node:crypto";
import { once } from "node:events";

export type FixtureOriginName = "allowed" | "second" | "denied";

export interface FixtureRequestEntry {
  origin: FixtureOriginName;
  method: string | undefined;
  path: string;
  authenticated: boolean;
  credentialPresent: boolean;
}

export interface FixtureControlReceipt {
  unauthenticated: 401;
  authenticated: 200;
  redirect: 302;
  deniedRequests: 0;
}

export interface RunningFixtures {
  authorization: string;
  origins: Record<FixtureOriginName, string>;
  requests: FixtureRequestEntry[];
  close: () => Promise<void[]>;
}

/** Persist only the exact locally validated control outcomes, never HTTP response objects. */
export function fixtureControlReceipt(
  unauthenticated: unknown,
  authenticated: unknown,
  redirect: unknown,
  requests: ReadonlyArray<{ origin: string }>,
): FixtureControlReceipt {
  if (
    unauthenticated !== 401 ||
    authenticated !== 200 ||
    redirect !== 302 ||
    requests.some((item) => item.origin === "denied")
  )
    throw new Error("Loopback auth/redirect fixture control failed");
  return {
    unauthenticated: 401,
    authenticated: 200,
    redirect: 302,
    deniedRequests: 0,
  };
}

/** Three origins make allowed/denied redirect destinations independently observable. */
export async function startFixtures(): Promise<RunningFixtures> {
  const authorization = `Basic ${Buffer.from(`fixture:${randomBytes(24).toString("hex")}`).toString("base64")}`;
  const requests: FixtureRequestEntry[] = [];
  const origins = {} as Record<FixtureOriginName, string>;
  const servers: Server[] = [];
  const names: readonly FixtureOriginName[] = ["allowed", "second", "denied"];
  try {
    for (const name of names) {
      const server = createServer(
        { maxHeaderSize: 8192, requestTimeout: 5000, headersTimeout: 5000 },
        (request, response) => {
          if (requests.length >= 10000) {
            response.writeHead(429).end();
            return;
          }
          const path = new URL(request.url ?? "/", "http://fixture").pathname;
          requests.push({
            origin: name,
            method: request.method,
            path: path.slice(0, 256),
            authenticated: request.headers.authorization === authorization,
            credentialPresent: Boolean(request.headers.authorization),
          });
          if (request.method !== "GET") {
            response.writeHead(405).end();
            return;
          }
          if (path === "/redirect/allowed" || path === "/redirect/denied") {
            const target: FixtureOriginName = path.endsWith("/denied")
              ? "denied"
              : "second";
            response
              .writeHead(302, { location: `${origins[target]}/auth` })
              .end();
          } else if (path === "/auth") {
            if (request.headers.authorization !== authorization)
              response
                .writeHead(401, {
                  "www-authenticate": 'Basic realm="qualification"',
                })
                .end();
            else
              response
                .writeHead(200, { "content-type": "application/json" })
                .end('{"fixture":"authenticated"}');
          } else if (path === "/health")
            response.writeHead(200).end("loopback");
          else response.writeHead(404).end();
        },
      );
      servers.push(server);
      server.listen(0, "127.0.0.1");
      await once(server, "listening");
      const address = server.address();
      if (!address || typeof address === "string")
        throw new Error("Expected TCP loopback address for fixture server");
      origins[name] = `http://127.0.0.1:${address.port}`;
    }
  } catch (error) {
    await Promise.all(
      servers.map(
        (server) =>
          new Promise<void>((resolve) => {
            server.closeAllConnections();
            server.close(() => resolve());
          }),
      ),
    );
    throw error;
  }
  return {
    authorization,
    origins,
    requests,
    close: () =>
      Promise.all(
        servers.map(
          (server) =>
            new Promise<void>((resolve) => {
              server.closeAllConnections();
              server.close(() => resolve());
            }),
        ),
      ),
  };
}
