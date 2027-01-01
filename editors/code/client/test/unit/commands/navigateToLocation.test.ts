// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import {
  executeFindImplementationsAtLocation,
  executeFindReferencesAtLocation,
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

class FakeLocation {
  constructor(
    public readonly uri: unknown,
    public readonly range: { start: FakePosition; end: FakePosition },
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
        "file:///workspace/project/100%25/%252e%252e/etc/passwd",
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

      // Case-insensitive macOS APFS/HFS+: realpathSync canonicalizes both paths to `/ws/Project/...` -> accepted
      const caseInsensitiveDarwinValid = validateNavigateToLocationArgs(
        { uri: "file:///ws/project/Main.groovy" },
        {
          workspaceRoots: ["/ws/Project"],
          openDocumentUris: [],
          platform: "darwin",
          realpathSync: (p: string) =>
            p.toLowerCase().startsWith("/ws/project")
              ? `/ws/Project${p.slice("/ws/project".length)}`
              : p,
        },
      );
      assert.strictEqual(caseInsensitiveDarwinValid.valid, true);

      // Symlink to a differently-cased sibling directory on a case-sensitive macOS volume must be rejected
      const caseSensitiveDarwinEscape = validateNavigateToLocationArgs(
        { uri: "file:///ws/Project/link.groovy" },
        {
          workspaceRoots: ["/ws/Project"],
          openDocumentUris: [],
          platform: "darwin",
          realpathSync: (p: string) =>
            p === "/ws/Project/link.groovy" ? "/ws/project/Secret.groovy" : p,
        },
      );
      assert.strictEqual(caseSensitiveDarwinEscape.valid, false);
      if (!caseSensitiveDarwinEscape.valid) {
        assert.strictEqual(
          caseSensitiveDarwinEscape.reason,
          "outside-workspace",
        );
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
    it("accepts in-workspace file URIs (including literal %25 filenames), already-open document URIs, and virtual source schemes", () => {
      const accepted = [
        "file:///workspace/project/src/Main.groovy",
        "file:///workspace/project/..hidden/Main.groovy",
        "file:///workspace/project/100%25/Main.groovy",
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

  describe("position-bound provider commands (implementations & references)", () => {
    it("queries implementations at the hovered symbol position rather than the editor caret", async () => {
      const targetUri = {
        toString: () => "file:///workspace/project/src/Service.groovy",
      };
      const impl1 = {
        uri: { toString: () => "file:///workspace/project/src/ImplA.groovy" },
        range: {
          start: new FakePosition(4, 2),
          end: new FakePosition(4, 10),
        },
      };
      const impl2 = {
        targetUri: {
          toString: () => "file:///workspace/project/src/ImplB.groovy",
        },
        targetSelectionRange: {
          start: new FakePosition(8, 0),
          end: new FakePosition(8, 5),
        },
      };
      const executeCommand = sinon.stub();
      executeCommand
        .withArgs("vscode.executeImplementationProvider")
        .resolves([impl1, impl2]);
      executeCommand.withArgs("editor.action.showReferences").resolves();

      const fakeDoc = {
        lineCount: 30,
        lineAt: () => ({ text: "interface Service { void bar() }" }),
      };

      const ok = await executeFindImplementationsAtLocation(
        {
          uri: "file:///workspace/project/src/Service.groovy",
          line: 12,
          character: 25,
        },
        {
          workspace: {
            workspaceFolders: [{ uri: { fsPath: workspaceRoot } }] as never,
            textDocuments: [],
            openTextDocument: sinon.stub().resolves(fakeDoc) as never,
          },
          window: {
            showTextDocument: sinon.stub().resolves() as never,
            showInformationMessage: sinon.stub() as never,
          },
          commands: { executeCommand: executeCommand as never },
          Uri: { parse: () => targetUri as never },
          Position: FakePosition as never,
          Selection: FakeSelection as never,
          Location: FakeLocation as never,
          realpathSync: (p: string) => p,
          platform: "darwin",
        },
      );

      assert.strictEqual(ok, true);
      assert.strictEqual(
        executeCommand.firstCall.args[0],
        "vscode.executeImplementationProvider",
      );
      assert.strictEqual(executeCommand.firstCall.args[1], targetUri);
      assert.deepStrictEqual(
        executeCommand.firstCall.args[2],
        new FakePosition(12, 25),
      );
      assert.strictEqual(
        executeCommand.secondCall.args[0],
        "editor.action.showReferences",
      );
      assert.strictEqual(executeCommand.secondCall.args[3].length, 2);
    });

    it("opens a single implementation directly and reports cleanly when none exist", async () => {
      const targetUri = {
        toString: () => "file:///workspace/project/src/Service.groovy",
      };
      const implUri = {
        toString: () => "file:///workspace/project/src/OnlyImpl.groovy",
      };
      const implDoc = {
        lineCount: 10,
        lineAt: () => ({ text: "class Impl {}" }),
      };
      const openTextDocument = sinon.stub();
      openTextDocument.onFirstCall().resolves(implDoc);
      openTextDocument.onSecondCall().resolves(implDoc);
      const showTextDocument = sinon.stub().resolves();
      const showInformationMessage = sinon.stub();
      const executeCommand = sinon.stub();
      executeCommand.onFirstCall().resolves([
        {
          uri: implUri,
          range: {
            start: new FakePosition(3, 6),
            end: new FakePosition(3, 10),
          },
        },
      ]);
      executeCommand.onSecondCall().resolves([]);

      const deps = {
        workspace: {
          workspaceFolders: [{ uri: { fsPath: workspaceRoot } }] as never,
          textDocuments: [],
          openTextDocument: openTextDocument as never,
        },
        window: {
          showTextDocument: showTextDocument as never,
          showInformationMessage: showInformationMessage as never,
        },
        commands: { executeCommand: executeCommand as never },
        Uri: { parse: () => targetUri as never },
        Position: FakePosition as never,
        Selection: FakeSelection as never,
        Location: FakeLocation as never,
        realpathSync: (p: string) => p,
        platform: "darwin" as NodeJS.Platform,
      };

      assert.strictEqual(
        await executeFindImplementationsAtLocation(
          {
            uri: "file:///workspace/project/src/Service.groovy",
            line: 2,
            character: 4,
          },
          deps,
        ),
        true,
      );
      assert.ok(showTextDocument.calledOnce);

      openTextDocument.onThirdCall().resolves(implDoc);
      assert.strictEqual(
        await executeFindImplementationsAtLocation(
          {
            uri: "file:///workspace/project/src/Service.groovy",
            line: 2,
            character: 4,
          },
          deps,
        ),
        true,
      );
      assert.ok(
        showInformationMessage.calledOnceWithExactly(
          "No implementations found.",
        ),
      );
    });

    it("queries references at the hovered symbol position and rejects untrusted URIs", async () => {
      const targetUri = {
        toString: () => "file:///workspace/project/src/Main.groovy",
      };
      const refLoc = {
        uri: targetUri,
        range: {
          start: new FakePosition(9, 2),
          end: new FakePosition(9, 5),
        },
      };
      const executeCommand = sinon.stub();
      executeCommand
        .withArgs("vscode.executeReferenceProvider")
        .resolves([refLoc]);
      executeCommand.withArgs("editor.action.showReferences").resolves();
      const fakeDoc = {
        lineCount: 20,
        lineAt: () => ({ text: "def bar = foo()" }),
      };

      const deps = {
        workspace: {
          workspaceFolders: [{ uri: { fsPath: workspaceRoot } }] as never,
          textDocuments: [],
          openTextDocument: sinon.stub().resolves(fakeDoc) as never,
        },
        window: {
          showTextDocument: sinon.stub().resolves() as never,
          showInformationMessage: sinon.stub() as never,
        },
        commands: { executeCommand: executeCommand as never },
        Uri: { parse: () => targetUri as never },
        Position: FakePosition as never,
        Selection: FakeSelection as never,
        Location: FakeLocation as never,
        realpathSync: (p: string) => p,
        platform: "darwin" as NodeJS.Platform,
      };

      const ok = await executeFindReferencesAtLocation(
        {
          uri: "file:///workspace/project/src/Main.groovy",
          line: 7,
          character: 4,
        },
        deps,
      );
      assert.strictEqual(ok, true);
      assert.strictEqual(
        executeCommand.firstCall.args[0],
        "vscode.executeReferenceProvider",
      );
      assert.strictEqual(executeCommand.firstCall.args[1], targetUri);
      assert.deepStrictEqual(
        executeCommand.firstCall.args[2],
        new FakePosition(7, 4),
      );
      assert.strictEqual(
        executeCommand.secondCall.args[0],
        "editor.action.showReferences",
      );

      // Disallowed URI is rejected without executing provider
      const rejected = await executeFindReferencesAtLocation(
        { uri: "file:///etc/passwd", line: 0, character: 0 },
        deps,
      );
      assert.strictEqual(rejected, false);
      assert.strictEqual(executeCommand.callCount, 2);
    });
  });
});
