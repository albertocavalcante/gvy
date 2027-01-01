// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import {
  executeNavigateToLocation,
  validateNavigateToLocationArgs,
} from "../../../src/commands/navigateToLocation";

class FakePosition {
  constructor(
    public readonly line: number,
    public readonly character: number,
  ) {}
}

class FakeSelection {
  constructor(
    public readonly anchor: FakePosition,
    public readonly active: FakePosition,
  ) {}
}

describe("commands/navigateToLocation", () => {
  const workspaceRoot = "/workspace/project";
  const baseContext = {
    workspaceRoots: [workspaceRoot],
    openDocumentUris: [
      "file:///readonly-cache/External.groovy",
      "untitled:Untitled-1",
    ],
    platform: "darwin" as NodeJS.Platform,
    realpathSync: (p: string) => p,
  };

  describe("validateNavigateToLocationArgs — dangerous scheme rejections", () => {
    const rejectedUris = [
      "http://example.com/a.groovy",
      "https://example.com/a.groovy",
      "command:workbench.action.terminal.sendSequence",
      "command:vscode.open?%22file:///etc/passwd%22",
      "javascript:alert(1)",
      "data:text/html,<script>alert(1)</script>",
      "vscode:extension/evil.ext",
      "vscode-insiders:extension/evil.ext",
      "smb://fileserver/share/secret.groovy",
      "ftp://fileserver/file.groovy",
      "ssh://host/file.groovy",
      "mailto:user@example.com",
      "jar:http://evil.example/evil.jar!/com/example/Foo.java",
      "jar:https://evil.example/evil.jar!/com/example/Foo.java",
      "untitled:NotOpen.groovy",
    ];

    for (const uri of rejectedUris) {
      it(`rejects disallowed scheme URI: ${uri}`, () => {
        const result = validateNavigateToLocationArgs({ uri }, baseContext);
        assert.strictEqual(result.valid, false);
        if (!result.valid) {
          assert.strictEqual(result.reason, "disallowed-scheme");
        }
      });
    }
  });

  describe("validateNavigateToLocationArgs — malformed args & positions", () => {
    it("rejects non-objects, arrays, and missing uri", () => {
      for (const bad of [
        null,
        undefined,
        "file:///workspace/project/A.groovy",
        42,
        [],
        {},
      ]) {
        const result = validateNavigateToLocationArgs(bad, baseContext);
        assert.strictEqual(result.valid, false);
        if (!result.valid) {
          assert.strictEqual(result.reason, "invalid-args");
        }
      }
    });

    it("rejects malformed URIs, control chars, double-encoded NUL, query/fragment on file:, and bad percent-encoding", () => {
      for (const badUri of [
        "not-a-uri",
        " file:///workspace/project/A.groovy",
        "file:///workspace/project/A.groovy ",
        "file:///workspace/project/A.groovy\n",
        "file:///workspace/project/A%00.groovy",
        "file:///workspace/project/A%2500.groovy",
        "file:///workspace/project/%E0%A4%A.groovy",
        "file:///workspace/project/A.groovy?foo=bar",
        "file:///workspace/project/A.groovy#L10",
        "jrt:",
      ]) {
        const result = validateNavigateToLocationArgs(
          { uri: badUri },
          baseContext,
        );
        assert.strictEqual(result.valid, false, `expected ${badUri} rejected`);
        if (!result.valid) {
          assert.strictEqual(result.reason, "malformed-uri");
        }
      }
    });

    it("rejects negative, oversized (>10M), floating-point, NaN, Infinity, or non-numeric line/character", () => {
      const validUri = "file:///workspace/project/src/Main.groovy";
      for (const badPos of [
        { uri: validUri, line: -1 },
        { uri: validUri, character: -1 },
        { uri: validUri, line: 10_000_001 },
        { uri: validUri, character: 10_000_001 },
        { uri: validUri, line: 1.5 },
        { uri: validUri, character: 0.2 },
        { uri: validUri, line: Number.NaN },
        { uri: validUri, character: Number.POSITIVE_INFINITY },
        { uri: validUri, line: "3" as unknown as number },
      ]) {
        const result = validateNavigateToLocationArgs(badPos, baseContext);
        assert.strictEqual(result.valid, false);
        if (!result.valid) {
          assert.strictEqual(result.reason, "invalid-position");
        }
      }
    });
  });

  describe("validateNavigateToLocationArgs — traversal, UNC, JAR hardening, and symlink escapes", () => {
    it("rejects raw, percent-encoded, double-encoded, and query/fragment path traversal segments", () => {
      for (const traversalUri of [
        "file:///workspace/project/src/../../etc/passwd",
        "file:///workspace/project/%2e%2e/%2e%2e/etc/passwd",
        "file:///workspace/project/%252e%252e/etc/passwd",
        "file:///workspace/project/src/../Main.groovy",
        "jar:file:///cache/lib-sources.jar!/../../etc/passwd",
        "jar:file:///cache/lib-sources.jar!/%252e%252e/etc/passwd",
        "jrt:/java.base/../../etc/passwd",
        "jrt:/java.base/..#frag",
        "jrt:/java.base/..?query",
        "groovy-source:/com/%252e%252e/secret.groovy",
        "jdt://contents/lib.jar/..?query",
      ]) {
        const result = validateNavigateToLocationArgs(
          { uri: traversalUri },
          baseContext,
        );
        assert.strictEqual(
          result.valid,
          false,
          `expected ${traversalUri} rejected`,
        );
        if (!result.valid) {
          assert.strictEqual(result.reason, "path-traversal");
        }
      }
    });

    it("rejects bare jar:file:///etc/passwd, non-archive jar targets, nested !/, backslashes, and 4-slash UNC JARs", () => {
      const malformedJars = [
        "jar:file:///etc/passwd",
        "jar:file:///etc/passwd!/x",
        "jar:file:///cache/lib.jar!/",
        "jar:file:///cache/lib.jar!/inner.jar!/Foo.java",
        "jar:file:///cache/lib.jar!/com\\example\\Foo.java",
        "jar:file:///cache/lib.jar!/com%5cexample%5cFoo.java",
        "jar:file:///cache/lib.jar?q=1!/Foo.java",
      ];
      for (const uri of malformedJars) {
        const result = validateNavigateToLocationArgs({ uri }, baseContext);
        assert.strictEqual(result.valid, false, `expected ${uri} rejected`);
        if (!result.valid) {
          assert.strictEqual(result.reason, "malformed-uri");
        }
      }

      for (const uncJar of [
        "jar:file://attacker.example/share/evil.jar!/A.java",
        "jar:file:////attacker.example/share/evil.jar!/A.java",
      ]) {
        const result = validateNavigateToLocationArgs(
          { uri: uncJar },
          baseContext,
        );
        assert.strictEqual(result.valid, false, `expected ${uncJar} rejected`);
        if (!result.valid) {
          assert.strictEqual(result.reason, "non-local-authority");
        }
      }

      // Symlinked fake.jar -> /etc/passwd fails closed
      const symlinkJar = validateNavigateToLocationArgs(
        { uri: "jar:file:///cache/fake.jar!/Foo.java" },
        {
          ...baseContext,
          realpathSync: (p: string) =>
            p.endsWith("fake.jar") ? "/etc/passwd" : p,
        },
      );
      assert.strictEqual(symlinkJar.valid, false);
    });

    it("rejects file URIs outside workspace roots, remote hosts, and 4-slash UNC paths", () => {
      const outside = validateNavigateToLocationArgs(
        { uri: "file:///etc/passwd" },
        baseContext,
      );
      assert.strictEqual(outside.valid, false);
      if (!outside.valid) {
        assert.strictEqual(outside.reason, "outside-workspace");
      }

      const prefixTrick = validateNavigateToLocationArgs(
        { uri: "file:///workspace/project-evil/Secret.groovy" },
        baseContext,
      );
      assert.strictEqual(prefixTrick.valid, false);
      if (!prefixTrick.valid) {
        assert.strictEqual(prefixTrick.reason, "outside-workspace");
      }

      for (const unc of [
        "file://attacker.example/share/Evil.groovy",
        "file:////attacker.example/share/Evil.groovy",
      ]) {
        const remoteHost = validateNavigateToLocationArgs(
          { uri: unc },
          baseContext,
        );
        assert.strictEqual(remoteHost.valid, false, `expected ${unc} rejected`);
        if (!remoteHost.valid) {
          assert.strictEqual(remoteHost.reason, "non-local-authority");
        }
      }
    });

    it("fails closed on symlinked files and non-existent files inside symlinked directories escaping workspace", () => {
      const directSymlink = validateNavigateToLocationArgs(
        { uri: "file:///workspace/project/src/escape.groovy" },
        {
          ...baseContext,
          realpathSync: (p: string) =>
            p.endsWith("escape.groovy") ? "/etc/passwd" : p,
        },
      );
      assert.strictEqual(directSymlink.valid, false);
      if (!directSymlink.valid) {
        assert.strictEqual(directSymlink.reason, "outside-workspace");
      }

      // Non-existent file under a symlinked directory `/workspace/project/linked -> /outside`
      const nonExistentInSymlinkDir = validateNavigateToLocationArgs(
        { uri: "file:///workspace/project/linked/sub/NewFile.groovy" },
        {
          ...baseContext,
          realpathSync: (p: string) => {
            if (p === "/workspace/project/linked") {
              return "/outside/dir";
            }
            if (p === "/workspace/project") {
              return "/workspace/project";
            }
            throw Object.assign(new Error("ENOENT"), { code: "ENOENT" });
          },
        },
      );
      assert.strictEqual(nonExistentInSymlinkDir.valid, false);
      if (!nonExistentInSymlinkDir.valid) {
        assert.strictEqual(nonExistentInSymlinkDir.reason, "outside-workspace");
      }

      // Unresolvable workspace root fails closed
      const unresolvableRoot = validateNavigateToLocationArgs(
        { uri: "file:///workspace/project/src/Main.groovy" },
        {
          ...baseContext,
          realpathSync: () => {
            throw Object.assign(new Error("ENOENT"), { code: "ENOENT" });
          },
        },
      );
      assert.strictEqual(unresolvableRoot.valid, false);
    });

    it("handles Windows drive encodings (C:/, C%3A/, c%3a/), backslash traversal, and UNC on win32", () => {
      const winContext = {
        workspaceRoots: ["C:\\workspace\\project"],
        openDocumentUris: [],
        platform: "win32" as NodeJS.Platform,
        realpathSync: (p: string) => p,
      };

      for (const uri of [
        "file:///C:/workspace/project/src/Main.groovy",
        "file:///C%3A/workspace/project/src/Main.groovy",
        "file:///c%3a/workspace/project/src/Main.groovy",
        "jar:file:///c%3a/gradle/cache/lib-sources.jar!/com/example/Foo.java",
      ]) {
        const res = validateNavigateToLocationArgs({ uri }, winContext);
        assert.strictEqual(res.valid, true, `expected win32 ${uri} accepted`);
      }

      const backslashTraversal = validateNavigateToLocationArgs(
        { uri: "file:///C:/workspace/project/src\\..\\..\\Windows\\win.ini" },
        winContext,
      );
      assert.strictEqual(backslashTraversal.valid, false);
      if (!backslashTraversal.valid) {
        assert.strictEqual(backslashTraversal.reason, "path-traversal");
      }

      for (const winUnc of [
        "file:////attacker/share/Evil.groovy",
        "jar:file:////attacker/share/evil.jar!/A.java",
      ]) {
        const res = validateNavigateToLocationArgs({ uri: winUnc }, winContext);
        assert.strictEqual(res.valid, false);
        if (!res.valid) {
          assert.strictEqual(res.reason, "non-local-authority");
        }
      }
    });
  });

  describe("validateNavigateToLocationArgs — valid URIs", () => {
    it("accepts in-workspace file URIs, already-open document URIs, and read-only virtual source schemes", () => {
      const accepted = [
        "file:///workspace/project/src/Main.groovy",
        "file:///readonly-cache/External.groovy",
        "untitled:Untitled-1",
        "jar:file:///cache/lib-sources.jar!/com/example/Greeter.java",
        "jar:file:///cache/jdk-src.zip!/java/lang/String.java",
        "jar:file:///cache/java.base.jmod!/classes/java/lang/Object.class",
        "jrt:/java.base/java/lang/String.java",
        "groovy-source:/com/example/Script.groovy",
        "jdt://contents/lib.jar/com.example/Helper.class",
      ];

      for (const uri of accepted) {
        const result = validateNavigateToLocationArgs(
          { uri, line: 5, character: 12 },
          baseContext,
        );
        assert.strictEqual(
          result.valid,
          true,
          `expected ${uri} to be accepted`,
        );
        if (result.valid) {
          assert.strictEqual(result.location.uri, uri);
          assert.strictEqual(result.location.line, 5);
          assert.strictEqual(result.location.character, 12);
        }
      }
    });
  });

  describe("executeNavigateToLocation", () => {
    it("opens validated documents and clamps out-of-bounds line/character positions", async () => {
      const fakeDoc = {
        lineCount: 3,
        lineAt: () => ({ text: "def x = 1" }),
      };
      const openTextDocument = sinon.stub().resolves(fakeDoc);
      const showTextDocument = sinon.stub().resolves();

      const ok = await executeNavigateToLocation(
        {
          uri: "file:///workspace/project/src/Main.groovy",
          line: 99,
          character: 500,
        },
        {
          workspace: {
            workspaceFolders: [{ uri: { fsPath: workspaceRoot } }] as never,
            textDocuments: [],
            openTextDocument: openTextDocument as never,
          },
          window: { showTextDocument: showTextDocument as never },
          Uri: {
            parse: (raw: string) => ({ toString: () => raw }) as never,
          },
          Position: FakePosition as never,
          Selection: FakeSelection as never,
          realpathSync: (p: string) => p,
          platform: "darwin",
        },
      );

      assert.strictEqual(ok, true);
      assert.ok(openTextDocument.calledOnce);
      assert.ok(showTextDocument.calledOnce);
      const options = showTextDocument.firstCall.args[1] as {
        selection: FakeSelection;
        preview: boolean;
      };
      assert.strictEqual(options.preview, true);
      assert.strictEqual(options.selection.active.line, 2);
      assert.strictEqual(
        options.selection.active.character,
        "def x = 1".length,
      );
    });

    it("returns false without opening anything on rejected URIs", async () => {
      const openTextDocument = sinon.stub();
      const showTextDocument = sinon.stub();

      const ok = await executeNavigateToLocation(
        { uri: "command:workbench.action.terminal.sendSequence" },
        {
          workspace: {
            workspaceFolders: [{ uri: { fsPath: workspaceRoot } }] as never,
            textDocuments: [],
            openTextDocument: openTextDocument as never,
          },
          window: { showTextDocument: showTextDocument as never },
          Uri: { parse: sinon.stub() as never },
          Position: FakePosition as never,
          Selection: FakeSelection as never,
        },
      );

      assert.strictEqual(ok, false);
      assert.ok(openTextDocument.notCalled);
      assert.ok(showTextDocument.notCalled);
    });
  });
});
