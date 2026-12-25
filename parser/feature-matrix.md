# Parser Feature Matrix

This matrix summarizes the documented feature coverage of the two parser modules. It is not an exhaustive parity
guarantee; items marked "not documented" need verification before relying on them for API or product decisions.

Legend: yes, no, partial, not documented

| Feature                                 | parser/native                | parser/core                        | Notes                                                                                 |
| --------------------------------------- | ---------------------------- | ---------------------------------- | ------------------------------------------------------------------------------------- |
| AST model                               | yes (Groovy compiler AST)    | yes (custom AST)                   | `parser/README.md`, `kb/ARCHITECTURE.md`                                              |
| Error recovery parsing                  | yes                          | not documented                     | `parser/README.md`, `kb/ARCHITECTURE.md`                                              |
| Parent/child tracking                   | yes                          | not documented                     | `parser/README.md`, `kb/ARCHITECTURE.md`                                              |
| Position-based node lookup              | yes                          | partial (positions only)           | `parser/README.md`                                                                    |
| Comment preservation                    | not documented               | yes                                | `parser/README.md`                                                                    |
| Visitor APIs                            | custom recursive visitor     | yes (VoidVisitor/GroovyVisitor)    | `parser/README.md`                                                                    |
| Internal symbol resolution              | partial (local symbol table) | yes (symbol resolver, type solver) | `parser/README.md`, `kb/ARCHITECTURE.md`                                              |
| Public `ParseUnit.typeAt`               | no                           | no                                 | Both public adapters return `null` and advertise `supportsSymbolResolution = false`   |
| Jenkins CPS analysis                    | not documented               | yes                                | `parser/README.md`                                                                    |
| Groovy macro support                    | yes                          | not documented                     | `parser/README.md`                                                                    |
| Multi-version Groovy support            | not documented               | partial (level check, see note)    | `parser/README.md`                                                                    |
| Token classification (comments/strings) | yes (GroovyTokenIndex)       | not documented                     | `parser/native/src/main/kotlin/com/github/albertocavalcante/nativeapi/ParseResult.kt` |
| LSP internal usage                      | yes                          | not documented                     | `parser/README.md`                                                                    |
| External/public API focus               | no                           | yes                                | `parser/README.md`                                                                    |

Multi-version note: every file is parsed by the bundled Groovy 4.0.33. A `languageLevel` from 2.4 to 6.0 reports
constructs newer than the level (errors) or that mean something else at that level (warnings), from a profile verified
against real compilers (`tests/corpus/groovy-syntax`, `tools/groovy_oracle`). Syntax introduced after 4.0 that the
4.0.33 parser cannot read is reported by that parser as a syntax error, not supported. Full multi-version support is
#2880 and #2887. Below 4.0 the check needs a `GroovySyntaxVersionCheck` provider (`parser/native`, not published, or one
passed to `setSyntaxVersionCheck`). Without one, the result carries a "was not checked" warning instead, even when
`collectWarnings` is off.

If you rely on a "not documented" or "partial" row, confirm the capability in code and update this matrix with a
concrete reference.

The internal symbol tables, resolver, and type solver are separate from the public adapter APIs. Their existence does
not imply that the public `ParserProvider` adapter supports type lookup; consumers must check its advertised
capabilities.
