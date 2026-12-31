// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import com.github.albertocavalcante.gvy.build.ExecutionAuthority
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** The only value of the client's `execution` field that grants execution; matched exactly and case-sensitively. */
internal const val CLIENT_EXECUTION_GRANTED = "granted"

/**
 * What the launching client says about its workspace, as a session's [ExecutionAuthoritySource].
 *
 * Without [trustFromClient] the client is not asked and the authority stays [ExecutionAuthority.UNCONFIGURED], which
 * denies build execution by default. With it, the session starts [ExecutionAuthority.DENIED] and only
 * `initializationOptions.authority.execution` and the `gvy/authorityChanged` notification change that. No environment
 * variable, setting or workspace file is read.
 */
internal class SessionAuthority(private val trustFromClient: Boolean) : ExecutionAuthoritySource {
    private val value = SharedValue(
        if (trustFromClient) ExecutionAuthority.DENIED else ExecutionAuthority.UNCONFIGURED,
    )

    override fun current(): ExecutionAuthority = value.value

    /** Reads `authority.execution` from the raw initialization options; does nothing without the flag. */
    fun readInitializationOptions(options: Any?) {
        if (!trustFromClient) return
        value.set(clientExecution(member(member(options, "authority"), "execution")))
    }

    /** Reads `execution` from the notification's params and returns whether the authority changed. */
    fun readChange(params: Any?): Boolean {
        if (!trustFromClient) return false
        val next = clientExecution(member(params, "execution"))
        return value.exchange(next) != next
    }
}

/** Reads the trust-protocol keys from raw LSP `initialize` options; used by scenario option-key guards. */
fun probeInitializationAuthorityOptions(options: Any?) {
    SessionAuthority(trustFromClient = true).readInitializationOptions(options)
}

/** [ExecutionAuthority.GRANTED] only for exactly the string [CLIENT_EXECUTION_GRANTED]; anything else is denied. */
internal fun clientExecution(value: Any?): ExecutionAuthority {
    val text = when {
        value is String -> value
        value is JsonElement && value.isJsonPrimitive && value.asJsonPrimitive.isString -> value.asString
        else -> null
    }
    return if (text == CLIENT_EXECUTION_GRANTED) ExecutionAuthority.GRANTED else ExecutionAuthority.DENIED
}

/** The member [name] of a gson object or a map; null for any other shape. */
private fun member(container: Any?, name: String): Any? = when (container) {
    is JsonObject -> container.get(name)
    is Map<*, *> -> container[name]
    else -> null
}
