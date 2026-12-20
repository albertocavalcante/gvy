// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion.strategy

import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.dsl.completion.CompletionsBuilder
import com.github.albertocavalcante.gvy.gls.dsl.completion.completions
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider.ContextType
import com.github.albertocavalcante.gvy.gls.providers.completion.CursorPositionContext
import com.github.albertocavalcante.gvy.gls.providers.completion.JenkinsCompletionProvider
import com.github.albertocavalcante.gvy.gls.providers.completion.JenkinsStepCompletionProvider
import com.github.albertocavalcante.gvy.gls.providers.completion.detectCursorPositionContext
import com.github.albertocavalcante.gvy.gls.providers.jenkins.isCredentialBindingListElement
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.declarative.DeclarativePipelineSchema
import com.github.albertocavalcante.gvy.semantics.Receiver
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind

/**
 * Completion strategy for Jenkins Pipeline mode.
 *
 * Provides completions for:
 * - Jenkins steps (echo, sh, readFile, etc.)
 * - Global variables (env, params, currentBuild)
 * - Declarative options (timeout, retry)
 * - Post conditions (always, success, failure)
 * - Agent types (any, none, docker)
 * - Declarative directives (stages, steps, etc.)
 *
 * This strategy only activates when:
 * 1. Mode is explicitly JENKINS, OR
 * 2. Mode is AUTO and file is detected as Jenkins file
 */
internal class JenkinsCompletionStrategy : CompletionStrategy {

    override suspend fun complete(context: CompletionStrategyContext): CompletionResult {
        // Return early if not Jenkins mode
        if (context.mode == GroovyMode.GROOVY) {
            return CompletionStrategy.notApplicable("JenkinsCompletion")
        }
        if (context.mode == GroovyMode.AUTO && !context.isJenkinsFile) {
            return CompletionStrategy.notApplicable("JenkinsCompletion")
        }

        val metadata = context.jenkinsMetadata
            ?: return CompletionStrategy.notApplicable("JenkinsCompletion")

        // After `env.` or `currentBuild.` only members make sense, and MemberAccessCompletionStrategy supplies
        // the Jenkins global-variable properties. Steps, globals and map keys would complete to invalid code
        // such as `env.sh`. A member-access context without a real dot (`sh 'ls' |`, parsed as
        // `sh('ls').<dummy>`) is still a statement position and keeps its `, key:` completions.
        val memberAccess = context.contextType as? ContextType.MemberAccess
        if (memberAccess != null && memberAccess.receiver !is Receiver.ImplicitThis) {
            // `steps.sh` (the shared-library idiom) and `this.sh` call steps through an explicit receiver.
            if (memberAccess.qualifierName in STEP_RECEIVERS) {
                return CompletionStrategy.found(
                    completions { with(JenkinsCompletionProvider) { addJenkinsStepCompletions(metadata) } },
                )
            }
            return CompletionStrategy.notApplicable("JenkinsCompletion")
        }

        val items = buildJenkinsCompletions(context, metadata)
        return CompletionStrategy.found(items)
    }

