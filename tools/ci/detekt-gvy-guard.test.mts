// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

// Keeps gvy's own detekt rules on wherever they apply (#2420, #2474). Reading the tracked files, it fails when:
//
// - `build:` in tools/lint/detekt.yml holds anything but `maxIssues: 0` and `excludeCorrectable: false`;
// - the gvy rule set is inactive or has a set-wide key, or a gvy rule block holds a line other than `active`,
//   `excludes`, a single-quoted entry or a comment;
// - VolatileProperty excludes anything; JdkAtomics excludes anything but tests, :common:concurrent and the modules
//   published on their own, which must be exactly the modules that apply a publishing plugin, directly or through
//   `apply(from = ...)`; StdlibAtomics excludes anything but :common:concurrent; RegexInFunctionBody excludes anything
//   but tests, benchmarks and its #2420 migration modules, a list that only shrinks; or one of the four is inactive;
// - tools/detekt-rules' own config/config.yml, which detekt adds to its defaults, holds anything but the gvy rule set
//   with `active: true` for it and each rule;
// - TestFunctionReturnType, CoroutineTestBody (#2507) or ClassHierarchyCopy (#2390) is inactive or excludes anything;
// - a tracked detekt baseline holds a finding of a gvy rule;
// - a .kt or .kts file under src/, resources included, suppresses VolatileProperty, JdkAtomics, StdlibAtomics,
//   TestFunctionReturnType, CoroutineTestBody, ClassHierarchyCopy, the gvy rule set or all rules outside
//   sanctionedSuppressions, which lists each sanctioned site with its reason;
// - a *.gradle.kts other than the root build, outside resources, names detekt in code, or in a string that is a
//   detekt task name or path or a name in detekt's package, for anything but a libs.detekt.* dependency outside the
//   `detekt` configuration or the multiplatform `detekt.source` override;
// - a rule's excludes use a style the loose reader cannot read, or a built-in rule excludes a pattern reaching a test
//   source set other than `test` that detekt's default does not exempt it from; or main code sits in a folder named
//   like a test source set.
//
// It does not see the root build.gradle.kts, which configures detekt for every module; Kotlin build logic in .kt files
// (buildSrc, included builds, convention plugins; gvy has none); Gradle code that reaches detekt without naming it or
// unhooks `lint` from it; Groovy and init scripts, gradle.properties and flags such as `-x detekt`; RegexInFunctionBody
// suppressions, which need only a comment; a suppression by a rule ID alias (guardedSuppression writes the IDs
// out); or a test-set exclude that matches none of the representative or tracked test paths. Kotlin outside
// src/main and src/test, such as tests/e2e, is not linted unless its module sets detekt.source (#2480). Every git call
// runs without the variables that point git at another repository, index, work tree or object store.

import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { devNull, tmpdir } from 'node:os';
import { join, posix } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  appliedScripts, detektOverrides, fileScopedSuppressions, git, gitEnv, gitFiles, gvyRuleConfig, gvyRuleSetKeys,
  inResources, missingRule, moduleDetektSource, publishes, reachingPatterns, ruleExcludes, sourceSet, suppressions,
  topLevelBlock, topLevelKeys, unmatched, type GvyRuleConfig,
} from './detekt-gvy-guard.mts';

