// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import proxyquire from "proxyquire";

describe("testing feature registration", () => {
  it("follows background readiness and releases the listener on disposal", () => {
    const setAutomaticDiscoveryState = sinon.stub();
    const setTestDebugSupported = sinon.stub();
    const lensDebugArgs: boolean[] = [];
    const listeners = new Set<(state: string) => void>();
    const context = { subscriptions: [] as Array<{ dispose: () => void }> };
    const { registerTestingFeatures } = proxyquire.noCallThru()(
      "../../../../src/features/testing",
      {
        vscode: {
          languages: {
            registerCodeLensProvider: () => ({ dispose() {} }),
          },
        },
        "../../server/client": {
          getClient: () => undefined,
          setTestDebugSupported,
          onClientBackgroundState: (listener: (state: string) => void) => {
            listener("disconnected");
            listeners.add(listener);
            return { dispose: () => listeners.delete(listener) };
          },
        },
        "./GroovyTestController": {
          GroovyTestController: class {
            setAutomaticDiscoveryState = setAutomaticDiscoveryState;
          },
        },
        "./TestService": { TestService: class {} },
        "./LSPTestExecutionService": { LSPTestExecutionService: class {} },
        "./CoverageService": { CoverageService: class {} },
        "./TestCodeLensProvider": {
          TestCodeLensProvider: class {
            constructor(_testService: unknown, debugSupported: boolean) {
              lensDebugArgs.push(debugSupported);
            }
          },
        },
      },
    );

    registerTestingFeatures(context, {});
    sinon.assert.calledOnceWithExactly(setTestDebugSupported, false);
    assert.deepStrictEqual(lensDebugArgs, [false]);
    sinon.assert.calledOnceWithExactly(
      setAutomaticDiscoveryState,
      "disconnected",
    );
    assert.strictEqual(listeners.size, 1);
    listeners.forEach((listener) => listener("pending"));
    listeners.forEach((listener) => listener("ready"));
    assert.deepStrictEqual(setAutomaticDiscoveryState.args, [
      ["disconnected"],
      ["pending"],
      ["ready"],
    ]);

    context.subscriptions.forEach((subscription) => subscription.dispose());
    assert.strictEqual(listeners.size, 0);
    listeners.forEach((listener) => listener("ready"));
    sinon.assert.calledThrice(setAutomaticDiscoveryState);
  });
});
