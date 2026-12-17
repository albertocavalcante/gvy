// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/**
 * Jenkins pipeline ruleset - CPS safety rules ONLY.
 *
 * This ruleset is specifically designed for Jenkinsfiles and Jenkins shared libraries.
 * It includes ONLY Jenkins CPS safety rules and critical correctness rules.
 *
 * Style/formatting rules are INTENTIONALLY EXCLUDED because:
 * - Jenkins Pipeline DSL has unique formatting conventions
 * - Nested closures don't follow standard Groovy indentation
 * - Format-on-save should handle style issues instead
 *
 * Philosophy: Signal over noise. Only flag issues that can break pipelines, at the severity the evidence supports.
 *
 * See: https://codenarc.org/codenarc-rules-jenkins.html
 */
ruleset {
    description 'Jenkins pipeline ruleset: ONLY CPS safety + critical correctness rules'

    // ===== JENKINS CPS RULES (CAPPED AT WARNING) =====
    // These rules look for CPS transformation problems in Jenkins pipeline code.
    //
    // Severity: every CPS rule is capped at priority 2 (LSP Warning). An Error needs executed, context-backed,
    // decidable and exact evidence, and for sandboxed code (an SCM Jenkinsfile always is) runtime claims stay
    // `[inferred]` until the oracle lanes (#2723 L1, #2713 L2) back them. Several rules are also heuristic: they match
    // steps by receiver name, report `@NonCPS` methods, or see declared types but not `def`. Promote a rule back to
    // priority 1 only with that evidence. See kb/JENKINS_CPS_SANDBOX_CHECKS.md ("Severity policy") and #2257.
    //
    // Include the bundled Jenkins CPS rules from CodeNarc, except ClassNotSerializable (see below):
    // - ClosureInGString: Closures in GStrings cause CPS errors
    // - CpsCallFromNonCpsMethod: CPS methods called from non-CPS methods
    // - ExpressionInCpsMethodNotSerializable: Non-serializable expressions in CPS methods
    // - ForbiddenCallInCpsMethod: Non-CPS methods called with CPS closures
    // - ObjectOverrideOnlyNonCpsMethods: Overridden Object methods must be @NonCPS
    // - ParameterOrReturnTypeNotSerializable: Parameters/returns must be Serializable
    //
    // ClassNotSerializable is EXCLUDED on purpose: Jenkins' CPS transformer makes the classes of a CPS-transformed
    // script Serializable itself (workflow-cps-plugin CpsTransformer.java:154, `classNode.addInterface(SERIALIZABLE_TYPE)`,
    // commit 05c0cb8; kb/JENKINS_PIPELINE_INVARIANTS.md C3), so the rule only produces false findings here. Deleting
    // a `priority` line would not be enough: the import enables every rule of the file, so it is excluded by name.
    //
    // Files: CodeNarc ships every Jenkins rule with `applyToFileNames = 'Jenkinsfile'`, so on its own a rule skips
    // `vars/` scripts, shared library `src/` classes, `Jenkinsfile.prod`, `deploy.jenkinsfile` and configured
    // `jenkins.filePatterns` files. gvy already decides per file which ones get this profile, so the rules below clear
    // that filter (`applyToFileNames = null`: CodeNarc's SourceCodeCriteria ignores a null criterion) and apply to
    // every file that gets the profile. No second file name filter is added (#2257, cause A).
    ruleset('rulesets/jenkins.xml') {
        exclude 'ClassNotSerializable'

        // Configure CpsCallFromNonCpsMethod for common Jenkins patterns
        CpsCallFromNonCpsMethod {
            cpsScriptVariableName = 'script'
            cpsPackages = []
            priority = 2  // Warning: heuristic receiver match, no executed evidence yet (#2257)
            applyToFileNames = null
        }

        // All other kept Jenkins rules are capped at priority 2 as well
        ClosureInGString {
            priority = 2
            applyToFileNames = null
        }
        ExpressionInCpsMethodNotSerializable {
            priority = 2
            applyToFileNames = null
        }
        ForbiddenCallInCpsMethod {
            priority = 2
            applyToFileNames = null
        }
        ObjectOverrideOnlyNonCpsMethods {
            priority = 2
            applyToFileNames = null
        }
        // Still only on files named exactly `Jenkinsfile`: on shared library code its findings were all false
        // positives. Of 288 Jenkins-profile files measured (gvy's fixtures and examples,
        // jenkins-infra/pipeline-library, SAP/jenkins-library), 151 compiled for analysis, 133 of them shared library
        // files. Its 7 new findings there were all `Script`-typed parameters (`Script steps`), whose runtime value is
        // the pipeline script, which is Serializable. `Map`, `List` and `Set` signatures are not reported (CodeNarc
        // treats them as effectively Serializable). Widen it only when that pattern no longer reports (#2257).
        ParameterOrReturnTypeNotSerializable { priority = 2 }
    }

    // ===== CRITICAL CORRECTNESS RULES =====
    // Only rules that catch actual bugs, not style issues
    // Priority 2 = Warning level (important but not critical)

    // Exception handling that can break pipelines
    CatchException {
        priority = 2
        doNotApplyToClassNames = '*Spec, *Test'  // Allow in tests
    }
    CatchThrowable {
        priority = 1  // Critical - catches errors too broadly
    }
    ThrowException {
        priority = 2
    }

    // Variables that are actually unused (potential bugs).
    // A variable named exactly "_" is exempt: in a Jenkinsfile, "@Library('lib') _" declares it only to
    // carry the annotation, so reporting it is noise on idiomatic code. Other names still warn.
    UnusedVariable {
        priority = 2
        ignoreVariableNames = '_'
    }

    // ===== EXPLICITLY EXCLUDED =====
    // The following rule categories are NOT included for Jenkinsfiles:
    //
    // ❌ NO rulesets/basic.xml - too many style rules
    // ❌ NO rulesets/imports.xml - import organization is not critical
    // ❌ NO rulesets/formatting.xml - style should be handled by formatter
    // ❌ NO rulesets/unnecessary.xml - code style preferences
    // ❌ NO rulesets/groovyism.xml - style preferences
    // ❌ NO rulesets/convention.xml - style preferences
    //
    // Rationale:
    // - Jenkinsfiles are DSL scripts with unique formatting needs
    // - Style violations should be auto-fixed via format-on-save, not flagged
    // - Reduce ~100 rules to ~10 rules, focusing on actual pipeline safety
}