    private fun buildJenkinsCompletions(
        context: CompletionStrategyContext,
        metadata: MergedJenkinsMetadata,
    ): List<CompletionItem> {
        val blockContext = context.jenkinsBlockContext

        return completions {
            with(JenkinsCompletionProvider) {
                // Suggest parameter map keys for method calls
                addJenkinsMapKeyCompletions(
                    ctx = context.baseContext,
                    nodeAtCursor = context.nodeAtCursor,
                    astModel = context.baseContext.astModel,
                    metadata = metadata,
                    directive = blockContext?.currentBlock?.takeIf { it in metadata.directiveEntries },
                )

                // Add Jenkins step completions if allowed by block context
                val allowSteps = blockContext == null ||
                    !blockContext.isStrictDeclarative ||
                    blockContext.blockCategories.contains(DeclarativePipelineSchema.CompletionCategory.STEP) ||
                    blockContext.isInsideGroovyBody()

                if (allowSteps) {
                    addJenkinsStepCompletions(metadata)
                    if (context.baseContext.astModel.isCredentialBindingListElement(context.nodeAtCursor)) {
                        JenkinsStepCompletionProvider.getCredentialBindingCompletions(metadata).forEach { add(it) }
                    }
                }

                // Only add block-level completions when cursor is at block level (not inside method call args)
                val cursorContext = detectCursorPositionContext(
                    context.nodeAtCursor,
                    context.baseContext.astModel,
                )
                val isBlockLevel = cursorContext is CursorPositionContext.BlockLevel

                // Global variables cannot start a statement in structural declarative blocks
                // (pipeline, agent, stage, post, options, ...): offering them there is noise and
                // duplicates agent types such as `docker`. Arguments and Groovy blocks keep them.
                if (!(isBlockLevel && blockContext.isStructuralDeclarativeBlock())) {
                    addJenkinsGlobalVariables(
                        metadata = metadata,
                        jenkinsCapabilities = context.baseContext.compilationService
                            .workspaceManager.getJenkinsCapabilities(),
                    )
                }

                // Directives belong to the innermost declarative block only: `when { expression { | } }`
                // and a scripted `stage('x') {}` inside `script {}` are Groovy, not places for
                // `branch` or the `parallel` directive (which would duplicate the `parallel` step).
                blockContext?.takeIf { isBlockLevel && it.acceptsDeclarativeDirectives() }?.let {
                    addDeclarativeBlockCompletions(it, metadata)
                }
            }
        }
    }

    /**
     * Agent types, options, post conditions, directive entries (`cron`, `string`, `maven`, ...) and
     * sub-directives for the declarative block at the cursor.
     */
    private fun CompletionsBuilder.addDeclarativeBlockCompletions(
        blockContext: JenkinsBlockContext,
        metadata: MergedJenkinsMetadata,
    ) = with(JenkinsCompletionProvider) {
        val categories = blockContext.blockCategories
        if (DeclarativePipelineSchema.CompletionCategory.DECLARATIVE_OPTION in categories) {
            addJenkinsDeclarativeOptions(metadata)
        }
        if (DeclarativePipelineSchema.CompletionCategory.POST_CONDITION in categories) {
            addJenkinsPostConditionCompletions()
        }
        blockContext.currentBlock?.let { metadata.directiveEntries[it] }?.values?.forEach { entry ->
            completion {
                label(entry.name)
                kind(CompletionItemKind.Function)
                detail("Jenkins ${blockContext.currentBlock} entry (${entry.plugin})")
                entry.documentation?.let(::documentation)
                insertText(entry.name)
                sortText("0-entry-${entry.name}")
            }
        }
        blockContext.innerInstructions.forEach { instruction -> addInstruction(blockContext, instruction) }
    }

    private fun CompletionsBuilder.addInstruction(blockContext: JenkinsBlockContext, instruction: String) {
        if (instruction == "agent") {
            addAgentDirectiveCompletions()
            return
        }
        // A statement (`image 'maven'`, `reuseNode true`) takes a value, not a block.
        val isStatement = instruction in blockContext.statementInstructions
        val inWhen = blockContext.currentBlock == "when"
        val isAgentType = DeclarativePipelineSchema.CompletionCategory.AGENT_TYPE in blockContext.blockCategories
        val insert = when {
            inWhen && instruction in NO_ARGUMENT_CONDITIONS -> "$instruction()"
            isStatement -> "$instruction "
            else -> "$instruction {"
        }
        val detail = when {
            inWhen && instruction in WHEN_OPTIONS -> "Declarative option"
            inWhen -> "Declarative condition"
            isAgentType -> "Declarative agent type"
            isStatement -> "Declarative option"
            else -> "Declarative directive"
        }
        completion {
            label(instruction)
            kind(CompletionItemKind.Keyword)
            detail(detail)
            if (isAgentType) {
                documentation("Specifies where the pipeline or stage runs.")
            }
            insertText(insert)
            sortText("0-directive-$instruction")
        }
    }

    private fun CompletionsBuilder.addAgentDirectiveCompletions() {
        val forms = mapOf("agent" to "agent {", "agent any" to "agent any", "agent none" to "agent none")
        forms.forEach { (name, insert) ->
            completion {
                label(name)
                kind(CompletionItemKind.Keyword)
                detail("Declarative agent directive")
                insertText(insert)
                sortText("0-directive-$name")
            }
        }
    }
}

