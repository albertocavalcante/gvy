# Parser Modules

This directory contains the Groovy parsing libraries used by the Groovy Language Server.

## Modules

### `native/`

**Gradle project**: `:parser:native`

Parser implementation tightly coupled to Groovy's **native AST types** (`ClassNode`, `MethodNode`, `FieldNode`, etc.).
Used internally by the LSP for:

- Error-recovery parsing
- AST traversal with parent tracking
- Position-based node lookup
- Groovy macro support

**When to use**: Internal LSP features that need direct access to Groovy compiler internals.

---

### `core/`

**Gradle project**: `:parser:core`

Standalone parsing library with a **JavaParser-inspired API**. Provides:

- Clean, well-documented AST hierarchy
- `VoidVisitor` and `GroovyVisitor<R>` patterns
- Comment preservation and attribution
- Source position tracking
- Symbol resolution (type solvers, contexts)
- Jenkins CPS analysis support
- Language level check (2.4 to 6.0): the bundled Groovy 4.0.33 parser reads every file. `languageLevel` reports
  constructs newer than the level as errors and constructs that mean something else at that level as warnings, from a
  profile verified against real compilers. Syntax newer than 4.0 that the 4.0.33 parser cannot read is a syntax error,
  not supported. Full multi-version support is tracked in #2880 and #2887. The check needs `parser/native` on the class
  path, which is not published (#1449); with the published artifact alone a parse below 4.0 is reported as not checked.

**When to use**: External consumers, IDE tooling, or features needing a stable public API.

See [core/README.md](core/README.md) for full documentation.

---

## Feature Matrix

See [feature-matrix.md](feature-matrix.md) for a documented comparison of parser/native and parser/core.

---

## Architecture

```
parser/
├── native/          # Groovy native AST coupling
│   ├── build.gradle.kts
│   └── src/
│       ├── main/kotlin/...
│       └── test/kotlin/...
└── core/            # JavaParser-inspired API
    ├── build.gradle.kts
    ├── README.md    # Full API documentation
    └── src/
        ├── main/kotlin/...
        └── test/kotlin/...
```

## Future Considerations

The `core/` module includes symbol resolution in the `resolution/` package. If this grows significantly (>15K lines) or
external consumers need a lightweight parse-only artifact, consider splitting into:

- `parser/core` — Pure parsing, AST, visitors
- `parser/symbol-solver` — Type resolution, classpath scanning

Current state: ~6K lines resolution code, tightly integrated with AST. No split needed yet.
