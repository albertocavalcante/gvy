// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

/** What a session may execute on behalf of its workspace. */
enum class ExecutionAuthority {
    /** The workspace is trusted: builds and servers may run. */
    GRANTED,

    /** The workspace is not trusted: nothing may run. */
    DENIED,

    /** No trust source is configured; fails closed just like [DENIED]. */
    UNCONFIGURED,
}

/** A session's current authority; read again at every gate crossing, so a change takes effect on the next operation. */
fun interface ExecutionAuthoritySource {
    /** The authority right now. */
    fun current(): ExecutionAuthority

    companion object {
        /** A source for sessions that have no trust source configured. */
        val UNCONFIGURED: ExecutionAuthoritySource = ExecutionAuthoritySource { ExecutionAuthority.UNCONFIGURED }

        /** A source for callers that have explicitly granted execution authority. */
        val GRANTED: ExecutionAuthoritySource = ExecutionAuthoritySource { ExecutionAuthority.GRANTED }

        /** A source for callers that explicitly deny execution authority. */
        val DENIED: ExecutionAuthoritySource = ExecutionAuthoritySource { ExecutionAuthority.DENIED }
    }
}

/**
 * Proof that [ExecutionGate] allowed execution. Only [ExecutionGate] constructs one: the internal constructor is a
 * Kotlin-level guarantee (JVM callers from Java or Groovy could still construct one), the same as for
 * `TrustedGradleUserHome`.
 */
class ExecutionPermit internal constructor()

/** Thrown instead of executing anything for an untrusted workspace. */
class ExecutionDeniedException : RuntimeException(ExecutionGate.DENIED_MESSAGE)

/** The single place that decides whether anything may execute: every process start and connection needs a permit. */
object ExecutionGate {
    /** The message of [ExecutionDeniedException]. */
    const val DENIED_MESSAGE = "Build import is off: this workspace is not trusted"

    /**
     * THE single decision function: a permit only for [ExecutionAuthority.GRANTED]; null for
     * [ExecutionAuthority.DENIED] and [ExecutionAuthority.UNCONFIGURED].
     */
    fun permit(authority: ExecutionAuthority): ExecutionPermit? = when (authority) {
        ExecutionAuthority.GRANTED -> ExecutionPermit()
        ExecutionAuthority.DENIED, ExecutionAuthority.UNCONFIGURED -> null
    }

    /** The permit from [permit], or throws [ExecutionDeniedException]; it makes no decision of its own. */
    fun require(authority: ExecutionAuthority): ExecutionPermit = permit(authority) ?: throw ExecutionDeniedException()
}
