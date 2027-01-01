// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel

/**
 * Provides hover cards for embedded / injected micro-languages inside Groovy source
 * (e.g. Groovydoc `{@link}` targets, Groovy regex literals, Jenkins cron schedules).
 *
 * Implementations must remain compiler-free and return a [HoverModel] with a tight [HoverModel.range].
 */
interface InjectedHoverProvider {
    suspend fun provideHover(context: InjectedHoverContext): HoverModel?
}
