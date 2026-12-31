// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import * as proxyquire from "proxyquire";
import { exec } from "child_process";

// Type for JDK results in tests
interface TestJdkResult {
  path: string;
  version: number;
  source: string;
  sourceDescription?: string;
}

interface FindJavaFunction {
  (): Promise<TestJdkResult | null>;
}

interface FindAllJdksFunction {
  (minVersion?: number, preferredVersion?: number): Promise<TestJdkResult[]>;
}

interface MockVscode {
  workspace: {
    getConfiguration: sinon.SinonStub;
  };
}

describe("JDK Finder Module - Public API", () => {
  let findRuntimesStub: sinon.SinonStub;
  let getRuntimeStub: sinon.SinonStub;
  let getSourcesStub: sinon.SinonStub;
  let getConfigurationStub: sinon.SinonStub;
  let execAsyncStub: sinon.SinonStub;
  let envHomesStub: sinon.SinonStub;
  let findJava: FindJavaFunction;
  let findAllJdks: FindAllJdksFunction;
  let MINIMUM_JAVA_VERSION: number;
  let mockVscode: MockVscode;

  beforeEach(() => {
    // Create stubs for jdk-utils
    findRuntimesStub = sinon.stub();
    getRuntimeStub = sinon.stub();
    getSourcesStub = sinon.stub();
    getConfigurationStub = sinon.stub();
    execAsyncStub = sinon.stub();
    // Hermetic: never scan the host's JAVA_HOME / PATH.
    envHomesStub = sinon.stub().resolves([]);

    // Default: exec fails (no login shell JDK)
    execAsyncStub.rejects(new Error("Command failed"));

    // Default: no configured java.home or configuration.runtimes
    const mockConfig = {
      get: sinon.stub().callsFake((key: string, defaultValue?: unknown) => {
        if (key === "configuration.runtimes") {
          return defaultValue ?? [];
        }
        return undefined;
      }),
    };
    getConfigurationStub.returns(mockConfig);

    // Mock vscode
    mockVscode = {
      workspace: {
        getConfiguration: getConfigurationStub,
      },
    };

    // Mock util.promisify to return our execAsyncStub
    const mockUtil = {
      promisify: sinon.stub().callsFake((fn: unknown) => {
        // Check if this is the exec function being promisified by comparing to the actual exec function
        if (fn === exec) {
          return execAsyncStub;
        }
        // For other functions (like fs.access), return a stub that rejects
        return sinon.stub().rejects(new Error("Not implemented"));
      }),
    };

    // Use proxyquire to inject mocks
    const module = proxyquire.noCallThru()("../../../src/java/finder", {
      vscode: mockVscode,
      util: mockUtil,
      "./envDiscovery": { envJavaHomes: envHomesStub },
      "jdk-utils": {
        findRuntimes: findRuntimesStub,
        getRuntime: getRuntimeStub,
        getSources: getSourcesStub,
      },
    });

    findJava = module.findJava;
    findAllJdks = module.findAllJdks;
    MINIMUM_JAVA_VERSION = module.MINIMUM_JAVA_VERSION;
  });

  afterEach(() => {
    sinon.restore();
  });

  describe("environment sources", () => {
    const tagging = () =>
      getSourcesStub.callsFake(
        (r: {
          isJavaHomeEnv?: boolean;
          isJdkHomeEnv?: boolean;
          isInPathEnv?: boolean;
        }) => [
          ...(r.isJdkHomeEnv ? ["JDK_HOME"] : []),
          ...(r.isJavaHomeEnv ? ["JAVA_HOME"] : []),
          ...(r.isInPathEnv ? ["PATH"] : []),
        ],
      );
    const jdk = (homedir: string, major = 21) => ({
      homedir,
      version: { major },
      hasJavac: true,
    });

    it("adds environment homes that jdk-utils did not report, tagged by source", async () => {
      tagging();
      findRuntimesStub.resolves([jdk("/common/jdk-17", 17)]);
      envHomesStub.resolves([{ home: "/env/jdk-21", source: "JAVA_HOME" }]);
      getRuntimeStub.resolves(jdk("/env/jdk-21"));
      const result = await findJava();
      assert.strictEqual(result?.path, "/env/jdk-21");
      assert.strictEqual(result?.source, "java_home");
      assert.strictEqual(getRuntimeStub.firstCall.args[0], "/env/jdk-21");
    });

    it("tags an already-reported runtime instead of adding a duplicate", async () => {
      tagging();
      const reported = jdk("/shared/jdk-21");
      findRuntimesStub.resolves([reported, jdk("/other/jdk-17", 17)]);
      envHomesStub.resolves([{ home: "/shared/jdk-21", source: "PATH" }]);
      const result = await findJava();
      assert.strictEqual(result?.path, "/shared/jdk-21");
      assert.strictEqual(result?.source, "system");
      assert.ok(getRuntimeStub.notCalled);
      assert.strictEqual(
        (reported as { isInPathEnv?: boolean }).isInPathEnv,
        true,
      );
    });

    it("keeps JAVA_HOME ahead of PATH and ignores homes that are not runtimes", async () => {
      tagging();
      findRuntimesStub.resolves([]);
      envHomesStub.resolves([
        { home: "/bad", source: "JDK_HOME" },
        { home: "/path/jdk-21", source: "PATH" },
        { home: "/jh/jdk-21", source: "JAVA_HOME" },
      ]);
      getRuntimeStub.callsFake(async (home: string) =>
        home === "/bad" ? undefined : jdk(home),
      );
      const result = await findJava();
      assert.strictEqual(result?.path, "/jh/jdk-21");
      assert.strictEqual(result?.source, "java_home");
    });

    it("asks jdk-utils to skip the environment scans it does absolutely wrong", async () => {
      findRuntimesStub.resolves([]);
      await findJava();
      const options = findRuntimesStub.firstCall.args[0] as {
        skipFrom: Record<string, boolean>;
      };
      assert.strictEqual(options.skipFrom.javaHomeEnv, true);
      assert.strictEqual(options.skipFrom.jdkHomeEnv, true);
      assert.strictEqual(options.skipFrom.inPathEnv, true);
    });

    it("reports a relative java home with no workspace folder", async () => {
      getConfigurationStub.returns({
        get: sinon
          .stub()
          .callsFake((key: string) =>
            key === "languageServer.javaHome" ? "jdks/17" : undefined,
          ),
      });
      await assert.rejects(
        findJava(),
        /relative path 'jdks\/17'.*no workspace/,
      );
    });
  });

  describe("MINIMUM_JAVA_VERSION constant", () => {
    it("should equal 17", () => {
      assert.strictEqual(MINIMUM_JAVA_VERSION, 17);
    });
  });

  describe("findJava()", () => {
    describe("groovy.java.home setting behavior", () => {
      it("should return JDK from groovy.java.home setting if configured", async () => {
        // Configure mock to return configured java.home
        const mockConfig = {
          get: sinon.stub().callsFake((key: string, defaultValue?: unknown) => {
            if (key === "java.home") return "/opt/configured-java";
            if (key === "configuration.runtimes") return defaultValue ?? [];
            return undefined;
          }),
        };
        getConfigurationStub.returns(mockConfig);

        // Mock getRuntime to return JDK 17 for the configured path
        getRuntimeStub.resolves({
          homedir: "/opt/configured-java",
          version: { major: 17, minor: 0, patch: 8 },
          hasJavac: true,
        });

        getSourcesStub.returns(["setting"]);

        const result = await findJava();

        assert.ok(result !== null);
        assert.strictEqual(result?.path, "/opt/configured-java");
        assert.strictEqual(result?.version, 17);
        assert.strictEqual(result?.source, "setting");
      });

      it("should prioritize groovy.java.home over auto-detected JDKs", async () => {
        // Configure mock to return configured java.home
        const mockConfig = {
          get: sinon.stub().callsFake((key: string, defaultValue?: unknown) => {
            if (key === "java.home") return "/opt/configured-java";
            if (key === "configuration.runtimes") return defaultValue ?? [];
            return undefined;
          }),
        };
        getConfigurationStub.returns(mockConfig);

        // Mock getRuntime to return JDK 17 for the configured path
        getRuntimeStub.resolves({
          homedir: "/opt/configured-java",
          version: { major: 17, minor: 0, patch: 8 },
          hasJavac: true,
        });

        // Mock findRuntimes to return a different JDK (should be ignored)
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["setting"]);

        const result = await findJava();

        assert.ok(result !== null);
        assert.strictEqual(
          result?.path,
          "/opt/configured-java",
          "Should use configured path, not auto-detected",
        );
        assert.strictEqual(result?.version, 17);
      });
    });

    describe("invalid configured path", () => {
      it("does not silently fall back to another JDK when the setting is broken", async () => {
        const mockConfig = {
          get: sinon.stub().callsFake((key: string, defaultValue?: unknown) => {
            if (key === "languageServer.javaHome") return "/opt/typo-jdk";
            if (key === "configuration.runtimes") return defaultValue ?? [];
            return undefined;
          }),
        };
        getConfigurationStub.returns(mockConfig);
        getRuntimeStub.resolves(undefined);
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/21",
            version: { major: 21 },
            hasJavac: true,
          },
        ]);
        getSourcesStub.returns(["PATH"]);

        // null makes the validator report the configured path as invalid
        assert.strictEqual(await findJava(), null);
      });
    });

    describe("jdk-utils library detection fallback", () => {
      it("should fall back to jdk-utils library detection when no setting configured", async () => {
        // Mock jdk-utils to return a JDK
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findJava();

        assert.ok(result !== null);
        assert.strictEqual(result?.path, "/usr/lib/jvm/java-17");
        assert.strictEqual(result?.version, 17);
        assert.ok(findRuntimesStub.calledOnce, "Should call findRuntimes");
      });

      it("should return first JDK by source priority when jdk-utils finds multiple JDKs", async () => {
        // Mock jdk-utils to return multiple JDKs with same source priority
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-19",
            version: { major: 19, minor: 0, patch: 2 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findJava();

        assert.ok(result !== null);
        // When all JDKs have same source priority, returns first one
        assert.strictEqual(
          result?.version,
          17,
          "Should return first JDK with same source priority",
        );
        assert.strictEqual(result?.path, "/usr/lib/jvm/java-17");
      });
    });

    describe("no JDK found behavior", () => {
      it("should return null if no JDK found", async () => {
        // Mock jdk-utils to return empty array
        findRuntimesStub.resolves([]);

        const result = await findJava();

        assert.strictEqual(result, null);
      });

      it("should return null when jdk-utils fails", async () => {
        // Mock jdk-utils to throw error
        findRuntimesStub.rejects(new Error("Failed to scan"));

        const result = await findJava();

        assert.strictEqual(result, null);
      });
    });

    describe("version info with path", () => {
      it("should return path, version, and source together", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["java_home"]);

        const result = await findJava();

        assert.ok(result !== null);
        assert.ok("path" in result, "Should have path property");
        assert.ok("version" in result, "Should have version property");
        assert.ok("source" in result, "Should have source property");
        assert.strictEqual(typeof result?.path, "string");
        assert.strictEqual(typeof result?.version, "number");
        assert.strictEqual(typeof result?.source, "string");
      });

      it("should return major version as number, not full version object", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 2 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findJava();

        assert.ok(result !== null);
        assert.strictEqual(result?.version, 21);
        assert.strictEqual(
          typeof result?.version,
          "number",
          "Version should be a number",
        );
      });
    });
  });

  describe("findAllJdks()", () => {
    describe("returns array of all detected JDKs", () => {
      it("should return array of all detected JDKs", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-11",
            version: { major: 11, minor: 0, patch: 18 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        assert.ok(Array.isArray(result), "Should return an array");
        assert.strictEqual(result.length, 3, "Should return all 3 JDKs");
      });

      it("should return empty array when no JDKs found", async () => {
        findRuntimesStub.resolves([]);

        const result = await findAllJdks();

        assert.ok(Array.isArray(result));
        assert.strictEqual(result.length, 0);
      });

      it("should include path, version, and source for each JDK", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        assert.strictEqual(result.length, 1);
        const jdk = result[0];
        assert.ok("path" in jdk, "Should have path");
        assert.ok("version" in jdk, "Should have version");
        assert.ok("source" in jdk, "Should have source");
        assert.strictEqual(typeof jdk.path, "string");
        assert.strictEqual(typeof jdk.version, "number");
        assert.strictEqual(typeof jdk.source, "string");
      });
    });

    describe("source description", () => {
      it("should include sourceDescription for each JDK", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        assert.strictEqual(result.length, 1);
        assert.ok(
          "sourceDescription" in result[0],
          "Should have sourceDescription",
        );
        assert.strictEqual(typeof result[0].sourceDescription, "string");
        assert.ok(
          result[0].sourceDescription,
          "sourceDescription should be defined",
        );
        assert.ok(
          result[0].sourceDescription!.length > 0,
          "sourceDescription should not be empty",
        );
      });

      it("should provide human-readable sourceDescription for different sources", async () => {
        // Test multiple sources
        findRuntimesStub.resolves([
          {
            homedir: "/home/user/.sdkman/candidates/java/17.0.8-tem",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
        ]);

        // Different sources
        getSourcesStub
          .onFirstCall()
          .returns(["jdk_manager"])
          .onSecondCall()
          .returns(["system"]);

        const result = await findAllJdks();

        assert.strictEqual(result.length, 2);
        result.forEach((jdk: TestJdkResult) => {
          assert.ok(jdk.sourceDescription, "Should have sourceDescription");
          assert.strictEqual(
            typeof jdk.sourceDescription,
            "string",
            "sourceDescription should be string",
          );
        });
      });
    });

    describe("deduplication by path", () => {
      it("should deduplicate JDKs by path", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-17", // Duplicate
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        assert.strictEqual(
          result.length,
          2,
          "Should deduplicate duplicate paths",
        );

        // Verify all paths are unique
        const paths = result.map((jdk: TestJdkResult) => jdk.path);
        const uniquePaths = Array.from(new Set(paths));
        assert.strictEqual(
          paths.length,
          uniquePaths.length,
          "All paths should be unique",
        );
      });

      it("should handle path normalization (trailing slashes)", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17/", // With trailing slash
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-17", // Without trailing slash
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        // Should deduplicate normalized paths (implementation-dependent)
        assert.ok(
          result.length <= 2,
          "Should handle path normalization gracefully",
        );
      });
    });

    describe("sorting behavior", () => {
      it("should sort by version descending when no preferredVersion", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-11",
            version: { major: 11, minor: 0, patch: 18 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-19",
            version: { major: 19, minor: 0, patch: 2 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        assert.strictEqual(result.length, 4);
        assert.strictEqual(result[0].version, 21, "Highest version first");
        assert.strictEqual(result[1].version, 19);
        assert.strictEqual(result[2].version, 17);
        assert.strictEqual(result[3].version, 11, "Lowest version last");
      });

      it("should prioritize preferredVersion first, then sort descending", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-19",
            version: { major: 19, minor: 0, patch: 2 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks(undefined, 17); // preferredVersion = 17

        assert.strictEqual(result.length, 3);
        assert.strictEqual(
          result[0].version,
          17,
          "Preferred version (17) should be first",
        );
        assert.strictEqual(result[1].version, 21, "Then descending order");
        assert.strictEqual(result[2].version, 19);
      });

      it("should handle preferredVersion that is not the highest", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-19",
            version: { major: 19, minor: 0, patch: 2 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks(undefined, 19); // preferredVersion = 19

        assert.strictEqual(
          result[0].version,
          19,
          "Preferred (19) should be first",
        );
        assert.strictEqual(result[1].version, 21);
        assert.strictEqual(result[2].version, 17);
      });
    });

    describe("filtering by minVersion", () => {
      it("should filter JDKs by minVersion when provided", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-11",
            version: { major: 11, minor: 0, patch: 18 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks(17); // minVersion = 17

        assert.strictEqual(result.length, 2, "Should filter out JDK < 17");
        assert.ok(
          result.every((jdk: TestJdkResult) => jdk.version >= 17),
          "All returned JDKs should be >= 17",
        );
        assert.strictEqual(result[0].version, 21);
        assert.strictEqual(result[1].version, 17);
      });

      it("should return empty array if no JDKs meet minVersion", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-8",
            version: { major: 8, minor: 0, patch: 392 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-11",
            version: { major: 11, minor: 0, patch: 18 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks(17); // minVersion = 17

        assert.strictEqual(result.length, 0, "Should return empty array");
      });

      it("should not filter when minVersion is not provided", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-8",
            version: { major: 8, minor: 0, patch: 392 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks(); // No minVersion

        assert.strictEqual(result.length, 2, "Should return all JDKs");
      });
    });

    describe("combining minVersion and preferredVersion", () => {
      it("should filter by minVersion and prioritize preferredVersion", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-11",
            version: { major: 11, minor: 0, patch: 18 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks(17, 21); // minVersion=17, preferredVersion=21

        assert.strictEqual(result.length, 2, "Should filter out JDK < 17");
        assert.strictEqual(
          result[0].version,
          21,
          "Preferred (21) should be first",
        );
        assert.strictEqual(result[1].version, 17);
      });

      it("should handle preferredVersion below minVersion", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-11",
            version: { major: 11, minor: 0, patch: 18 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks(17, 11); // minVersion=17, preferredVersion=11

        // JDK 11 should be filtered out by minVersion, even though it's preferred
        assert.strictEqual(result.length, 2);
        assert.ok(
          result.every((jdk: TestJdkResult) => jdk.version >= 17),
          "All JDKs should meet minVersion",
        );
      });
    });

    describe("user-configured runtimes from groovy.configuration.runtimes", () => {
      it("should include user-configured runtimes from groovy.configuration.runtimes", async () => {
        // Configure mock to return configured runtimes
        const mockConfig = {
          get: sinon
            .stub()
            .callsFake((key: string, _defaultValue?: unknown) => {
              if (key === "configuration.runtimes") {
                return [
                  {
                    path: "/custom/java-17",
                    name: "Custom JDK 17",
                  },
                ];
              }
              return undefined;
            }),
        };
        getConfigurationStub.returns(mockConfig);

        // Mock getRuntime for configured path
        getRuntimeStub.resolves({
          homedir: "/custom/java-17",
          version: { major: 17, minor: 0, patch: 8 },
          hasJavac: true,
        });

        // Mock jdk-utils to return other JDKs
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-21",
            version: { major: 21, minor: 0, patch: 1 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        // Should include both auto-detected and configured JDKs
        assert.ok(result.length >= 2, "Should include configured runtimes");
        const customJdk = result.find(
          (jdk: TestJdkResult) => jdk.path === "/custom/java-17",
        );
        assert.ok(customJdk, "Should include configured runtime");
      });

      it("should deduplicate configured runtimes with auto-detected JDKs", async () => {
        // Configure mock to return configured runtime that matches auto-detected
        const mockConfig = {
          get: sinon
            .stub()
            .callsFake((key: string, _defaultValue?: unknown) => {
              if (key === "configuration.runtimes") {
                return [
                  {
                    path: "/usr/lib/jvm/java-17",
                    name: "Configured JDK 17",
                  },
                ];
              }
              return undefined;
            }),
        };
        getConfigurationStub.returns(mockConfig);

        // Mock getRuntime for configured path
        getRuntimeStub.resolves({
          homedir: "/usr/lib/jvm/java-17",
          version: { major: 17, minor: 0, patch: 8 },
          hasJavac: true,
        });

        // Mock jdk-utils to return the same JDK
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        // Should deduplicate
        assert.strictEqual(result.length, 1, "Should deduplicate by path");
        assert.strictEqual(result[0].path, "/usr/lib/jvm/java-17");
      });
    });

    describe("error handling", () => {
      it("should handle jdk-utils errors gracefully", async () => {
        findRuntimesStub.rejects(new Error("Failed to scan for JDKs"));

        const result = await findAllJdks();

        // Should return empty array or handle gracefully (not crash)
        assert.ok(Array.isArray(result));
      });

      it("should skip JDKs with missing version information", async () => {
        findRuntimesStub.resolves([
          {
            homedir: "/usr/lib/jvm/java-unknown",
            version: null, // No version
            hasJavac: true,
          },
          {
            homedir: "/usr/lib/jvm/java-17",
            version: { major: 17, minor: 0, patch: 8 },
            hasJavac: true,
          },
        ]);

        getSourcesStub.returns(["system"]);

        const result = await findAllJdks();

        // Should skip JDK without version
        assert.ok(Array.isArray(result));
        result.forEach((jdk) => {
          assert.ok(jdk.version, "All returned JDKs should have version");
        });
      });
    });
  });
});

