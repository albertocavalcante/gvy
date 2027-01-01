// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as os from "os";
import * as path from "path";
import proxyquire from "proxyquire";

type Client = typeof import("../../../src/server/client");

describe("server settings map", () => {
  let configured: Record<string, unknown>;
  let folders: { uri: { fsPath: string } }[] | undefined;
  let client: Client;

  beforeEach(() => {
    configured = {};
    folders = undefined;
    client = proxyquire.noCallThru()("../../../src/server/client", {
      vscode: {
        workspace: {
          get workspaceFolders() {
            return folders;
          },
          getConfiguration: () => ({
            get: (key: string, fallback?: unknown) =>
              configured[key] ?? fallback,
          }),
        },
      },
      "vscode-languageclient/node": {},
      "../java/validator": {},
      "../ui/statusBar": {},
      "../configuration/settings": {},
      "../services/ServerResolver": {},
    });
  });

  it("does not forward retired groovy.languageServer.engine setting", () => {
    configured["languageServer.engine"] = "core";
    const settings = client.buildServerSettingsMap();
    assert.strictEqual("groovy.languageServer.engine" in settings, false);
  });

  it("sends the contributed default compilation cache limit", () => {
    assert.strictEqual(
      client.buildServerSettingsMap()["groovy.compilation.cacheMaxEntries"],
      300,
    );
  });

  it("reads the current compilation cache limit for startup and changes", () => {
    configured["compilation.cacheMaxEntries"] = 42;
    assert.strictEqual(
      client.buildServerSettingsMap()["groovy.compilation.cacheMaxEntries"],
      42,
    );

    configured["compilation.cacheMaxEntries"] = 12;
    assert.strictEqual(
      client.buildServerSettingsMap()["groovy.compilation.cacheMaxEntries"],
      12,
    );
  });

  it("forwards Gradle target classpaths, off unless the user enables them", () => {
    assert.strictEqual(
      client.buildServerSettingsMap()["groovy.gradle.targetClasspaths.enabled"],
      false,
    );

    configured["gradle.targetClasspaths.enabled"] = true;
    assert.strictEqual(
      client.buildServerSettingsMap()["groovy.gradle.targetClasspaths.enabled"],
      true,
    );
  });

  it("forwards the Gradle daemon idle timeout, ten minutes by default", () => {
    assert.strictEqual(
      client.buildServerSettingsMap()[
        "groovy.gradle.daemon.idleTimeoutMinutes"
      ],
      10,
    );

    configured["gradle.daemon.idleTimeoutMinutes"] = 3;
    assert.strictEqual(
      client.buildServerSettingsMap()[
        "groovy.gradle.daemon.idleTimeoutMinutes"
      ],
      3,
    );
  });

  it("forwards all 19 server-consumed groovy.hover.* settings with contributed defaults and user overrides", () => {
    const defaults = client.buildServerSettingsMap();
    const expectedDefaults: Record<string, unknown> = {
      "groovy.hover.enabled": true,
      "groovy.hover.showFullyQualifiedNames": "breadcrumb",
      "groovy.hover.showModifiers": "minimal",
      "groovy.hover.showAnnotations": true,
      "groovy.hover.showInferredTypes": true,
      "groovy.hover.showOverloadCount": true,
      "groovy.hover.maxSubstitutionLength": 28,
      "groovy.hover.evaluateConstants": true,
      "groovy.hover.showAstTransformDetails": true,
      "groovy.hover.literals": "contextual",
      "groovy.hover.maxDocumentationLines": 6,
      "groovy.hover.themeColors.enable": true,
      "groovy.hover.actions.enable": true,
      "groovy.hover.actions.run.enable": true,
      "groovy.hover.actions.gotoTypeDef.enable": true,
      "groovy.hover.actions.superMethod.enable": true,
      "groovy.hover.actions.implementations.enable": true,
      "groovy.hover.actions.references.enable": true,
      "groovy.hover.actions.showAst.enable": false,
    };
    assert.strictEqual(Object.keys(expectedDefaults).length, 19);
    for (const [key, value] of Object.entries(expectedDefaults)) {
      assert.strictEqual(defaults[key], value, `default mismatch for ${key}`);
    }
    // Client-only selectionRange setting must not be forwarded to the server.
    assert.strictEqual("groovy.hover.selectionRange.enable" in defaults, false);

    const overrides: Record<string, unknown> = {
      "hover.enabled": false,
      "hover.showFullyQualifiedNames": "always",
      "hover.showModifiers": "all",
      "hover.showAnnotations": false,
      "hover.showInferredTypes": false,
      "hover.showOverloadCount": false,
      "hover.maxSubstitutionLength": 64,
      "hover.evaluateConstants": false,
      "hover.showAstTransformDetails": false,
      "hover.literals": "all",
      "hover.maxDocumentationLines": 12,
      "hover.themeColors.enable": false,
      "hover.actions.enable": false,
      "hover.actions.run.enable": false,
      "hover.actions.gotoTypeDef.enable": false,
      "hover.actions.superMethod.enable": false,
      "hover.actions.implementations.enable": false,
      "hover.actions.references.enable": false,
      "hover.actions.showAst.enable": true,
    };
    Object.assign(configured, overrides);
    const overridden = client.buildServerSettingsMap();
    for (const [key, value] of Object.entries(overrides)) {
      assert.strictEqual(
        overridden[`groovy.${key}`],
        value,
        `override mismatch for groovy.${key}`,
      );
    }
  });

  it("does not forward retired groovy.repl.* settings", () => {
    configured["repl.enabled"] = true;
    configured["repl.maxSessions"] = 5;
    configured["repl.sessionTimeoutMinutes"] = 30;
    const settings = client.buildServerSettingsMap();
    assert.strictEqual("groovy.repl.enabled" in settings, false);
    assert.strictEqual("groovy.repl.maxSessions" in settings, false);
    assert.strictEqual("groovy.repl.sessionTimeoutMinutes" in settings, false);
  });

  describe("path-valued settings", () => {
    const root = path.resolve("/ws");
    beforeEach(() => {
      folders = [{ uri: { fsPath: root } }];
    });

    it("forwards what the server resolves itself unchanged", () => {
      configured["codenarc.propertiesFile"] = "file:///etc/codenarc.properties";
      configured["jenkins.pluginsTxtPath"] = "ci/plugins.txt";
      const settings = client.buildServerSettingsMap();
      assert.strictEqual(
        settings["groovy.codenarc.propertiesFile"],
        "file:///etc/codenarc.properties",
      );
      assert.strictEqual(settings["jenkins.pluginsTxtPath"], "ci/plugins.txt");
    });

    it("sends explicit null for cleared codenarc.propertiesFile and jenkins.pluginsTxtPath", () => {
      const unset = client.buildServerSettingsMap();
      assert.strictEqual(unset["groovy.codenarc.propertiesFile"], null);
      assert.strictEqual(unset["jenkins.pluginsTxtPath"], null);

      configured["codenarc.propertiesFile"] = "custom.properties";
      configured["jenkins.pluginsTxtPath"] = "ci/plugins.txt";
      const set = client.buildServerSettingsMap();
      assert.strictEqual(
        set["groovy.codenarc.propertiesFile"],
        "custom.properties",
      );
      assert.strictEqual(set["jenkins.pluginsTxtPath"], "ci/plugins.txt");

      configured["codenarc.propertiesFile"] = "";
      configured["jenkins.pluginsTxtPath"] = "";
      const empty = client.buildServerSettingsMap();
      assert.strictEqual(empty["groovy.codenarc.propertiesFile"], null);
      assert.strictEqual(empty["jenkins.pluginsTxtPath"], null);

      configured["codenarc.propertiesFile"] = "   ";
      configured["jenkins.pluginsTxtPath"] = "   ";
      const whitespace = client.buildServerSettingsMap();
      assert.strictEqual(whitespace["groovy.codenarc.propertiesFile"], null);
      assert.strictEqual(whitespace["jenkins.pluginsTxtPath"], null);
    });

    it("resolves what the server would open relative to its own directory", () => {
      configured["jenkins.gdslPaths"] = [
        "gdsl/a.gdsl",
        "file:///x/b.gdsl",
        path.resolve("/abs/c.gdsl"),
      ];
      configured["jenkins.sharedLibraries"] = [
        { name: "lib", jar: "libs/a.jar", sourcesJar: "libs/a-sources.jar" },
      ];
      configured["java.home"] = "jdks/17";
      const settings = client.buildServerSettingsMap();
      assert.deepStrictEqual(settings["jenkins.gdslPaths"], [
        `${root.replace(/\\/g, "/")}/gdsl/a.gdsl`,
        "file:///x/b.gdsl",
        path.resolve("/abs/c.gdsl"),
      ]);
      assert.deepStrictEqual(settings["jenkins.sharedLibraries"], [
        {
          name: "lib",
          jar: path.resolve(root, "libs/a.jar"),
          sourcesJar: path.resolve(root, "libs/a-sources.jar"),
        },
      ]);
      assert.strictEqual(
        settings["groovy.java.home"],
        path.resolve(root, "jdks/17"),
      );
    });

    it("keeps an unresolvable library entry for the server to report", () => {
      folders = undefined;
      const warn = console.warn;
      console.warn = () => {};
      try {
        configured["jenkins.sharedLibraries"] = [
          { name: "lib", jar: "libs/a.jar" },
        ];
        configured["java.home"] = "jdks/17";
        const settings = client.buildServerSettingsMap();
        assert.deepStrictEqual(settings["jenkins.sharedLibraries"], [
          { name: "lib", jar: "libs/a.jar" },
        ]);
        assert.strictEqual(settings["groovy.java.home"], undefined);
      } finally {
        console.warn = warn;
      }
    });

    it("forwards groovy.project.javaHome as groovy.java.home and falls back to deprecated groovy.java.home", () => {
      configured["project.javaHome"] = path.resolve("/jdks/project-17");
      configured["java.home"] = path.resolve("/jdks/legacy-17");
      assert.strictEqual(
        client.buildServerSettingsMap()["groovy.java.home"],
        path.resolve("/jdks/project-17"),
      );

      configured["project.javaHome"] = "   ";
      assert.strictEqual(
        client.buildServerSettingsMap()["groovy.java.home"],
        path.resolve("/jdks/legacy-17"),
      );

      configured["project.javaHome"] = undefined;
      assert.strictEqual(
        client.buildServerSettingsMap()["groovy.java.home"],
        path.resolve("/jdks/legacy-17"),
      );
    });

    it("does not forward groovy.languageServer.javaHome as groovy.java.home", () => {
      configured["languageServer.javaHome"] = path.resolve("/jdks/ls-21");
      assert.strictEqual(
        client.buildServerSettingsMap()["groovy.java.home"],
        undefined,
      );
    });

    it("expands leading tilde consistently for forwarded java home", () => {
      const home = os.homedir();
      configured["project.javaHome"] = "~/.jdks/temurin-17";
      assert.strictEqual(
        client.buildServerSettingsMap()["groovy.java.home"],
        `${home}/.jdks/temurin-17`,
      );

      configured["project.javaHome"] = "~";
      assert.strictEqual(
        client.buildServerSettingsMap()["groovy.java.home"],
        home,
      );

      configured["project.javaHome"] = "~other/jdk";
      assert.strictEqual(
        client.buildServerSettingsMap()["groovy.java.home"],
        path.resolve(root, "~other/jdk"),
      );
    });
  });
});
