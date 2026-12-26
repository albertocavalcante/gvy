# Knowledge Base

This folder contains internal design docs, research notes, and troubleshooting. User-facing documentation lives in
`../docs/`.

## Index

- Active recovery and mixed-version architecture:
  [required contract, restart handoff and PR packets](INCREMENTAL_REPARSE_DELIVERY_PLAN.md#recovery-and-mixed-version-implementation-contract)
- Groovy compiler decoupling ADR (Groovy 2.4–6 & `:parser:core` strategy):
  [ADR_GROOVY_COMPILER_DECOUPLING.md](ADR_GROOVY_COMPILER_DECOUPLING.md)
- Where per-version Groovy compilers come from (location, build evidence, verified download):
  [Groovy SDK provisioning](GROOVY_SDK_PROVISIONING.md)

- Architecture: `ARCHITECTURE.md`
- [Module boundaries, dependency evidence and cleanup order](MODULE_BOUNDARIES.md)
- [Product proposal: explainable Groovy tooling and lessons from Apache](PRODUCT_DIRECTION.md)
- Analysis SDK and infrastructure extraction delivery: [dependency-ordered plan](SDK_EXTRACTION_DELIVERY_PLAN.md)
- CodeNarc integration notes: `CODENARC.md`
- Jenkins IntelliSense design: `JENKINS_INTELLISENSE_ARCHITECTURE.md`
- Jenkins Pipeline CPS and sandbox checks: [reviewed design and PR plan](JENKINS_CPS_SANDBOX_CHECKS.md) and the
  [invariant catalog](JENKINS_PIPELINE_INVARIANTS.md), plus the decided
  [home of the Jenkins analysis core](JENKINS_ANALYSIS_CORE_HOME.md) and
  [oracle tooling and corpus layout](JENKINS_ORACLE_TOOLING.md)
- Spock design notes: `SPOCK_SUPPORT.md`, `SPOCK_AST_SUPPORT.md`
- Build server research: `GRADLE_BUILD_SERVER_INTEGRATION.md`
- Build tooling compatibility: `GRADLE_TOOLING_JDK_COMPAT_PLAN.md`
- File execution: [contextual Run/Compile design and qualification](FILE_EXECUTION.md)
- Roadmap: `../docs/quality-bar.md` (the Quality Bar; `roadmap/README.md` points there)
- Technical specs: `specs/INDEX.md`
- Extension docs: `extension/`
- Zed adapter: [local feasibility observations and remaining gates](ZED_FEASIBILITY.md)
- Testing harness notes: `testing/e2e-harness.md`
- Troubleshooting: `TROUBLESHOOTING.md`
- Plans and audits: `MODERNIZATION_AUDIT_2026-11.md` (debt inventory, Kotlin idiom plan, RFCs, phased PR plan)
- Serialization migration: [kotlinx plan and eventual LSP4K migration](KOTLINX_SERIALIZATION_MIGRATION.md)
- Agent semantic tooling: [MCP research and evaluation proposal](MCP_RESEARCH.md)
- Agent CLI and packaging: [CLI first launcher and runtime research](CLI_DISTRIBUTION_RESEARCH.md)
- Logging reliability: [PR delivery plan and Terra packets](LOGGING_DELIVERY_PLAN.md)
- Incremental editing and parsing: [Core/Native evaluation and delivery plan](INCREMENTAL_REPARSE_DELIVERY_PLAN.md)
- Prebuilt JVM artifact facts: [pre-registered experiment and decision thresholds](PREBUILT_FACTS_EXPERIMENT.md)