/**
 * Declarative blocks whose statements are fixed directives, sections or conditions, never
 * expressions. Global variables are not offered at their block level.
 *
 * Deliberately not listed: `steps`, post-condition bodies and `script` (steps), `environment`
 * (values reference `env`/`params`), `expression {}` (arbitrary Groovy) and `libraries`, whose
 * contents are not modeled yet.
 */
private val STRUCTURAL_DECLARATIVE_BLOCKS = setOf(
    "pipeline", "agent", "stages", "stage", "post", "options", "when", "triggers", "parameters", "tools",
    // Tracked since #1290: their bodies hold their own sections, directives or options.
    "parallel", "matrix", "axes", "axis", "excludes", "exclude", "input", "docker", "dockerfile", "kubernetes",
)

/**
 * Receivers whose members are the pipeline steps: `steps.sh` in shared libraries and `this.sh`.
 *
 * Deliberate limits:
 * - `script.` (a common shared-library parameter name for the pipeline object) is not a step receiver:
 *   an `Object`-typed parameter named `script` could be anything.
 * - `this.steps.|` gets no steps: its qualifier is a property expression, not a name.
 * - `steps.` offers the steps only, not global variables such as `steps.env`.
 */
private val STEP_RECEIVERS = setOf("steps", "this")

/** `when` condition combinators: their bodies hold `when` conditions, so they behave as `when` itself. */
private val WHEN_COMBINATORS = setOf("allOf", "anyOf", "not")

/** The innermost tracked block, looking through `when` combinators. */
private fun JenkinsBlockContext.effectiveInnermostBlock(): String? = enclosingBlocks.lastOrNull {
    it !in
        WHEN_COMBINATORS
}

/** `agent { node { | } }`: the declarative node agent, whose body holds `label`, `customWorkspace`. */
private fun JenkinsBlockContext.isDeclarativeNodeAgent(): Boolean =
    enclosingBlocks.lastOrNull() == "node" && "agent" in enclosingBlocks

/** True unless a tracked non-schema block (such as `expression {}`) sits inside [JenkinsBlockContext.currentBlock]. */
private fun JenkinsBlockContext.isInnermostTrackedBlock(): Boolean =
    enclosingBlocks.isEmpty() || effectiveInnermostBlock() == currentBlock

/**
 * True when the cursor sits directly in a structural declarative block (or a `when` combinator,
 * or the declarative node agent) with no Groovy body in between. A scripted `stage('x') {}`
 * inside `script {}` and `when { expression { } }` take steps and globals.
 */
private fun JenkinsBlockContext?.isStructuralDeclarativeBlock(): Boolean {
    if (this == null || !isStrictDeclarative) return false
    val block = currentBlock ?: return false
    if (block !in STRUCTURAL_DECLARATIVE_BLOCKS) return false
    if (isInsideGroovyBody()) return false
    return isInnermostTrackedBlock() || isDeclarativeNodeAgent()
}

/** The cursor is directly in a declarative block (not in Groovy nested inside one, nor in a node agent). */
private fun JenkinsBlockContext.acceptsDeclarativeDirectives(): Boolean =
    isInnermostTrackedBlock() && !isInsideGroovyBody()

/**
 * A `script {}`, `expression {}` or scripted `node {}` encloses the cursor, so Groovy statements
 * and pipeline steps apply beneath it. `agent { node { label 'x' } }` is the declarative node
 * agent, not Groovy.
 */
private fun JenkinsBlockContext.isInsideGroovyBody(): Boolean = "script" in enclosingBlocks ||
    "expression" in enclosingBlocks ||
    ("node" in enclosingBlocks && "agent" !in enclosingBlocks)

/** `when` conditions written as a call without arguments (`buildingTag()`), not as a statement or a block. */
private val NO_ARGUMENT_CONDITIONS = setOf("buildingTag", "changeRequest", "isRestartedRun")

/** `when` options that change how the conditions are evaluated; the other `when` entries are conditions. */
private val WHEN_OPTIONS = setOf("beforeAgent", "beforeInput", "beforeOptions")
