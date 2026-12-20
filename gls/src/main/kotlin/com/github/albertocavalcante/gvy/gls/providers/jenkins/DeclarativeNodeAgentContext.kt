// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.jenkins

import com.github.albertocavalcante.groovyparser.ast.DirectCall
import com.github.albertocavalcante.gvy.jenkins.metadata.declarative.DeclarativePipelineSchema

private const val MIN_NODE_AGENT_PATH_LENGTH = 3

/** Only a direct Declarative `agent { node { ... } }` qualifies, not the scripted `node(...)` step. */
internal fun List<DirectCall>.isDeclarativeNodeAgentPath(): Boolean {
    if (size < MIN_NODE_AGENT_PATH_LENGTH || first().name != "pipeline") return false
    // TODO(#607): the upstream parser also accepts the braced label alias; model that form separately.
    val agent = this[lastIndex - 1]
    val node = last()
    if (agent.name != "agent" || node.name != "node") return false
    // Structural path blocks are closure-only; stage is the exception, with its name argument.
    return all { it.name == "stage" || it.closureOnly } &&
        zipWithNext().all { (parent, child) ->
            child.name in DeclarativePipelineSchema.getInnerInstructions(parent.name)
        }
}
