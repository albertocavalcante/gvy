<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# detekt-rules

gvy's own detekt rules, in the `gvy` rule set. Every module's `detektPlugins` includes this module, so the rules run in
the ordinary `detekt` task: in `lint`, `check` and the pull-request lint gate. That gate runs detekt **without type
resolution** (#2409), so every rule here must be purely syntactic (PSI only). A rule that needs types would pass the
gate without ever firing.

## `RegexInFunctionBody`

Compiling a regex costs far more than matching with it, so a constant regex must not be rebuilt on every call. The rule
reports `Regex(p)`, `Regex.fromLiteral(p)`, `p.toRegex(...)`, `p?.toRegex(...)`, `p.toPattern()` and
`Pattern.compile(p, ...)` when `p` is a constant and the call sits inside code that runs repeatedly. `Regex` and
`Pattern` may be qualified (`kotlin.text.Regex`, `java.util.regex.Pattern`). The qualifier is read by PSI segment, so
backticks, comments and line breaks inside it do not hide the call. Fix it by moving the regex to a file-scope, `object`
or `companion object` property (or `by lazy`), or by using a plain string search.

| Reported                                                                            | Not reported                                                                                                                                    |
| ----------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------- |
| Inside a named, local or anonymous function                                         | File-scope, `object` and `companion object` property initialisers                                                                               |
| Inside a property getter or setter                                                  | `by lazy { ... }` at those scopes                                                                                                               |
| Inside a lambda, including a stored one (`val f = { Regex("a") }`) or `map { ... }` | A direct lambda argument of `lazy`, `run`, `let`, `also`, `apply`, `with`, `buildList`, `buildMap`, `buildSet` or `buildString` at those scopes |
| Inside a secondary constructor or a class `init` block                              | An `object` or `companion object` `init` block (runs once)                                                                                      |
| `"..."?.toRegex()`                                                                  | A pattern from a runtime value: parameter, interpolated expression, call such as `Regex.escape(x)`, `var`, or a name from another file          |

Deliberately not covered:

- Class-level property initialisers (`class A { val r = Regex("a") }`) run once per instance and are not reported.
- Primary-constructor default arguments, enum entries and annotation arguments are not inspected.
- Option arguments (`RegexOption`, `Pattern` flags) are not inspected; only the pattern decides.
- A pattern is constant when it is a plain literal, a `+` concatenation of constants, `trimIndent()`/`trimMargin()` of a
  constant, or a name this file declares as a `const val` or a literal `val` at file or `object` scope (and no
  parameter, local, loop, catch or destructuring name of that spelling is in scope, and no other property of that name
  is declared in the file). Names declared in other files count as dynamic, because resolving them needs type
  resolution.

Use `@Suppress("RegexInFunctionBody")` only with a comment that says why hoisting is impossible.

### Known limits

The rule cannot resolve names, so it errs in these documented ways:

1. A constant name is ignored for the whole file when a non-hoisted property declaration shares its spelling (a class
   member, a `var`, a computed `val`, an object-literal member). This is silent: detection for that name is off in that
   file. Functions and classes with the same spelling are not considered.
2. Qualified references (`this.NAME`, `Outer.NAME`) and import aliases count as dynamic (false negatives).
3. Shadowing ignores declaration order: a local declared after the use still hides the constant (false negative).
4. The one-shot exemption is by callee name. A user function named `run`, `let` and so on that invokes its lambda
   repeatedly is missed, and a labelled lambda (`run label@{ ... }`) at file scope is reported.
5. A name that resolves to a member of a `with(x) { }` receiver, or to an inherited member declared in another file,
   cannot be seen and may be reported. Suppress that site locally with `@Suppress("RegexInFunctionBody")` and a reason.
6. The construction is recognised by name. An import alias of `Regex` or `Pattern` is missed: after
   `import java.util.regex.Pattern as P`, the rule does not see `P.compile("a")`. Another class named `Regex` or
   `Pattern` is taken for the standard one and reported; suppress that site with a reason.

### Enabling a module

The rule is on for every module except those listed under `gvy > RegexInFunctionBody > excludes` in
`tools/lint/detekt.yml`. Those modules still contain unhoisted regexes. In the pull request that hoists a module, remove
its `excludes` line, and its entry in `regexMigration` in `tools/ci/detekt-gvy-guard.test.mts`, so the rule guards it.
The [CI guard](#ci-guard) fails on any other exclude and on a baseline entry for the rule, so the list only shrinks
(#2420).

## `VolatileProperty`

`@Volatile` makes single reads and writes of a field visible to other threads, but not a compound update: `x++`,
check-then-act (`if (!closed) { closed = true; ... }`) and two related fields read one after the other all still race,
with no compiler warning. The rule reports `@Volatile` annotations in the code the lint task reads. Replace the field
with the type that says what it is for (see [Shared mutable state](../../docs/kotlin-style.md#shared-mutable-state)):

| The field holds                                  | Use                                                                         |
| ------------------------------------------------ | --------------------------------------------------------------------------- |
| A one-way transition: closed, shut down, started | `OnceFlag` from `:common:concurrent`                                        |
| A value replaced as a whole                      | `SharedValue<T>`, with `update {}` for a value derived from the current one |
| A count                                          | `Counter`                                                                   |
| A value computed once                            | `lazy`                                                                      |
| Fields that change together                      | One immutable value in a `SharedValue`, or every access under one lock      |

The rule recognises `@Volatile`, `@field:Volatile`, `@[Volatile]`, `@kotlin.jvm.Volatile`, `@kotlin.concurrent.Volatile`
and import aliases of the last two. Names are read by PSI segment, so backticks, comments and line breaks inside them
(`` @`Volatile` ``, `@kotlin.jvm./* c */Volatile`) do not hide the annotation. Mentions in comments, KDoc and strings
are not annotations. When a file imports a different annotation named `Volatile`, the unqualified name refers to that
one and is not reported (see limit 2 for other imports of that name).

It also reports a typealias of the annotation (`typealias V = kotlin.jvm.Volatile`), at the typealias. Its `@V` uses
look like any other annotation, so removing the typealias is the fix.

A field that an `AtomicIntegerFieldUpdater`, `AtomicLongFieldUpdater` or `AtomicReferenceFieldUpdater` updates must be
declared volatile: the updater rejects any other field. That, or a hot path where a measured benchmark shows the extra
object matters, is the only accepted reason for `@Suppress("VolatileProperty")`, with a comment that says which applies,
and an entry with that reason in the [CI guard](#ci-guard)'s `sanctionedSuppressions`. A `VarHandle` needs no volatile
field; its access mode supplies the ordering.

### Known limits

The rule cannot resolve names, so it errs in these documented ways:

1. A declaration named `Volatile` in the same file or package (`annotation class Volatile`) is not told apart from
   Kotlin's: its unqualified use is reported. Suppress that site with a reason, or rename the declaration.
2. An import of any other symbol named `Volatile`, even a function, makes the unqualified name count as that symbol, so
   a Kotlin `@Volatile` in that file is missed. Qualified uses are still reported. A star import errs the other way.
   `import com.example.annotations.*` outranks Kotlin's default `kotlin.jvm.*` import, so when that package declares a
   `Volatile`, the plain name means that one. The rule cannot see what a star-imported package declares, so it still
   reports `@Volatile` and `typealias X = Volatile` in that file (false positives). Import the other annotation by name,
   which the rule follows, or suppress the site with a reason.
3. A typealias of the annotation is reported where it is declared, never at its `@V` uses. A typealias declared where
   the lint task does not look (limit 4) or in a library is missed. gvy has none.
4. The lint task reads only the `kotlin` and `java` folders of `src/main` and `src/test` unless a module sets
   `detekt.source` (as `launcher` and `common/concurrent` do). Other Kotlin, such as `tests/e2e` and the Kotlin
   Multiplatform sources of `viz/ast-model`, is not seen by any detekt rule yet (#2480).

### Coverage

The rule guards every module the lint task reads: the migration in #2474 removed the last `excludes` line, and no
baseline entry exists. The [CI guard](#ci-guard) keeps it so: the rule and the `gvy` rule set must stay active, neither
may exclude anything, no `detekt-baseline.xml` may hold its findings, and no suppression may silence it outside the
sanctioned sites. A sanctioned `@Volatile` is suppressed at its site, with a reason.

## `JdkAtomics`

Shared state goes through gvy's own types in `:common:concurrent` (`OnceFlag`, `SharedValue`, `Counter`), which keep the
JVM's atomics in one module (see [Shared mutable state](../../docs/kotlin-style.md#shared-mutable-state)). The rule
reports every import of `java.util.concurrent.atomic` and every qualified use of a type in it, such as
`java.util.concurrent.atomic.AtomicLong()`. Names are read by PSI segment, so backticks, comments and line breaks inside
a qualified name do not hide it. Mentions in comments and strings, and a longer package such as
`java.util.concurrent.atomicity`, are not uses.

| The JDK type was used as                                        | Use                                                                           |
| --------------------------------------------------------------- | ----------------------------------------------------------------------------- |
| `AtomicBoolean` claimed with `compareAndSet(false, true)`       | `OnceFlag.trySet()`                                                           |
| `AtomicBoolean` set unconditionally, never cleared              | `OnceFlag.set()`                                                              |
| `AtomicBoolean` set and cleared                                 | `SharedValue<Boolean>`                                                        |
| `AtomicReference`                                               | `SharedValue<T>`: `exchange` for `getAndSet`, `update {}` for a derived value |
| `AtomicReference.compareAndSet(null, value)` (first value wins) | `update { it ?: value }`                                                      |
| `AtomicInteger`, `AtomicLong` counters                          | `Counter` (convert with `toInt()` where an `Int` is needed)                   |
| Any of these, used by one thread only                           | A plain `var`; an atomic there claims the state is shared                     |

Permanent excludes in `tools/lint/detekt.yml`: test sources, `common/concurrent` itself, and the modules published on
their own (`bsp/*`, `parser/core`), which must not depend on the unpublished `:common:concurrent`. No other module is
excluded (#2474). The [CI guard](#ci-guard) requires exactly these excludes and no baseline entry, and requires the
modules that apply `maven-publish` to be exactly the published ones.

`Counter.increment()` returns the new count, like `incrementAndGet()`. Code that used `getAndIncrement()` needs the
previous value, `increment() - 1`.

A field updater that needs the JDK type is the accepted reason for `@Suppress("JdkAtomics")`, with a comment and an
entry with that reason in the [CI guard](#ci-guard)'s `sanctionedSuppressions`. Write the qualified name at the
suppressed declaration: an imported name is reported at its import, which only a file-wide `@file:Suppress` can silence.

### Known limits

The rule reads syntax only, so it does not see:

1. A JDK atomic behind a type alias declared where the rule does not look (tests, excluded or unlinted code), or a type
   inferred from another API (`val counter = api.counter()`).
2. Java sources, and Kotlin outside the source roots the lint task reads (#2480).

## `StdlibAtomics`

The stdlib's `kotlin.concurrent.atomics` is experimental (`@ExperimentalAtomicApi`,
[KT-82228](https://youtrack.jetbrains.com/issue/KT-82228)). `:common:concurrent` is the only module that opts in, behind
`OnceFlag`, `SharedValue` and `Counter`, so an upstream change breaks that module alone (#2474). The rule reports every
import of the package, star imports included, and every qualified use, such as `kotlin.concurrent.atomics.AtomicInt(0)`
or `@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)`. It shares its detection with `JdkAtomics`:
backticks, comments and line breaks inside a name do not hide it, and mentions in comments, strings and KDoc are not
uses.

| The stdlib API was used as                                                           | Use                                                                                           |
| ------------------------------------------------------------------------------------ | --------------------------------------------------------------------------------------------- |
| `AtomicBoolean` claimed with `compareAndSet(false, true)`                            | `OnceFlag.trySet()`                                                                           |
| `AtomicBoolean` set with `store(true)`, never cleared                                | `OnceFlag.set()`                                                                              |
| `AtomicBoolean.load()` of such a one-way flag                                        | `OnceFlag.isSet`                                                                              |
| `AtomicBoolean` stored and cleared                                                   | `SharedValue<Boolean>`, read with `value`                                                     |
| `AtomicReference<T>`: `load()`, `store(v)`, `exchange(v)`                            | `SharedValue<T>`: `value`, `set(v)`, `exchange(v)`                                            |
| `AtomicReference.update {}`, `updateAndFetch {}`                                     | `SharedValue.update {}`, which returns the new value; keep the transform pure                 |
| `AtomicReference.fetchAndUpdate {}`, which returns the old value                     | `update {}` cannot return it: `exchange(v)` if the new value ignores the old one, else a lock |
| `AtomicReference.compareAndSet(null, value)` (first value wins)                      | `update { it ?: value }`                                                                      |
| `AtomicInt`, `AtomicLong` counters: `incrementAndFetch()`                            | `Counter.increment()` (convert with `toInt()` where an `Int` is needed)                       |
| `fetchAndIncrement()`                                                                | `Counter.increment() - 1`                                                                     |
| A counter's `load()`                                                                 | `Counter.value`, a `Long`                                                                     |
| `addAndFetch`, `fetchAndAdd`, `decrementAndFetch`, `compareAndExchange`              | No equivalent: use a lock, or extend the facade in `:common:concurrent`                       |
| `@OptIn(ExperimentalAtomicApi::class)`, or `@ExperimentalAtomicApi` on a declaration | Nothing: remove it with the uses it covered                                                   |
| Any of these, used by one thread only                                                | A plain `var`; an atomic there claims the state is shared                                     |

The compiler's opt-in requirement already stops accidental use. The rule is the second fence, and it also reports a
module that adds the opt-in on purpose. It replaces a detekt `ForbiddenImport` pattern, which matched import paths only
and so missed `import kotlin.concurrent.atomics.*` and fully qualified uses.

Its only exclude in `tools/lint/detekt.yml` is `common/concurrent` itself. Test sources are not excluded, because no
test outside the facade needs the package. The [CI guard](#ci-guard) requires exactly this exclude, no baseline entry
and no suppression.

### Known limits

The rule reads syntax only, so it does not see:

1. A stdlib atomic behind a typealias declared where the rule does not look (`common/concurrent` or unlinted Kotlin), or
   a type inferred from another API (`val counter = holder.counter`).
2. Java sources, and Kotlin outside the source roots the lint task reads, such as `tests/e2e` and the multiplatform
   sources of `viz/ast-model` (#2480).

## `TestFunctionReturnType`

JUnit does not run a test function that returns a value. A Kotlin function with an expression body and no declared type
returns whatever its last expression returns, so this test is not run:

```kotlin
@Test
fun `finds the symbol`() = runBlocking {
    val symbol = index.find("Foo")
    assertNotNull(symbol) // returns the symbol, so the function returns it too
}
```

The build fails on JUnit's discovery warning (#1080), but only when the tests run, and only once the last expression has
a value. The rule reports the declaration in `lint`, whatever the last expression is today. gvy declares the return type
of a test or lifecycle function one way (#2507):

| Body       | Declare          | Example                                  |
| ---------- | ---------------- | ---------------------------------------- |
| Expression | exactly `: Unit` | `fun name(): Unit = runBlocking { ... }` |
| Block      | nothing          | `fun name() { ... }`                     |

Three forms are reported:

| Reported                                                                                | Fix                                                                         |
| --------------------------------------------------------------------------------------- | --------------------------------------------------------------------------- |
| An expression body with no declared type: `fun x() = f()`                               | Insert `: Unit` between `)` and `=`, or use a block body (see below)        |
| Another declared type, on any body: `: TestResult`, `: kotlin.Unit`, `: Unit?`, `: Job` | Declare exactly `: Unit` on an expression body, and no type on a block body |
| `: Unit` on a block body or a function without a body                                   | Remove the type                                                             |

`: Unit` fits an expression whose value can be `Unit`: a coroutine builder or another call that takes the test as a
lambda (`runBlocking { }`, `runTest { }`, `assertTimeoutPreemptively(limit) { }`), and a call that returns nothing
(`rewriteRun(...)`, an assertion helper). An expression with a value of its own, such as `assertThrows<E> { }`,
`assertThat(a).isEqualTo(b)` or a safe call, does not compile with `: Unit`; that is the test JUnit would not have run,
and its fix is a block body.

`TestResult` is `Unit` on the JVM and `kotlin.Unit` is `Unit`, so those tests run. They are reported because the rule
cannot resolve an alias, and because one spelling is easier to check by eye than several.

`: Unit` on a block body that only wraps a coroutine builder is not reported here: `CoroutineTestBody` asks for that
body to become an expression body, which keeps the type.

The rule applies to the functions JUnit calls: `@Test`, `@ParameterizedTest`, `@RepeatedTest`, `@TestTemplate`,
`@BeforeEach`, `@AfterEach`, `@BeforeAll` and `@AfterAll` from JUnit Jupiter, `@Test`, `@BeforeTest` and `@AfterTest`
from `kotlin.test`, and `@Test`, `@Before`, `@After`, `@BeforeClass` and `@AfterClass` from JUnit 4. An annotation
counts when the file spells its qualified name, imports it (under its own name or an alias) or star-imports its package.
Names are read by PSI segment, so backticks, comments and line breaks inside them do not hide an annotation.
`@TestFactory` must return its tests and is not reported, and neither is a function JUnit does not call: a private
helper, or a function declared inside another function's body.

A message quotes the first line of the reported code as the source spells it and states the edit. It does not rewrite
the body, so a receiver or an argument is never lost from the suggested fix.

A base-class contract that must return a value is the only accepted reason for `@Suppress("TestFunctionReturnType")`,
with a comment that says so. gvy has none, and the [CI guard](#ci-guard) fails on any `@Suppress` in a `src/` folder
that silences the rule: its id, the `gvy` rule set, or `all`. A sanctioned one is added to the guard's
`sanctionedSuppressions` list, with its reason, in the same pull request.

### Known limits

The rule cannot resolve names, so it errs in these documented ways:

1. An annotation that is itself annotated `@Test` (a composed annotation), and a typealias of a JUnit annotation
   (`typealias Spec = org.junit.jupiter.api.Test`), are not seen, so their functions are not checked. gvy declares
   neither.
2. A plain `@Test` in a file that imports no JUnit package is not checked, although a test class in the package
   `org.junit.jupiter.api` or `kotlin.test` itself would mean JUnit's. gvy has no such class.
3. A declaration in the same file or package outranks a star import. With `import org.junit.jupiter.api.*`, a plain
   `@BeforeEach` is taken for JUnit's even when the package declares its own `annotation class BeforeEach`, so that
   function is reported (a false positive). Import JUnit's annotations by name, as gvy does.
4. A function in a local class or in an anonymous object is reported although JUnit never calls it (a false positive).
   Remove the annotation there.
5. Functions of other test engines (jqwik's `@Property`, Spock) are not checked: they have their own return rules.
6. The lint task reads only the `kotlin` and `java` folders of `src/main` and `src/test` unless a module sets
   `detekt.source`. Other Kotlin, such as `tests/e2e`, is not seen by any detekt rule yet (#2480).

## `CoroutineTestBody`

Several forms run a whole test inside a coroutine builder. gvy writes one, so that a reader and `lint` check one shape
(#2507):

```kotlin
@Test
fun `finds the symbol`(): Unit = runBlocking {
    // ...
}
```

`: Unit` on the function works for every builder. A type argument on the builder does not: `runTest` takes none. Two
other forms are reported, on the functions `TestFunctionReturnType` checks:

| Reported                                                                                                      | Fix                                                                                   |
| ------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------- |
| A type argument on the builder: `= runBlocking<Unit> { ... }`                                                 | Remove it and declare `: Unit` on the function                                        |
| A block body whose only statement is the builder: `{ runBlocking { ... } }`, `{ return runBlocking { ... } }` | Make that call the expression body, with its receiver and arguments, after `: Unit =` |

A builder is a call named `runBlocking` or `runTest` with a trailing lambda, with or without a receiver or arguments
(`kotlinx.coroutines.runBlocking { }`, `runBlocking(Dispatchers.IO) { }`, `runTest(timeout = limit) { }`,
`scope.runTest { }`). The fix keeps the receiver and the arguments: `scope.runTest { }` runs in that scope, and plain
`runTest { }` would not.

Not reported:

- A block body with other statements around the builder, or with two builders: that is a different test shape.
- A block body whose only statement is any other call, such as `assertThat(x).isEmpty()`: the rule is about coroutine
  builders only.
- A builder nested in another call, such as `assertFailsWith<E> { runBlocking { ... } }`.
- A builder behind a safe call (`scope?.runTest { }`): its value is nullable, so it cannot be a `Unit` body.
- A function JUnit does not call, such as a private helper that returns the builder's value.
- A missing `: Unit`: that is `TestFunctionReturnType`'s finding. `fun x() = runBlocking<Unit> { }` gets both.

The rule does not choose between `runBlocking` and `runTest`: `runTest` skips delays and has its own timeout, so the
choice belongs to the test.

There is no accepted reason for `@Suppress("CoroutineTestBody")`: every reported form has an equivalent in the one form.
The [CI guard](#ci-guard) fails on any `@Suppress` in a `src/` folder that silences it.

### Known limits

1. A builder is recognised by name. A function of another library named `runBlocking` or `runTest` is taken for a
   coroutine builder, and an import alias of either is missed.
2. A builder call inside parentheses or behind a label (`(runBlocking { })`, `l@ runBlocking { }`) is not seen.
3. The annotation limits of `TestFunctionReturnType` apply here too.

### Coverage

Both rules are active for every module the lint task reads, with no `excludes` line, no baseline entry and no
suppression (#2507). The [CI guard](#ci-guard) keeps it so.

## `ClassHierarchyCopy`

Code that walks the Groovy class hierarchy can encounter cyclic user input. Import the cycle-safe extensions from
`com.github.albertocavalcante.groovyparser.api.internal.ast` in `:parser:api`. A second implementation can miss a cycle
or disagree about the depth limit. This rule reports declarations of the shared `ClassNode` extension names outside
[ClassHierarchySafety.kt](../../parser/api/src/main/kotlin/com/github/albertocavalcante/groovyparser/api/internal/ast/ClassHierarchySafety.kt)
(#2390). It permits compatibility functions in
[ClassNodeExtensions.kt](../../parser/native/src/main/kotlin/com/github/albertocavalcante/groovyparser/ast/ClassNodeExtensions.kt)
only when their expression body calls the matching imported helper by alias and forwards the parameters in order.

The rule checks Kotlin declarations in the source sets detekt reads. It recognises qualified receiver names, explicit
imports, aliases and the Groovy AST star import. It cannot resolve shadowing, typealiases or ambiguous star imports. It
checks an explicit list of names, so add new hierarchy helpers and their fixture cases together. A renamed copy or a
plain function taking a node as an argument is outside its scope.

## `GroovyCompilerImport`

gvy decouples the language server and core libraries from the bundled Groovy compiler AST so projects on Groovy 2.4
through 6 can be analyzed behind compiler-free ports and isolated adapters (#2880, #2881). This rule reports every
import of `org.codehaus.groovy` or `org.apache.groovy` (including star imports, aliases and subpackages) and every
qualified type or expression reference under those prefixes. Names are read by PSI segment through `PsiNames.kt`, so
backticks, comments and line breaks inside a name do not hide it, and a longer prefix such as `org.codehaus.groovylsp`
is not reported.

Permanent excludes in `tools/lint/detekt.yml`: test and benchmark sources, `:parser:native` and `:semantics-native`.
Existing violations in all other linted modules are recorded in per-module `detekt-baseline.xml` files so new coupled
imports fail `lint` immediately while migration slices shrink the baselines. The [CI guard](#ci-guard) pins the excludes
to exactly that adapter/test set, forbids unsanctioned suppressions, and enforces per-module ratchet ceilings so
baseline counts can only decrease.

### Known limits

The rule reads syntax only, so it does not see:

1. A Groovy compiler type returned or inferred through another API without spelling its package or importing it.
2. Java sources, and Kotlin outside the source roots the lint task reads, such as `tests/e2e` and the multiplatform
   sources of `viz/ast-model` (#2480).

## `NotNullAssertion`

The pull-request `lint` gate runs detekt without type resolution (#2409), so built-in `UnsafeCallOnNullableType`
silently never fires in CI. `NotNullAssertion` reports every postfix `!!` operator syntactically in production code.
Handle nullability explicitly with `?:`, `?.let`, `checkNotNull(...) { ... }`, or `requireNotNull(...) { ... }`.

Permanent excludes in `tools/lint/detekt.yml`: test and benchmark sources (`src/test`, `src/commonTest`, `src/jvmTest`,
`src/jmh`). Every linted production module is guarded with no baseline entries and no unsanctioned suppressions.

## `TestTautology`

Tautological assertions always pass without verifying behavior (#2507). `TestTautology` syntactically reports:

- `assertTrue(true, ...)` and `assertFalse(false, ...)` (including qualified calls such as `Assertions.assertTrue`),
- AssertJ `assertThat(true).isTrue()`, `assertThat(false).isFalse()`, `assertThat(x.size).isGreaterThanOrEqualTo(0)`,
  and `assertThat(x.size).isNotNegative()`,
- non-negative size/length/count checks (`items.size >= 0`, `0 <= text.length`, `items.count() >= 0`, and `< 0` in
  `assertFalse`),
- complementary boolean expressions (`a || !a` in `assertTrue`, `a && !a` in `assertFalse`).

Active across every linted module with no excludes, no baseline entries, and no unsanctioned suppressions.

## CI guard

`tools/ci/detekt-gvy-guard.test.mts` runs with the other `tools/ci` tests in every CI run; its readers live in
`tools/ci/detekt-gvy-guard.mts`. It reads the files git tracks in the checkout, with the variables that point git
elsewhere (`GIT_DIR`, `GIT_WORK_TREE`, `GIT_INDEX_FILE`, `GIT_COMMON_DIR`, `GIT_OBJECT_DIRECTORY`,
`GIT_ALTERNATE_OBJECT_DIRECTORIES`) removed, and fails when:

- `build:` in `tools/lint/detekt.yml` holds anything but `maxIssues: 0` and `excludeCorrectable: false`, such as a
  higher `maxIssues` or `weights`;
- the `gvy` rule set is inactive or holds a key other than `active: true` and its rule blocks, or one of these rule
  blocks holds a line other than `active`, `excludes`, a single-quoted entry or a comment;
- `VolatileProperty` excludes anything, `JdkAtomics` excludes anything but tests, `common/concurrent` and the published
  modules, `StdlibAtomics` excludes anything but `common/concurrent`, or one of them is inactive;
- `TestFunctionReturnType`, `CoroutineTestBody` or `ClassHierarchyCopy` excludes anything or is inactive;
- `GroovyCompilerImport` is inactive, excludes anything beyond tests, benchmarks, `:parser:native` and
  `:semantics-native`, exceeds any module's baseline ratchet ceiling, or adds baseline entries to a clean module;
- `RegexInFunctionBody` is inactive or excludes a pattern outside its test and benchmark patterns and the modules still
  in its #2420 migration, or the guard still lists a module whose line has left `detekt.yml`. Dropping a pattern is
  always allowed;
- the modules that apply a publishing plugin (`maven-publish`, `ivy-publish`, `com.gradle.plugin-publish`,
  `com.vanniktech.maven.publish` or its `.base`), directly or through a script applied with `apply(from = ...)`, are not
  exactly the published modules that `JdkAtomics` exempts;
- this module's own `config/config.yml`, which detekt adds to its defaults, holds anything but the `gvy` rule set with
  `active: true` for it and each rule;
- a tracked detekt baseline holds a finding of any of the gvy rules;
- a `.kt` or `.kts` file under a `src/` folder, resources included, suppresses `VolatileProperty`, `JdkAtomics`,
  `StdlibAtomics`, `TestFunctionReturnType`, `CoroutineTestBody`, `ClassHierarchyCopy`, the whole `gvy` rule set or
  `all` at a site that its `sanctionedSuppressions` list does not name with a reason. The list is empty. Suppressions
  inside comments and string literals, such as this module's test inputs, do not count;
- a `*.gradle.kts` other than the root `build.gradle.kts`, outside `resources`, names detekt in code, or in a string
  that is a detekt task name or path (`"detekt"`, `":fmt:detekt"`) or a name in detekt's package
  (`"io.gitlab.arturbosch.detekt"`), for anything but a `libs.detekt.*` dependency in a configuration other than
  `detekt` (and `detektPlugins` takes nothing else) or the multiplatform override
  `detekt { source.setFrom(fileTree("src") { include("**/*.kt") }) }`;
- a rule's `excludes` uses a style the guard cannot read (it reads a block list of quoted entries, a one-line flow list,
  and a quoted string that detekt splits at commas and semicolons);
- a built-in rule excludes a pattern that reaches test code beyond `test` although detekt's default config does not
  exempt that rule from every test source set. The guard uses Java's default filesystem glob matcher, as detekt does,
  against tracked Kotlin in other test source sets and representative paths covering detekt's default test sets and the
  other test-folder names guarded here. It also fails when a main source path holds a folder named like a test source
  set.

It does not see the root `build.gradle.kts`, which configures detekt for every module; Kotlin build logic in `.kt`
files, such as `buildSrc`, included builds or convention plugins (gvy has none); Gradle code that reaches detekt without
naming it, or that unhooks `lint` from detekt; Groovy scripts, init scripts, `gradle.properties` and command-line flags
such as `-x detekt`; `RegexInFunctionBody` suppressions, which need only a comment; and a suppression by a rule ID
alias, since the guard writes the IDs out and none of these rules has an alias. A test-set exclude targeting a path that
is neither tracked nor represented by the samples can go unseen. A rule may drop a test-source exclude.

## Conventions

The rules share these conventions, documented on `GvyRuleSetProvider`. `GvyRuleSetProviderTest` checks each rule's
severity, debt and description prefix, and the message shape of a few representative findings per rule. Review and each
rule's spelling fixtures keep the last convention.

- A finding's message names the reported code in backticks and says what is wrong with it, then gives the fix and the
  issue that set the policy.
- A message quotes code that the source spells, and states the edit. It does not rebuild the reader's code in a
  suggested replacement, which could drop a receiver or an argument.
- The issue description says what the rule reports, starting with "Reports". It does not repeat the message.
- The severity is detekt's category for the harm: `Defect` for a likely race (`VolatileProperty`) or a test that JUnit
  may not run (`TestFunctionReturnType`), `Maintainability` for an API kept to one module (`JdkAtomics`,
  `StdlibAtomics`), `Performance` for repeated work (`RegexInFunctionBody`), `Style` for one spelling chosen among
  several that behave the same (`CoroutineTestBody`).
- The debt is the usual time to fix one finding: 20 minutes for a volatile field, whose every access needs checking, 10
  for an atomic, and 5 for a regex or a test function's declaration.
- Dotted names are read by PSI segment through `PsiNames.kt`, never compared as source text.

## Running the tests

```sh
./gradlew :tools:detekt-rules:test
```

Each rule has fixtures in `src/test/resources/<rule-name>/` (`regex-in-function-body/`, `volatile-property/`,
`jdk-atomics/`, `stdlib-atomics/`, `test-function-return-type/`, `coroutine-test-body/`, `class-hierarchy-copy/`,
`groovy-compiler-import/`, `not-null-assertion/`, `test-tautology/`, `implicit-platform-charset/`,
`run-blocking-in-production/`, `swallowed-cancellation-in-suspend/`, `unclosed-directory-stream/`,
`global-scope-usage/`, `hover-boundary/`). Each `// FLAG` line in `violations.kt.fixture` must be reported and `compliant.kt.fixture` must
stay silent; add a case to the fixture before changing the rule. `RuleFixtures.kt` holds the shared helpers that read
and check them.

`GvyRuleSetProviderTest` covers every rule at once. The provider registers it, the plugin's default config activates it,
and `inactive-config.yml` switches it off. Its severity and debt match the conventions above, its description starts
with "Reports", and the messages of its representative findings have the shared shape. A new rule adds a row to that
test's table and a line in `src/test/resources/inactive-config.yml`.

## `ImplicitPlatformCharset`

Reports 1-argument `InputStreamReader`, `OutputStreamWriter`, `FileReader`, and `FileWriter` calls (plus 2-argument
`FileWriter(file, true)` and `FileWriter(file, false)` calls, including superclass constructor calls) that omit an
explicit `Charset` (#2409). Without an explicit `Charset`, these constructors silently depend on the JVM default
encoding. Pass `Charsets.UTF_8` (or `StandardCharsets.UTF_8`). Only a literal `true` or `false` second argument is
matched. A Boolean variable is not reported, because without type resolution a bare name cannot be told apart from a
`Charset` argument. Qualified `java.io.*` calls and import aliases are read by PSI segment; an explicit import of a
same-named class from another package suppresses the unqualified spelling. Test and benchmark source sets are excluded
in `tools/lint/detekt.yml`.

## `RunBlockingInProduction`

Reports `runBlocking` and `kotlinx.coroutines.runBlocking` calls (including import aliases) in production code (#2474).
`runBlocking` parks the caller thread and can starve or deadlock coroutine dispatchers. Make the caller `suspend`,
launch in a structured `CoroutineScope`, or use a non-blocking API. Test and benchmark source sets are excluded in
`tools/lint/detekt.yml`; intentional process-boundary sites (such as CLI entry points) must carry a site-level
reason-commented `@Suppress("RunBlockingInProduction")` (never `@file:Suppress`) entry tracked in
`sanctionedSuppressions` in `tools/ci/detekt-gvy-guard.test.mts`.

## `SwallowedCancellationInSuspend`

Reports `catch (e: Exception)` and `catch (t: Throwable)` clauses (including `kotlin.*` and `java.lang.*` qualified
spellings) inside `suspend` functions or coroutine builder lambdas (`launch`, `async`, `withContext`, `coroutineScope`,
`supervisorScope`, `future`) when the enclosing `try` has no prior `CancellationException` catch clause and the catch
body does not reference `CancellationException`, `rethrowIfCancellationOrError`, or `ensureActive` (#2474). Swallowing
`CancellationException` breaks structured concurrency and leaks cancelled work. Add a prior
`catch (e: CancellationException) { throw e }` clause or call `rethrowIfCancellationOrError` / `ensureActive`. Test and
benchmark source sets are excluded in `tools/lint/detekt.yml`, no baseline entries are permitted, and
`@file:Suppress("SwallowedCancellationInSuspend")` is forbidden by the CI guard.

## `UnclosedDirectoryStream`

Reports `Files.list`, `Files.walk`, `Files.lines`, and `Files.find` calls (including `java.nio.file.Files.*` qualified
calls and import aliases) whose returned `Stream` is not immediately closed via `.use { ... }` (#2409). Java NIO
directory and file streams hold OS file descriptors until closed; terminal operations such as `.toList()` and
`.forEach { ... }` do not close the stream. Qualified names are read by PSI segment through `PsiNames.kt`, and an
explicit import of a same-named `Files` class from another package suppresses the unqualified spelling. Test and
benchmark source sets are excluded in `tools/lint/detekt.yml`, no baseline entries are permitted, and
`@file:Suppress("UnclosedDirectoryStream")` is forbidden by the CI guard.

## `GlobalScopeUsage`

Reports `GlobalScope` and `kotlinx.coroutines.GlobalScope` references (including import aliases and typed references) in
production code (#2474). `GlobalScope` launches unstructured coroutines outside any component lifecycle, causing leaked
background work and shutdown races. Inject a structured `CoroutineScope` or make the caller `suspend`. Qualified names
are read by PSI segment through `PsiNames.kt`, and an explicit import of a same-named `GlobalScope` symbol from another
package suppresses the unqualified spelling. Test and benchmark source sets are excluded in `tools/lint/detekt.yml`, no
baseline entries are permitted, and `@file:Suppress("GlobalScopeUsage")` is forbidden by the CI guard.

## `HoverBoundary`

Enforces the hover architecture guardrails (#3491):

- In `com.github.albertocavalcante.gvy.gls.providers.hover.strategies` (and subpackages), reports imports or qualified
  references to `org.eclipse.lsp4j.Hover`, `org.eclipse.lsp4j.MarkupContent`,
  `com.github.albertocavalcante.groovylsp.markdown.dsl.MarkdownBuilder`, and
  `com.github.albertocavalcante.groovylsp.markdown.dsl.markdown` (including wildcard imports of the Markdown DSL
  package). Hover strategies must return `HoverModel?` and leave rendering to `HoverProvider`.
- In `com.github.albertocavalcante.gvy.gls.providers.hover` (and subpackages), reports `Class.forName(...)`,
  `.getTypeClass()`, `.typeClass`, `ClassHelper.make` / `makeWithoutCaching` / `makeCached` called with a class
  reference (`::class.java`, `.javaClass`, or `Class.forName(...)`), static member imports of those functions, and
  callable references (`::getTypeClass`, `::typeClass`, `Class::forName`, `ClassHelper::make*`). Use
  `ClassFileClassNodes` or `ClassHelper.make(String)` instead so hover never loads or initializes user classes.

Names and aliases are read by PSI segment through `PsiNames.kt`. Test and benchmark source sets are excluded in
`tools/lint/detekt.yml`, and no baseline entries or unsanctioned suppressions are permitted.

## No Bazel target

This module is Gradle-only. detekt runs through Gradle, and nothing in the Bazel build consumes the rules. A Bazel
target would need the detekt API artifacts pinned in `maven_install.json` for no consumer.