const root = fileURLToPath(new URL('../..', import.meta.url));
// Tests, the facade and modules published on their own keep the JDK atomics for good (see tools/lint/detekt.yml).
const jdkAtomicsPermanent = [
  '**/src/test/**', '**/src/jvmTest/**', '**/src/commonTest/**', '**/src/jmh/**',
  '**/common/concurrent/src/**', '**/bsp/bsp-core/src/**', '**/bsp/maven-bsp/src/**', '**/parser/core/src/**',
];
// Only the facade opts into the experimental stdlib atomics; tests elsewhere do not need them either.
const stdlibAtomicsPermanent = ['**/common/concurrent/src/**'];
// GroovyCompilerImport keeps bundled Groovy compiler references inside the designated adapter modules
// (:parser:native, :semantics-native) and tests/benchmarks (#2880, #2881).
const groovyCompilerImportPermanent = [
  '**/src/test/**', '**/src/jvmTest/**', '**/src/commonTest/**', '**/src/jmh/**',
  '**/parser/native/src/**', '**/semantics/native/src/**',
];
// NotNullAssertion enforces no `!!` in production code where built-in UnsafeCallOnNullableType cannot run (#2409).
const notNullAssertionPermanent = ['**/src/test/**', '**/src/commonTest/**', '**/src/jvmTest/**', '**/src/jmh/**'];
// ImplicitPlatformCharset and RunBlockingInProduction guard all production source sets (#2409, #2474).
const implicitPlatformCharsetPermanent = [
  '**/src/test/**', '**/src/commonTest/**', '**/src/jvmTest/**', '**/src/jmh/**',
];
const runBlockingInProductionPermanent = [
  '**/src/test/**', '**/src/commonTest/**', '**/src/jvmTest/**', '**/src/jmh/**',
];
// SwallowedCancellationInSuspend, UnclosedDirectoryStream, and GlobalScopeUsage guard all production source sets
// (#2409, #2474).
const swallowedCancellationPermanent = [
  '**/src/test/**', '**/src/commonTest/**', '**/src/jvmTest/**', '**/src/jmh/**',
];
const unclosedDirectoryStreamPermanent = [
  '**/src/test/**', '**/src/commonTest/**', '**/src/jvmTest/**', '**/src/jmh/**',
];
const globalScopeUsagePermanent = [
  '**/src/test/**', '**/src/commonTest/**', '**/src/jvmTest/**', '**/src/jmh/**',
];
const hoverBoundaryPermanent = [
  '**/src/test/**', '**/src/commonTest/**', '**/src/jvmTest/**', '**/src/jmh/**',
];
// Ratchet ceilings for existing GroovyCompilerImport baseline entries per module (#2880, #2881). Counts may only
// shrink; when a module reaches 0, drop its entry here so it can never regress.
const groovyCompilerImportBaselineCeilings: Record<string, number> = {
  'diagnostics/api/detekt-baseline.xml': 1,
  'diagnostics/codenarc/detekt-baseline.xml': 44,
  'dsl/gdsl/detekt-baseline.xml': 19,
  'ext/junit/detekt-baseline.xml': 5,
  'ext/spock/detekt-baseline.xml': 38,
  'ext/testing/detekt-baseline.xml': 7,
  'fmt/detekt-baseline.xml': 5,
  // Ratcheted after removing stale baseline imports in DependencyGraph, DocumentHighlightProvider (#3401),
  // WorkspaceCompiler, retiring gls/engine (NativeParserAdapter), retiring SemanticTypeResolver, and PR 2 hover
  // renderer cleanup (#3491).
  'gls/detekt-baseline.xml': 644,
  'indexer/core/detekt-baseline.xml': 8,
  'jenkins/detekt-baseline.xml': 15,
  'parser/api/detekt-baseline.xml': 35,
  'parser/core/detekt-baseline.xml': 108,
  'repl/detekt-baseline.xml': 1,
  'semantics/core/detekt-baseline.xml': 136,
  'test-utils/detekt-baseline.xml': 2,
};
// RegexInFunctionBody exempts test and benchmark sources for good. The modules after them are #2420's migration list,
// which only shrinks: the pull request that hoists a module's regexes drops its line here and in tools/lint/detekt.yml.
const regexPermanent = ['**/src/test/**', '**/src/commonTest/**', '**/src/jvmTest/**', '**/src/jmh/**'];
const regexMigration: string[] = [];
// The rules whose findings no tracked detekt baseline may hold.
const unbaselined = [
  'VolatileProperty', 'JdkAtomics', 'StdlibAtomics', 'RegexInFunctionBody', 'TestFunctionReturnType',
  'CoroutineTestBody', 'ClassHierarchyCopy', 'NotNullAssertion', 'TestTautology',
  'ImplicitPlatformCharset', 'RunBlockingInProduction', 'SwallowedCancellationInSuspend',
  'UnclosedDirectoryStream', 'GlobalScopeUsage', 'HoverBoundary',
];
// Guard concurrency (#2474), test function (#2507) and hierarchy (#2390) rules against these suppression IDs:
// the rule ID, alone or after the rule set's ID, the rule set's ID itself, or all rules. Case is ignored, which covers
// detekt's `ALL` and `All`. The rule IDs are written out: none of these rules has an alias today, and a rule that
// gains one (an `aliases` override in its class) or a new guarded rule must be added here, or its suppression
// goes unseen.
const guardedRules = [
  ...unbaselined.filter(rule => rule !== 'RegexInFunctionBody'),
  'GroovyCompilerImport',
];
const guardedSuppression = new RegExp(`^(?:all|gvy|(?:gvy[.:])?(?:${guardedRules.join('|')}))$`, 'i');
// Every sanctioned suppression of that kind in tracked Kotlin, one entry per site, as { path, id, reason }. The
// accepted reasons are, for a concurrency rule, a field that an Atomic*FieldUpdater updates and a measured hot path,
// for TestFunctionReturnType a base-class contract that must return a value, and for RunBlockingInProduction an
// intentional synchronous entrypoint or boundary; CoroutineTestBody has none (tools/detekt-rules/README.md). Each
// entry says which.
const sanctionedSuppressions = [
  {
    path: 'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/CheckCommand.kt',
    id: 'RunBlockingInProduction',
    reason: 'Clikt CLI command entrypoint bridges synchronous main thread into suspend file diagnostics',
  },
  {
    path: 'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/jenkins/ExtractCommand.kt',
    id: 'RunBlockingInProduction',
    reason: 'Clikt CLI command entrypoint bridges synchronous main thread into suspend plugin download',
  },
  {
    path: 'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/documentation/JenkinsDocProvider.kt',
    id: 'RunBlockingInProduction',
    reason: 'Synchronous PluggableDocProvider.generateDoc contract bridging into JenkinsPluginManager.resolveStepMetadata',
  },
  {
    path: 'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/GroovyGdkProvider.kt',
    id: 'RunBlockingInProduction',
    reason: 'One-time lazy initialization of GroovySourceResolver before GDK index construction',
  },
  {
    path: 'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/ProjectStartupManager.kt',
    id: 'RunBlockingInProduction',
    reason: 'Synchronous startup phase initializes project strategies and collects async init jobs before resolution',
  },
];

// The rules that detekt 1.23.8's default config excludes from every test source set, `**/test/**`, `**/commonTest/**`,
// `**/jvmTest/**` and the Android, JS and iOS ones alike. Only these may exclude a multiplatform test set here.
const defaultTestLenient = [
  'KDocReferencesNonPublicProperty', 'UndocumentedPublicClass', 'UndocumentedPublicFunction',
  'UndocumentedPublicProperty', 'StringLiteralDuplication', 'TooManyFunctions', 'InstanceOfCheckForException',
  'ThrowingExceptionsWithoutMessageOrCause', 'TooGenericExceptionCaught', 'FunctionNaming', 'ForEachOnRange',
  'SpreadOperator', 'LateinitUsage', 'UnsafeCallOnNullableType', 'MagicNumber',
];

// Test sets in detekt 1.23.8's defaults, plus names covered by the previous guard and any test sets tracked today.
const otherTestSets = [
  'androidTest', 'commonTest', 'jvmTest', 'androidUnitTest', 'androidInstrumentedTest', 'jsTest', 'iosTest',
  'CommonTest', 'testFixtures', 'test-utils', '_test',
];

function otherTestPaths(files: readonly string[]): string[] {
  const sets = new Set([...otherTestSets, ...testSourceSets(files).filter(set => set !== 'test')]);
  const directories = [...sets].map(set => `module/src/${set}/kotlin`);
  directories.push(
    'tests/e2e/kotlin', 'ext/testing/kotlin',
    'tests/e2e/src/testFixtures/kotlin', 'ext/testing/src/testFixtures/kotlin',
  );
  const roots = directories.flatMap(dir => [dir, `${dir}/pkg`]);
  const samples = roots.flatMap(dir => [`${dir}/Sample.kt`, `${dir}/SampleTest.kt`, `${dir}/sample.kts`]);
  const testFiles = files.filter(path => {
    const set = sourceSet(path);
    return /\.kts?$/.test(path) && set !== undefined && sets.has(set);
  });
  // A neutral absolute root makes the CI policy independent of the checkout's enclosing folder names.
  return [...samples, ...testFiles].map(path => posix.join('/repo', path));
}

// The environment for git calls on a scratch repository: no global or system config, so the user's settings (hooks,
// signing, templates) cannot reach it. The real checkout keeps them, since CI may need safe.directory from there.
const hermetic: NodeJS.ProcessEnv = { ...process.env, GIT_CONFIG_GLOBAL: devNull, GIT_CONFIG_NOSYSTEM: '1' };

let trackedCache: string[] | undefined;
/** The tracked files of this checkout, listed once. */
const tracked = (): string[] => (trackedCache ??= gitFiles(root));
const read = (path: string): string => readFileSync(join(root, path), 'utf8');

/** Every tracked detekt baseline: any project's `detekt-baseline.xml`, and variants like `detekt-baseline-main.xml`. */
const trackedBaselines = (files: readonly string[] = tracked()): string[] =>
  files.filter(path => /(?:^|\/)detekt-baseline(?:-[^/]+)?\.xml$/.test(path));

