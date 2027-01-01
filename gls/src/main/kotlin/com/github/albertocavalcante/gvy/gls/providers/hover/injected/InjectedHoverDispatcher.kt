// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel

/**
 * Evaluates [InjectedHoverProvider] instances in priority order ahead of host AST hover strategies.
 */
class InjectedHoverDispatcher(private val providers: List<InjectedHoverProvider> = DEFAULT_PROVIDERS) {
    suspend fun provideHover(context: InjectedHoverContext): HoverModel? {
        for (provider in providers) {
            val model = provider.provideHover(context)
            if (model != null) return model
        }
        return null
    }

    companion object {
        val DEFAULT_PROVIDERS: List<InjectedHoverProvider> = listOf(
            DocLinkInjectedHover,
            JenkinsCronInjectedHover,
            RegexInjectedHover,
        )
    }
}
