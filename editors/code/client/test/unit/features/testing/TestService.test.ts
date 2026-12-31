// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { expect } from "chai";
import * as sinon from "sinon";
import {
  TestService,
  TestSuite,
} from "../../../../src/features/testing/TestService";
import { RequestType } from "vscode-languageserver-protocol";
import type { LanguageClient } from "vscode-languageclient/node";

interface MockLanguageClient {
  isRunning: sinon.SinonStub;
  sendRequest: sinon.SinonStub;
}

describe("TestService", () => {
  let sandbox: sinon.SinonSandbox;
  let testService: TestService;
  let mockLanguageClient: MockLanguageClient;

  beforeEach(() => {
    sandbox = sinon.createSandbox();
    mockLanguageClient = {
      isRunning: sandbox.stub().returns(true),
      sendRequest: sandbox.stub(),
    };
    testService = new TestService(
      () => mockLanguageClient as unknown as LanguageClient,
    );
  });

  afterEach(() => {
    sandbox.restore();
  });

  it("is ready only while the current client is running", () => {
    let current: MockLanguageClient | undefined;
    const service = new TestService(
      () => current as LanguageClient | undefined,
    );
    expect(service.isReady()).to.equal(false);
    current = mockLanguageClient;
    current.isRunning.returns(false);
    expect(service.isReady()).to.equal(false);
    current.isRunning.returns(true);
    expect(service.isReady()).to.equal(true);
    current = undefined;
    expect(service.isReady()).to.equal(false);
    current = {
      isRunning: sandbox.stub().returns(true),
      sendRequest: sandbox.stub(),
    };
    expect(service.isReady()).to.equal(true);
  });

  it("should send a discoverTests request to the LSP for a workspace", async () => {
    const workspaceUri = "file:///path/to/workspace";
    const expectedSuites: TestSuite[] = [
      {
        uri: "file:///path/to/workspace/MySpec.groovy",
        suite: "MySpec",
        line: 3,
        tests: [{ test: "should do something", line: 5 }],
      },
    ];

    mockLanguageClient.sendRequest.resolves(expectedSuites);

    const suites = await testService.discoverTestsInWorkspace(workspaceUri);

    expect(mockLanguageClient.sendRequest.calledOnce).to.be.true;
    const args = mockLanguageClient.sendRequest.firstCall.args;

    const requestType = args[0] as RequestType<unknown, unknown, unknown>;
    expect(requestType.method).to.equal("groovy/discoverTests");

    expect(args[1]).to.deep.equal({ workspaceUri });

    expect(suites).to.deep.equal(expectedSuites);
  });

  it("should handle errors from the LSP during discovery", async () => {
    const workspaceUri = "file:///path/to/workspace";
    mockLanguageClient.sendRequest.rejects(
      new Error("LSP Test Discovery Error"),
    );

    try {
      await testService.discoverTestsInWorkspace(workspaceUri);
      expect.fail("Should have thrown an error");
    } catch (e) {
      expect((e as Error).message).to.equal("LSP Test Discovery Error");
    }
  });

  it("should return an empty array if the LSP returns null during discovery", async () => {
    const workspaceUri = "file:///path/to/workspace";
    mockLanguageClient.sendRequest.resolves(null);

    const suites = await testService.discoverTestsInWorkspace(workspaceUri);

    expect(suites).to.be.an("array").that.is.empty;
  });
  it("uses the current client after a server restart", async () => {
    const restarted = { sendRequest: sandbox.stub().resolves([]) };
    let current: unknown = mockLanguageClient;
    const service = new TestService(() => current as LanguageClient);
    current = restarted;
    await service.discoverTestsInWorkspace("file:///w");
    expect(restarted.sendRequest.calledOnce).to.equal(true);
  });

  it("normalizes Windows drive URIs across custom test LSP requests", async () => {
    const originalPlatform = process.platform;
    Object.defineProperty(process, "platform", {
      value: "win32",
      configurable: true,
    });
    try {
      mockLanguageClient.sendRequest.resolves(null);
      await testService.discoverTestsInWorkspace("file:///c%3A/workspace");
      await testService.getBuildToolInfo("file:///c%3A/workspace");
      await testService.getTestCommand(
        "file:///c%3A/workspace/MySpec.groovy",
        "MySpec",
        "works",
      );
      await testService.getTestResults("file:///c%3A/workspace");
      await testService.getCoverage("file:///c%3A/workspace");

      expect(mockLanguageClient.sendRequest.getCall(0).args[1]).to.deep.equal({
        workspaceUri: "file:///c:/workspace",
      });
      expect(mockLanguageClient.sendRequest.getCall(1).args[1]).to.deep.equal({
        workspaceUri: "file:///c:/workspace",
      });
      expect(mockLanguageClient.sendRequest.getCall(2).args[1]).to.deep.equal({
        uri: "file:///c:/workspace/MySpec.groovy",
        suite: "MySpec",
        test: "works",
        debug: undefined,
      });
      expect(mockLanguageClient.sendRequest.getCall(3).args[1]).to.deep.equal({
        workspaceUri: "file:///c:/workspace",
        modifiedSinceMillis: undefined,
      });
      expect(mockLanguageClient.sendRequest.getCall(4).args[1]).to.deep.equal({
        workspaceUri: "file:///c:/workspace",
      });
    } finally {
      Object.defineProperty(process, "platform", {
        value: originalPlatform,
        configurable: true,
      });
    }
  });
});