const detektConfig = (): string => read('tools/lint/detekt.yml');

/** The active `gvy > <rule>` block of [config], tools/lint/detekt.yml by default. */
function configured(rule: string, config = detektConfig()): GvyRuleConfig {
  const block = gvyRuleConfig(config, rule);
  assert.ok(block, missingRule(config, rule));
  assert.equal(block.active, true, `${rule} must stay active, with \`    active: true\` in its block`);
  return block;
}

/** The test source sets of tracked Kotlin, such as `test`, `commonTest` and `jvmTest`. */
function testSourceSets(files: readonly string[] = tracked()): string[] {
  const sets = files.filter(path => path.endsWith('.kt')).map(sourceSet);
  return [...new Set(sets.filter((set): set is string => set !== undefined && /^(?:t|.+T)est$/.test(set)))].sort();
}

test('the configuration reader takes only the gvy VolatileProperty block and rejects other YAML styles', () => {
  const config = [
    'gvy:',
    '  RegexInFunctionBody:',
    '    excludes:',
    "    - '**/other/src/**'",
    '  VolatileProperty:',
    '    active: true',
    '    excludes:',
    '    # A comment between entries.',
    "    - '**/first/src/**'",
    '  # A comment at another indentation does not end the block.',
    '# Nor does one at the first column.',
    "    - '**/second/module/src/**'",
    'naming:',
    "    - '**/not-an-exclude/src/**'",
  ].join('\n');
  const expected = { active: true, excludes: ['**/first/src/**', '**/second/module/src/**'] };
  assert.deepEqual(gvyRuleConfig(config, 'VolatileProperty'), expected);
  assert.deepEqual(gvyRuleConfig(config.replaceAll('\n', '\r\n'), 'VolatileProperty'), expected);
  assert.equal(gvyRuleConfig('style:\n  VolatileProperty:\n    active: true\n', 'VolatileProperty'), null);
  assert.equal(gvyRuleConfig('gvy:\n  RegexInFunctionBody:\n    active: true\n', 'VolatileProperty'), null);
  const otherStyles = [
    '    - "**/fmt/src/**"',
    "    - '**/fmt/src/**' # note",
    "      - '**/fmt/src/**'",
    "    excludes: ['**/fmt/src/**']",
    '    includes:',
  ];
  for (const line of otherStyles) {
    const block = `gvy:\n  VolatileProperty:\n    active: true\n${line}\n`;
    assert.throws(() => gvyRuleConfig(block, 'VolatileProperty'), /Unexpected/, line);
  }
});

test('the configuration reader ignores trailing spaces and names the forms it accepts', () => {
  const trailing = "gvy: \n  JdkAtomics: \n    active: true \n    excludes: \n    - '**/first/src/**' \n";
  assert.deepEqual(gvyRuleConfig(trailing, 'JdkAtomics'), { active: true, excludes: ['**/first/src/**'] });
  const severity = 'gvy:\n  JdkAtomics:\n    active: true\n    severity: error\n';
  assert.throws(() => gvyRuleConfig(severity, 'JdkAtomics'), error => {
    assert.ok(error instanceof Error);
    assert.match(error.message, /Unexpected line 4 in gvy > JdkAtomics: `    severity: error`/);
    assert.match(error.message, /reads only `    active: true` or `false`, `    excludes:`, `    - '<pattern>'`/);
    return true;
  });
});

test('a missing rule block says what was found and the form the guard reads', () => {
  const spaced = 'style:\n  JdkAtomics:\n    active: true\ngvy:\n  JdkAtomics :\n    active: true\n';
  assert.throws(() => configured('JdkAtomics', spaced), error => {
    assert.ok(error instanceof Error);
    assert.match(error.message, /read only from a line that is exactly `  JdkAtomics:`/);
    assert.match(error.message, /line 2, under `style:`: `  JdkAtomics:`; line 5, under `gvy:`: `  JdkAtomics :`/);
    return true;
  });
  assert.throws(() => configured('JdkAtomics', 'gvy:\n  active: true\n'), /No line names JdkAtomics as a key/);
});

test('VolatileProperty is active and excludes nothing', () => {
  const { excludes } = configured('VolatileProperty');
  assert.deepEqual(excludes, [], 'suppress a sanctioned @Volatile at its site, with a reason (#2474)');
});

test('ClassHierarchyCopy is active and excludes nothing', () => {
  assert.deepEqual(configured('ClassHierarchyCopy').excludes, [], 'use the shared hierarchy helpers (#2390)');
});

test('GroovyCompilerImport is active and excludes only test/benchmark sources and adapter modules', () => {
  const { excludes } = configured('GroovyCompilerImport');
  const message = 'GroovyCompilerImport excludes only tests, benchmarks, :parser:native and :semantics-native. ' +
    'Route new code through :parser:api instead of widening excludes (#2880, #2881)';
  assert.deepEqual([...excludes].sort(), [...groovyCompilerImportPermanent].sort(), message);
  for (const permanent of groovyCompilerImportPermanent) {
    const module = permanent.match(/^\*\*\/(.+)\/src\/\*\*$/)?.[1];
    if (module) assert.ok(existsSync(join(root, module, 'src')), `${permanent} names no module`);
  }
});

test('GroovyCompilerImport baseline entries only ratchet down and never appear in clean modules', () => {
  const finding = /<ID>GroovyCompilerImport:[^<]*<\/ID>/g;
  const baselines = new Set(trackedBaselines());
  for (const [baseline, ceiling] of Object.entries(groovyCompilerImportBaselineCeilings)) {
    assert.ok(
      baselines.has(baseline),
      `${baseline} is no longer tracked; drop it from groovyCompilerImportBaselineCeilings (#2880, #2881)`,
    );
    const count = (read(baseline).match(finding) ?? []).length;
    assert.ok(
      count <= ceiling,
      `${baseline} has ${count} GroovyCompilerImport baseline entries, exceeding ratchet ceiling ${ceiling}. ` +
        'Do not add Groovy compiler imports outside :parser:native and :semantics-native (#2880, #2881)',
    );
  }
  for (const baseline of baselines) {
    if (baseline in groovyCompilerImportBaselineCeilings) continue;
    const ids = read(baseline).match(finding) ?? [];
    assert.deepEqual(
      ids,
      [],
      `${baseline} is a clean module and must not gain GroovyCompilerImport baseline entries (#2880, #2881)`,
    );
  }
});

for (const rule of ['TestFunctionReturnType', 'CoroutineTestBody', 'TestTautology']) {
  test(`${rule} is active and excludes nothing`, () => {
    const { excludes } = configured(rule);
    const message = `fix the test function that ${rule} reports; do not exclude its module or source set (#2507)`;
    assert.deepEqual(excludes, [], message);
  });
}