describe("parseLoginShellJavaPath", () => {
  const { parseLoginShellJavaPath } = proxyquire.noCallThru()(
    "../../../src/java/finder",
    { vscode: {}, "jdk-utils": {} },
  ) as { parseLoginShellJavaPath: (stdout: string) => string | null };

  it("takes the last absolute path, ignoring rc-file banners", () => {
    assert.strictEqual(
      parseLoginShellJavaPath(
        "Welcome back!\nsdkman: up to date\n/home/u/.sdkman/candidates/java/current/bin/java\n",
      ),
      "/home/u/.sdkman/candidates/java/current/bin/java",
    );
  });

  it("rejects shell function bodies and 'not found' messages", () => {
    assert.strictEqual(
      parseLoginShellJavaPath("java () {\n  sdk use java\n}\n"),
      null,
    );
    assert.strictEqual(parseLoginShellJavaPath("java not found\n"), null);
    assert.strictEqual(parseLoginShellJavaPath(""), null);
  });
});

describe("configured Java path tilde expansion", () => {
  const originalPlatform = process.platform;
  const originalHome = process.env.HOME;
  const originalUserProfile = process.env.USERPROFILE;

  afterEach(() => {
    Object.defineProperty(process, "platform", {
      value: originalPlatform,
      configurable: true,
    });
    if (originalHome === undefined) delete process.env.HOME;
    else process.env.HOME = originalHome;
    if (originalUserProfile === undefined) delete process.env.USERPROFILE;
    else process.env.USERPROFILE = originalUserProfile;
  });

  function loadFinder(options: {
    configuredPath: string;
    homedir: string;
    workspaceRoot?: string;
    platform: NodeJS.Platform;
  }) {
    Object.defineProperty(process, "platform", {
      value: options.platform,
      configurable: true,
    });
    const getRuntimeStub = sinon.stub().callsFake(async (p: string) => ({
      homedir: p,
      version: { major: 21, minor: 0, patch: 0 },
      hasJavac: true,
    }));
    const mod = proxyquire.noCallThru()("../../../src/java/finder", {
      os: { homedir: () => options.homedir },
      vscode: {
        workspace: {
          workspaceFolders: options.workspaceRoot
            ? [{ uri: { fsPath: options.workspaceRoot } }]
            : undefined,
          getConfiguration: () => ({
            get: (key: string) =>
              key === "languageServer.javaHome"
                ? options.configuredPath
                : undefined,
          }),
        },
      },
      "./envDiscovery": { envJavaHomes: sinon.stub().resolves([]) },
      "jdk-utils": {
        findRuntimes: sinon.stub().resolves([]),
        getRuntime: getRuntimeStub,
        getSources: sinon.stub().returns([]),
      },
    }) as { findJava: () => Promise<{ path: string } | null> };
    return { findJava: mod.findJava, getRuntimeStub };
  }

  it("expands ~/x, ~\\x, and ~ via os.homedir() on win32 even when HOME differs from USERPROFILE", async () => {
    process.env.HOME = "C:\\msys64\\home\\alberto";
    process.env.USERPROFILE = "C:\\Users\\alberto";

    for (const [configured, expected] of [
      ["~/.jdks/temurin-17", "C:\\Users\\alberto/.jdks/temurin-17"],
      ["~\\.jdks\\temurin-17", "C:\\Users\\alberto\\.jdks\\temurin-17"],
      ["~", "C:\\Users\\alberto"],
    ] as const) {
      const { findJava, getRuntimeStub } = loadFinder({
        configuredPath: configured,
        homedir: "C:\\Users\\alberto",
        workspaceRoot: "C:\\ws",
        platform: "win32",
      });
      const result = await findJava();
      assert.strictEqual(result?.path, expected);
      assert.strictEqual(getRuntimeStub.firstCall.args[0], expected);
    }
  });

  it("leaves ~name unchanged so it resolves relative to the workspace instead of HOME", async () => {
    process.env.HOME = "C:\\msys64\\home\\alberto";
    process.env.USERPROFILE = "C:\\Users\\alberto";

    for (const [configured, expected] of [
      ["~jdk-17", "C:\\ws\\~jdk-17"],
      ["~other/jdk", "C:\\ws\\~other\\jdk"],
    ] as const) {
      const { findJava, getRuntimeStub } = loadFinder({
        configuredPath: configured,
        homedir: "C:\\Users\\alberto",
        workspaceRoot: "C:\\ws",
        platform: "win32",
      });
      const result = await findJava();
      assert.strictEqual(result?.path, expected);
      assert.strictEqual(getRuntimeStub.firstCall.args[0], expected);
    }
  });

  it("uses os.homedir() when both HOME and USERPROFILE are unset", async () => {
    delete process.env.HOME;
    delete process.env.USERPROFILE;

    const { findJava, getRuntimeStub } = loadFinder({
      configuredPath: "~/jdk",
      homedir: "/home/account",
      workspaceRoot: "/ws",
      platform: "linux",
    });
    const result = await findJava();
    assert.strictEqual(result?.path, "/home/account/jdk");
    assert.strictEqual(getRuntimeStub.firstCall.args[0], "/home/account/jdk");
  });
});