test('NotNullAssertion is active and excludes only test and benchmark sources', () => {
  const { excludes } = configured('NotNullAssertion');
  const message = 'NotNullAssertion excludes only test and benchmark sources. Handle nullability explicitly in ' +
    'production code instead of widening excludes (#2409)';
  assert.deepEqual([...excludes].sort(), [...notNullAssertionPermanent].sort(), message);
});

test('ImplicitPlatformCharset is active and excludes only test and benchmark sources', () => {
  const { excludes } = configured('ImplicitPlatformCharset');
  const message = 'ImplicitPlatformCharset excludes only test and benchmark sources. Pass an explicit Charset in ' +
    'production code instead of widening excludes (#2409)';
  assert.deepEqual([...excludes].sort(), [...implicitPlatformCharsetPermanent].sort(), message);
});

test('RunBlockingInProduction is active and excludes only test and benchmark sources', () => {
  const { excludes } = configured('RunBlockingInProduction');
  const message = 'RunBlockingInProduction excludes only test and benchmark sources. Propagate suspend or sanction ' +
    'an intentional process-boundary site in tools/ci/detekt-gvy-guard.test.mts (#2474)';
  assert.deepEqual([...excludes].sort(), [...runBlockingInProductionPermanent].sort(), message);
});

test('SwallowedCancellationInSuspend is active and excludes only test and benchmark sources', () => {
  const { excludes } = configured('SwallowedCancellationInSuspend');
  const message = 'SwallowedCancellationInSuspend excludes only test and benchmark sources. Rethrow ' +
    'CancellationException in suspending code instead of widening excludes (#2474)';
  assert.deepEqual([...excludes].sort(), [...swallowedCancellationPermanent].sort(), message);
});

test('UnclosedDirectoryStream is active and excludes only test and benchmark sources', () => {
  const { excludes } = configured('UnclosedDirectoryStream');
  const message = 'UnclosedDirectoryStream excludes only test and benchmark sources. Close Files.list/walk/lines/find ' +
    'streams with .use { ... } instead of widening excludes (#2409)';
  assert.deepEqual([...excludes].sort(), [...unclosedDirectoryStreamPermanent].sort(), message);
});

test('GlobalScopeUsage is active and excludes only test and benchmark sources', () => {
  const { excludes } = configured('GlobalScopeUsage');
  const message = 'GlobalScopeUsage excludes only test and benchmark sources. Inject a structured CoroutineScope or ' +
    'propagate suspend instead of widening excludes (#2474)';
  assert.deepEqual([...excludes].sort(), [...globalScopeUsagePermanent].sort(), message);
});

test('HoverBoundary is active and excludes only test and benchmark sources', () => {
  const { excludes } = configured('HoverBoundary');
  const message = 'HoverBoundary excludes only test and benchmark sources. Return HoverModel? from hover strategies ' +
    'and avoid class loading in production hover code instead of widening excludes (#3491)';
  assert.deepEqual([...excludes].sort(), [...hoverBoundaryPermanent].sort(), message);
});

test('JdkAtomics is active and excludes only its permanent patterns, each naming a module', () => {
  const { excludes } = configured('JdkAtomics');
  const message = 'JdkAtomics excludes exactly tests, :common:concurrent and the separately published modules. ' +
    'Suppress a sanctioned use at its site, with a reason; when a module starts or stops being published on its ' +
    'own, change jdkAtomicsPermanent here and tools/lint/detekt.yml together (#2474)';
  assert.deepEqual([...excludes].sort(), [...jdkAtomicsPermanent].sort(), message);
  for (const permanent of jdkAtomicsPermanent) {
    const module = permanent.match(/^\*\*\/(.+)\/src\/\*\*$/)?.[1];
    if (module) assert.ok(existsSync(join(root, module, 'src')), `${permanent} names no module`);
  }
});

test('the modules JdkAtomics exempts as published on their own are the ones that apply maven-publish', () => {
  const scripts = tracked().filter(path => path.endsWith('.gradle.kts') && !inResources(path));
  const folder = (path: string): string => path.replace(/\/?[^/]+$/, '') || '.';
  const applies = new Map(scripts.map(script => [script, appliedScripts(read(script)).map(({ path, fromRoot }) =>
    posix.normalize(fromRoot ? path : posix.join(folder(script), path)))]));
  // A script plugin that publishes, such as a shared gradle/publishing.gradle.kts, publishes the module applying it.
  const publishing = new Set(scripts.filter(script => publishes(read(script))));
  for (let grew = true; grew;) {
    grew = false;
    for (const [script, applied] of applies) {
      if (publishing.has(script) || !applied.some(path => publishing.has(path))) continue;
      publishing.add(script);
      grew = true;
    }
  }
  const isBuild = (path: string): boolean => /(?:^|\/)(?:build|settings)\.gradle\.kts$/.test(path);
  const applied = new Set([...applies.values()].flat());
  const published = [...publishing]
    .filter(script => isBuild(script) || !applied.has(script))
    .map(script => (isBuild(script) ? folder(script) : `${script}, which no build script applies`))
    .sort();
  const exempt = jdkAtomicsPermanent
    .map(permanent => permanent.match(/^\*\*\/(.+)\/src\/\*\*$/)?.[1])
    .filter((module): module is string => Boolean(module) && module !== 'common/concurrent')
    .sort();
  const message = 'JdkAtomics exempts a module because it is published on its own and so cannot depend on the ' +
    'unpublished :common:concurrent. Exempt exactly the modules that apply a publishing plugin: add a module that ' +
    'starts publishing to jdkAtomicsPermanent here and the JdkAtomics excludes in tools/lint/detekt.yml, or do not ' +
    'publish it; drop the exemption of a module that stops, and move its atomics to :common:concurrent (#2474)';
  assert.deepEqual(published, exempt, message);
});

test('StdlibAtomics is active and excludes only :common:concurrent', () => {
  const { excludes } = configured('StdlibAtomics');
  const message = 'StdlibAtomics excludes exactly :common:concurrent, the one module that opts into the stdlib ' +
    'atomics. Suppress a sanctioned use at its site, with a reason; do not exclude tests or other modules (#2474)';
  assert.deepEqual(excludes, stdlibAtomicsPermanent, message);
  for (const permanent of stdlibAtomicsPermanent) {
    const module = permanent.match(/^\*\*\/(.+)\/src\/\*\*$/)?.[1];
    assert.ok(module && existsSync(join(root, module, 'src')), `${permanent} names no module`);
  }
});

test('RegexInFunctionBody is active, and its migration excludes only shrink', () => {
  const { excludes } = configured('RegexInFunctionBody');
  const added = excludes.filter(exclude => !regexPermanent.includes(exclude) && !regexMigration.includes(exclude));
  const never = 'Never add a RegexInFunctionBody exclude: hoist the regex into a file-scope, object or companion ' +
    'object property, or suppress a site that cannot be hoisted with a reason (#2420)';
  assert.deepEqual(added, [], never);
  const hoisted = regexMigration.filter(exclude => !excludes.includes(exclude));
  const drop = 'A module left the RegexInFunctionBody excludes: drop it from regexMigration in ' +
    'tools/ci/detekt-gvy-guard.test.mts in the same pull request, so its line cannot come back (#2420)';
  assert.deepEqual(hoisted, [], drop);
  for (const exclude of regexMigration) {
    const module = exclude.match(/^\*\*\/(.+)\/src\/\*\*$/)?.[1];
    assert.ok(module && existsSync(join(root, module, 'src')), `${exclude} names no module`);
  }
});

test('the gvy rule set reader takes only two-space keys, so set-wide excludes and includes show', () => {
  const config = [
    'style:',
    '  active: false',
    '# A comment before the rule set.',
    'gvy:',
    '  active: true',
    '  # A comment.',
    '  excludes:',
    "  - '**/gls/src/**'",
    '# A first-column comment does not end the rule set, nor hide it from a rule block.',
    '  VolatileProperty:',
    '    active: true',
    'naming:',
    '  active: false',
  ].join('\n');
  assert.deepEqual(gvyRuleSetKeys(config), ['active: true', 'excludes:', "- '**/gls/src/**'", 'VolatileProperty:']);
  assert.equal(gvyRuleSetKeys('style:\n  active: true\n'), null);
  assert.deepEqual(topLevelKeys(config), ['style', 'gvy', 'naming']);
  assert.deepEqual(topLevelBlock('build:\n  maxIssues: 0\n  # A comment.\n  weights:\n    gvy: 0\nconfig:\n', 'build'),
    ['  maxIssues: 0', '  weights:', '    gvy: 0']);
  assert.equal(topLevelBlock('build: { maxIssues: 1000 }\n', 'build'), null);
  assert.deepEqual(gvyRuleConfig(config, 'VolatileProperty'), { active: true, excludes: [] });
});

test('the gvy rule set is active and takes no set-wide excludes or includes', () => {
  const keys = gvyRuleSetKeys(detektConfig());
  assert.ok(keys, 'tools/lint/detekt.yml must configure the gvy rule set');
  assert.ok(keys.includes('active: true'), 'the gvy rule set must stay active, as exactly `  active: true`');
  const unexpected = keys.filter(key => key !== 'active: true' && !/^[A-Z]\w*:$/.test(key));
  const message = 'The gvy rule set holds only `  active: true` and its rule blocks (`  <RuleId>:`). A rule-set key ' +
    'such as `excludes` or `includes` applies to every gvy rule; configure each rule instead (#2474)';
  assert.deepEqual(unexpected, [], message);
});

test('detekt fails on any finding: build holds only maxIssues 0 and excludeCorrectable false', () => {
  const message = 'tools/lint/detekt.yml keeps `build:` to exactly `  maxIssues: 0` and ' +
    '`  excludeCorrectable: false`. A higher maxIssues, or `weights` that weigh a rule set such as gvy at 0, would ' +
    'let its findings pass (#2474)';
  const block = topLevelBlock(detektConfig(), 'build');
  assert.deepEqual([...(block ?? [])].sort(), ['  excludeCorrectable: false', '  maxIssues: 0'], message);
});

test('the gvy plugin default config holds only the gvy rule set and activates it and its rules', () => {
  // detekt appends every plugin's config/config.yml to its default config, which tools/lint/detekt.yml builds upon. A
  // key there that detekt.yml leaves unset, such as VolatileProperty's excludes or any rule's includes, would apply.
  const path = 'tools/detekt-rules/src/main/resources/config/config.yml';
  const config = read(path);
  const message = `${path} may hold only the gvy rule set, with \`active: true\` for it and each rule. Configure ` +
    'detekt in tools/lint/detekt.yml, where this guard reads it (#2474)';
  assert.deepEqual(topLevelKeys(config), ['gvy'], message);
  const keys = gvyRuleSetKeys(config);
  assert.ok(keys, message);
  assert.deepEqual(keys.filter(key => key !== 'active: true' && !/^[A-Z]\w*:$/.test(key)), [], message);
  assert.ok(keys.includes('active: true'), message);
  for (const rule of keys.filter(key => key !== 'active: true').map(key => key.slice(0, -1))) {
    assert.deepEqual(gvyRuleConfig(config, rule), { active: true, excludes: [] }, `${message}: gvy > ${rule}`);
  }
});

test('no tracked detekt baseline holds a finding of a gvy rule', () => {
  const finding = new RegExp(`<ID>(?:${unbaselined.join('|')}):[^<]*</ID>`, 'g');
  for (const baseline of trackedBaselines()) {
    const ids = read(baseline).match(finding) ?? [];
    const message = `${baseline} must not hold a finding of ${unbaselined.join(', ')}. Fix the code, or suppress a ` +
      'sanctioned site with a reason (#2420, #2474, #2507)';
    assert.deepEqual(ids, [], message);
  }
});

test('the baseline listing ignores git variables that point at another index or repository', () => {
  const expected = trackedBaselines();
  const scratch = mkdtempSync(join(tmpdir(), 'gvy-detekt-guard-'));
  try {
    git(['-c', 'init.defaultBranch=main', 'init', '-q', scratch], { env: hermetic });
    // Either one makes `git ls-files` list nothing, which would let the baseline check pass without reading a file.
    const elsewhere = { GIT_INDEX_FILE: join(scratch, 'missing-index'), GIT_DIR: join(scratch, '.git') };
    for (const [name, value] of Object.entries(elsewhere)) {
      const files = gitFiles(root, { ...process.env, [name]: value });
      assert.deepEqual(trackedBaselines(files), expected, `${name} must not change the baselines read`);
    }
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

test('git runs without the variables that point it elsewhere, so an exported GIT_DIR cannot be rewritten', () => {
  const kept = { HOME: '/home/a', GIT_CONFIG_GLOBAL: '/a/.gitconfig' };
  const elsewhere = {
    GIT_DIR: 'a', GIT_WORK_TREE: 'b', GIT_INDEX_FILE: 'c', GIT_COMMON_DIR: 'd', GIT_OBJECT_DIRECTORY: 'e',
    GIT_ALTERNATE_OBJECT_DIRECTORIES: 'f',
  };
  assert.deepEqual(gitEnv({ ...kept, ...elsewhere }), kept);
  // A hook run in a linked worktree exports GIT_DIR=<repository>/.git/worktrees/<name>. A scratch `git init` that
  // inherited it reinitialised that repository and set its shared core.bare to true.
  const scratch = mkdtempSync(join(tmpdir(), 'gvy-detekt-guard-'));
  const repository = join(scratch, 'repository');
  const isolated = ['-c', 'init.defaultBranch=main', '-c', `core.hooksPath=${join(scratch, 'no-hooks')}`];
  const identity = ['-c', 'user.name=guard', '-c', 'user.email=guard@example.invalid', '-c', 'commit.gpgsign=false'];
  try {
    git([...isolated, 'init', '-q', repository], { env: hermetic });
    git([...isolated, ...identity, 'commit', '-q', '--allow-empty', '-m', 'empty'], { cwd: repository, env: hermetic });
    git([...isolated, 'worktree', 'add', '-q', join(scratch, 'linked')], { cwd: repository, env: hermetic });
    const exported = { ...hermetic, GIT_DIR: join(repository, '.git', 'worktrees', 'linked') };
    git([...isolated, 'init', '-q', join(scratch, 'fresh')], { env: exported });
    assert.equal(git(['config', 'core.bare'], { cwd: repository, env: hermetic }).trim(), 'false');
    git(['status', '--porcelain'], { cwd: repository, env: hermetic });
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

test('the suppression reader takes the IDs of annotations in code, as detekt reads them', () => {
  const source = [
    '@file:Suppress("JdkAtomics")',
    '// @Suppress("all") in a line comment',
    '/* @Suppress("all") /* nested */ still a comment: @Suppress("all") */',
    '/** KDoc: annotate the field `@Suppress("VolatileProperty")`. */',
    'val text = "@Suppress(\\"all\\")"',
    'val raw = """',
    '    @Suppress("all")',
    '"""',
    'val template = "${listOf("@Suppress(\\"all\\")")}"',
    "val quote = '\"'",
    "fun `it's named`() = Unit",
    '@Suppress(',
    '    "UNCHECKED_CAST",',
    '    "detekt:gvy:StdlibAtomics",',
    ')',
    'class A(@field:Suppress("""gvy""") val a: Int)',
    '@SuppressWarnings("ALL") class B',
  ].join('\n');
  assert.deepEqual(suppressions(source), [
    { line: 1, id: 'JdkAtomics' },
    { line: 12, id: 'UNCHECKED_CAST' },
    { line: 12, id: 'gvy:StdlibAtomics' },
    { line: 16, id: 'gvy' },
    { line: 17, id: 'ALL' },
  ]);
  // An unterminated literal ends with its line, so it cannot hide the next one.
  assert.deepEqual(suppressions('val broken = "open\n@Suppress("all") class C'), [{ line: 2, id: 'all' }]);
  assert.deepEqual(
    fileScopedSuppressions(
      '@file:Suppress("RunBlockingInProduction")\n' +
        '@file:[Suppress("gvy:RunBlockingInProduction")]\n' +
        '@Suppress("RunBlockingInProduction") fun ok() {}',
    ),
    [
      { line: 1, id: 'RunBlockingInProduction' },
      { line: 2, id: 'gvy:RunBlockingInProduction' },
    ],
  );
  const silencing = [
    'all', 'All', 'gvy', 'JdkAtomics', 'gvy:VolatileProperty', 'gvy.StdlibAtomics', 'TestFunctionReturnType',
    'gvy:CoroutineTestBody', 'gvy.TestFunctionReturnType', 'coroutinetestbody', 'gvy:ClassHierarchyCopy',
    'GroovyCompilerImport', 'gvy:GroovyCompilerImport', 'NotNullAssertion', 'gvy:NotNullAssertion',
    'TestTautology', 'gvy:TestTautology', 'ImplicitPlatformCharset', 'gvy:ImplicitPlatformCharset',
    'RunBlockingInProduction', 'gvy:RunBlockingInProduction',
    'SwallowedCancellationInSuspend', 'gvy:SwallowedCancellationInSuspend',
    'UnclosedDirectoryStream', 'gvy:UnclosedDirectoryStream',
    'GlobalScopeUsage', 'gvy:GlobalScopeUsage',
    'HoverBoundary', 'gvy:HoverBoundary',
  ];
  for (const id of silencing) {
    assert.match(id, guardedSuppression);
  }
  const others = [
    'UNCHECKED_CAST', 'MagicNumber', 'RegexInFunctionBody', 'gvy:RegexInFunctionBody', 'allow',
    'CoroutineTestBodyTest', 'TestFunction',
  ];
  for (const id of others) {
    assert.doesNotMatch(id, guardedSuppression);
  }
});

test('tracked Kotlin suppresses a guarded gvy rule, the gvy rule set or all rules only where sanctioned', () => {
  for (const { path, id, reason } of sanctionedSuppressions) {
    assert.ok(reason?.trim(), `the sanctioned @Suppress("${id}") in ${path} must give its reason`);
  }
  // Every source set, tests and resources included: VolatileProperty and StdlibAtomics lint tests too, and the modules
  // that set detekt.source to all of src lint their resources. The rule module's own tests are read as well: the
  // suppressions they feed the rules sit inside string literals, which do not count.
  const scanned = (path: string): boolean => /\.kts?$/.test(path) && Boolean(sourceSet(path));
  const sites = tracked()
    .filter(scanned)
    .flatMap(path => suppressions(read(path)).map(site => ({ path, ...site })))
    .filter(({ id }) => guardedSuppression.test(id));
  const key = ({ path, id }: { path: string; id: string }): string => `${path} ${id}`;
  const where = ({ path, line, id }: { path: string; line: number; id: string }): string => `${path}:${line} ${id}`;
  const unsanctioned = unmatched(sites, sanctionedSuppressions, key).map(where);
  const message = `Do not suppress ${guardedRules.join(', ')}, the gvy rule set or all rules: use the ` +
    ':common:concurrent types, and write a test function in the one form (tools/detekt-rules/README.md). A ' +
    'sanctioned site (a field updater, a measured hot path, or a base-class contract that must return a value) ' +
    'suppresses only its rule, with a reason, and gets an entry with that reason in sanctionedSuppressions. A ' +
    'fixture that needs such an annotation holds it in a string literal, or gets an entry too (#2474, #2507)';
  assert.deepEqual(unsanctioned, [], message);
  const stale = unmatched(sanctionedSuppressions, sites, key).map(({ path, id }) => `${path} ${id}`);
  assert.deepEqual(stale, [], 'these sanctionedSuppressions entries match no suppression any more: remove them');
  const noFileScopedRules = [
    'RunBlockingInProduction',
    'SwallowedCancellationInSuspend',
    'UnclosedDirectoryStream',
    'GlobalScopeUsage',
  ];
  const noFileScopedPattern = new RegExp(`^(?:gvy[.:])?(?:${noFileScopedRules.join('|')})$`, 'i');
  const forbiddenFileScoped = tracked()
    .filter(scanned)
    .flatMap(path => fileScopedSuppressions(read(path)).map(site => ({ path, ...site })))
    .filter(({ id }) => noFileScopedPattern.test(id))
    .map(where);
  assert.deepEqual(
    forbiddenFileScoped,
    [],
    `${noFileScopedRules.join(', ')} must be suppressed at the specific site, never with @file:Suppress`,
  );
});

test('the Gradle reader takes detekt dependencies and the source override, and reports any other detekt line', () => {
  const accepted = [
    'description = "gvy\'s own detekt rules"',
    'dependencies {',
    '    detektPlugins(libs.detekt.formatting) // The formatting rules.',
    '    "detektPlugins"(libs.detekt.formatting)',
    '    add("detektPlugins", libs.detekt.formatting)',
    '    compileOnly(libs.detekt.api)',
    '    testRuntimeOnly(libs.detekt.test)',
    '    testFixturesImplementation(libs.detekt.test)',
    '    compileOnlyApi(libs.detekt.api)',
    '    "jvmTestImplementation"(libs.detekt.test)',
    '    implementation(libs.detekt.rules.libraries)',
    '    testImplementation(libs.detekt.test) { exclude(group = "org.jetbrains.kotlin") }',
    '}',
    'dependencies { testImplementation(libs.detekt.test) }',
    'val tool = libs.detekt.api',
    'val note = """',
    '    multi-line',
    '"""; dependencies { detektPlugins(libs.detekt.formatting); add("detektPlugins", libs.detekt.formatting) }',
    'include(":tools:detekt-rules")',
    'kover { reports { filters { excludes { packages("com.github.albertocavalcante.gvy.detekt") } } } }',
    '// detekt { ignoreFailures = true } in a comment, and /* tasks.named("detekt") */ in a block comment.',
    'detekt {',
    '    source.setFrom(fileTree("src") { include("**/*.kt") })',
    '}',
  ].join('\n');
  assert.deepEqual(detektOverrides(accepted), []);
  const overrides = [
    ['detekt {\n    config.from(file("other.yml"))\n}', 'config.from(file("other.yml"))'],
    ['detekt {\n    config.setFrom(files())\n}', 'config.setFrom(files())'],
    ['detekt {\n    baseline = file("other.xml")\n}', 'baseline = file("other.xml")'],
    ['detekt {\n    ignoreFailures = true\n}', 'ignoreFailures = true'],
    ['detekt {\n    source.setFrom(files())\n}', 'source.setFrom(files())'],
    ['detekt {\n    source.setFrom(fileTree("src") { include("**/*.kt") })\n    buildUponDefaultConfig = false\n}',
      'buildUponDefaultConfig = false'],
    ['detekt { source.setFrom(fileTree("src") { include("**/*.kt") }) }',
      'detekt { source.setFrom(fileTree("src") { include("**/*.kt") }) }'],
    ['tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {\n    exclude("**/gls/**")\n}',
      'tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {'],
    ['tasks.named("detekt") { enabled = false }', 'tasks.named("detekt") { enabled = false }'],
    ['tasks.getByName("detektMain").enabled = false', 'tasks.getByName("detektMain").enabled = false'],
    ['tasks.getByPath(":fmt:detekt").enabled = false', 'tasks.getByPath(":fmt:detekt").enabled = false'],
    ['gradle.startParameter.excludedTaskNames.add(":fmt:detekt")',
      'gradle.startParameter.excludedTaskNames.add(":fmt:detekt")'],
    ['excludedTaskNames.add("${project.path}:detekt")', 'excludedTaskNames.add("${project.path}:detekt")'],
    ['tasks.withType(Class.forName("io.gitlab.arturbosch.detekt.Detekt") as Class<Task>) { enabled = false }',
      'tasks.withType(Class.forName("io.gitlab.arturbosch.detekt.Detekt") as Class<Task>) { enabled = false }'],
    ['plugins { id("io.gitlab.arturbosch.detekt") }', 'plugins { id("io.gitlab.arturbosch.detekt") }'],
    ['detektPlugins(project(":other-rules"))', 'detektPlugins(project(":other-rules"))'],
    ['detektPlugins("com.example:rules:1.0")', 'detektPlugins("com.example:rules:1.0")'],
    ['detekt(libs.detekt.api)', 'detekt(libs.detekt.api)'],
    ['"detekt"(libs.detekt.cli)', '"detekt"(libs.detekt.cli)'],
    ['add("detekt", libs.detekt.cli)', 'add("detekt", libs.detekt.cli)'],
    // A line that closes a multi-line string reads as it does in the file: code after the closing quotes is code.
    ['val note = """\n    multi-line\n"""; tasks.named("detekt") { enabled = false }',
      '"""; tasks.named("detekt") { enabled = false }'],
  ];
  for (const [script, text] of overrides) assert.deepEqual(detektOverrides(script).map(found => found.text), [text]);
});

test('the publishing reader takes a publishing plugin by ID, class or alias, not in comments or prose', () => {
  const publishing = [
    'plugins {\n    `maven-publish`\n}',
    'plugins { `ivy-publish` }',
    'plugins { id("maven-publish") }',
    'plugins { id("com.gradle.plugin-publish") version "1.3.0" }',
    'plugins { id("com.vanniktech.maven.publish") }',
    'apply(plugin = "maven-publish")',
    'apply<MavenPublishPlugin>()',
    'plugins { alias(libs.plugins.mavenPublish) }',
    'plugins { alias(libs.plugins.gradle.plugin.publish) }',
    'plugins { id("com.vanniktech.maven.publish.base") }',
  ];
  for (const script of publishing) assert.equal(publishes(script), true, script);
  const notPublishing = [
    'plugins { `java-library` }',
    '// plugins { `maven-publish` }',
    'description = "Not published with maven-publish"',
    'val publication = "maven-publish-notes"',
    'tasks.register("listMavenPublications")',
  ];
  for (const script of notPublishing) assert.equal(publishes(script), false, script);
  const applying = [
    'apply(from = "gradle/publishing.gradle.kts")',
    'apply(from = rootProject.file("gradle/publishing.gradle.kts"))',
    'apply(from = "$rootDir/gradle/publishing.gradle.kts")',
    'apply(from = "${projectDir}/publishing.gradle.kts")',
    '// apply(from = "gradle/commented.gradle.kts")',
  ].join('\n');
  assert.deepEqual(appliedScripts(applying), [
    { path: 'gradle/publishing.gradle.kts', fromRoot: false },
    { path: 'gradle/publishing.gradle.kts', fromRoot: true },
    { path: 'gradle/publishing.gradle.kts', fromRoot: true },
    { path: 'publishing.gradle.kts', fromRoot: false },
  ]);
});

test('no module build configures detekt beyond its dependencies and the multiplatform source override', () => {
  const found = tracked()
    .filter(path => path.endsWith('.gradle.kts') && path !== 'build.gradle.kts' && !inResources(path))
    .flatMap(path => detektOverrides(read(path)).map(({ line, text }) => `${path}:${line} ${text}`));
  const message = "The root build.gradle.kts configures detekt for every module: tools/lint/detekt.yml, the module's " +
    'own detekt-baseline.xml and failure on any finding. A module build may only add libs.detekt.* artifacts to a ' +
    `configuration other than \`detekt\`, and hold a \`detekt {}\` block of \`${moduleDetektSource}\`. Set ` +
    'anything else (a config, baseline, ignoreFailures, a source filter, a Detekt task setting or another ' +
    'detektPlugins artifact) in the root build, where review sees it, or extend this guard (#2474)';
  assert.deepEqual(found, [], message);
});

test('the loose excludes reader takes the styles detekt reads and rejects the rest', () => {
  const config = [
    'style:',
    '  MagicNumber:',
    '    active: true',
    '    excludes:',
    "    - '**/test/**'",
    "      - '**/jvmTest/**'  # A comment.",
    '    ignoreNumbers:',
    "    - '-1'",
    '  ForbiddenComment:',
    '    excludes: ["**/test/**", \'**/commonTest/**\'] # A comment.',
    '  ForbiddenMethodCall:',
    "    excludes: '**/jvmTest/**,**/test/**; **/jsTest/**'",
    'gvy:',
    '  JdkAtomics:',
    '    excludes:',
    "    - '**/src/test/**'",
  ].join('\n');
  assert.deepEqual(Object.fromEntries(ruleExcludes(config)), {
    'style > MagicNumber': ['**/test/**', '**/jvmTest/**'],
    'style > ForbiddenComment': ['**/test/**', '**/commonTest/**'],
    'style > ForbiddenMethodCall': ['**/jvmTest/**', '**/test/**', '**/jsTest/**'],
    'gvy > JdkAtomics': ['**/src/test/**'],
  });
  const otherStyles = [
    "    excludes: [\n      '**/jvmTest/**',\n    ]",
    '    excludes:\n    - **/jvmTest/**',
    '    excludes: **/jvmTest/**',
    "    excludes: &tests ['**/jvmTest/**']",
    "    excludes:\n    - '**/test/**'\n      '**/jvmTest/**'",
  ];
  for (const block of otherStyles) {
    assert.throws(() => ruleExcludes(`style:\n  ForbiddenMethodCall:\n${block}\n`), /Unexpected line/, block);
  }
});

test('only rules that detekt makes lenient on tests by default exclude a multiplatform test set', () => {
  const reaching = [
    '**/commonTest/**', '**/*Test/**', '**/jvmTest/**/*.kt', '**/CommonTest/**',
    '**/*[Tt]est/**', '**/jvmTe*/**', '**/*Tes?/**', '**/{common,jvm}T*/**',
    'glob:**/jvmTest/**', '**/[!a]vmTest/**', '**/androidTest/**/*Test.kt', '**/*Test.kt', '**/androidTest/**/*.kts',
    '**/androidTest/kotlin/**/*.kt', '**/androidTest/kotlin/**/*Test.kt', '**/androidTest/kotlin/**/*.kts',
    '**/testFixtures/**', '**/test-utils/**', '**/tests/e2e/**', '**/ext/testing/**', '**/_test/**',
    '**/ext/testing/src/**', '**/tests/e2e/src/**',
  ];
  const notReaching = [
    '**/test/**', '**/test/**/*Test.kt', '**/dsl/**', '**/attestation/**', '**/latest/**',
    '**/jvmTest/**,x', '**/testFixtures/*.kt', ' **/jvmTest/**', '**/jvmTest/** ',
  ];
  // The examples are fixed, while the policy below also considers actual tracked test paths.
  const samples = otherTestPaths([]);
  assert.deepEqual(reachingPatterns([...reaching, ...notReaching], samples), reaching);
  const trackedExample = otherTestPaths(['module/src/commonTest/kotlin/dsl/Example.kt']);
  assert.deepEqual(reachingPatterns(['**/dsl/**'], trackedExample), ['**/dsl/**']);
  assert.deepEqual(reachingPatterns([], samples), []);
  assert.deepEqual(reachingPatterns(reaching, []), []);
  assert.throws(() => reachingPatterns(['regex:.*'], samples), /detekt only supports glob patterns/);
  assert.throws(() => reachingPatterns(['regex:.*'], []), /detekt only supports glob patterns/);
  assert.throws(() => reachingPatterns(['regex'], samples), /detekt only supports glob patterns/);
  assert.throws(() => reachingPatterns(['glob'], samples));
  // detekt.yml replaces a rule's default excludes, so it names `**/commonTest/**` and `**/jvmTest/**` where detekt's
  // default has them. Elsewhere such an exclude would widen a rule's reach past its default; dropping one is always
  // fine. The gvy rules' excludes are pinned by the tests above.
  const restricted = [...ruleExcludes(detektConfig())]
    .filter(([rule]) => !rule.startsWith('gvy > ') && !defaultTestLenient.includes(rule.split(' > ')[1]));
  const matched = new Set(reachingPatterns([...new Set(restricted.flatMap(([, excludes]) => excludes))], otherTestPaths(tracked())));
  const widened = restricted.flatMap(([rule, excludes]) =>
    excludes.filter(pattern => matched.has(pattern)).map(exclude => `${rule}: ${exclude}`));
  const message = 'Only a rule whose detekt default excludes every test source set (defaultTestLenient in ' +
    'tools/ci/detekt-gvy-guard.test.mts) may exclude a multiplatform test set (#2474)';
  assert.deepEqual(widened, [], message);
});

test('no main source path holds a folder that a test-source exclude matches', () => {
  // detekt matches excludes against absolute paths, so `**/test/**` would also skip main code in a `test` package.
  const sets = testSourceSets();
  const layout = 'No tracked Kotlin lies under a src/test folder, so sourceSet() in tools/ci/detekt-gvy-guard.mts ' +
    'no longer reads the source layout and this check would pass on nothing: fix sourceSet()';
  assert.ok(sets.includes('test'), layout);
  const hidden = tracked().filter(path => {
    const set = path.endsWith('.kt') ? sourceSet(path) : undefined;
    return set !== undefined && !sets.includes(set) && path.split('/').some(folder => sets.includes(folder));
  });
  assert.deepEqual(hidden, [], `main code in a folder named ${sets.join(', ')} would escape every test-lenient rule`);
});
