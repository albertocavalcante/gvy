// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class InjectedHoverDispatcherTest {

    private fun dummyContext(): InjectedHoverContext = InjectedHoverContext(
        sourceText = "def x = 1",
        utf16Offset = 0,
        position = Position(0, 0),
        isInComment = false,
        isInString = false,
        isJenkinsFile = false,
    )

    private fun modelWith(code: String): HoverModel = HoverModel(
        kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
        signature = SignatureBlock(code),
    )

    @Test
    fun `evaluates providers in priority order and stops at first non-null result`(): Unit = runTest {
        val calls = mutableListOf<String>()
        val first = object : InjectedHoverProvider {
            override suspend fun provideHover(context: InjectedHoverContext): HoverModel? {
                calls += "first"
                return null
            }
        }
        val second = object : InjectedHoverProvider {
            override suspend fun provideHover(context: InjectedHoverContext): HoverModel {
                calls += "second"
                return modelWith("second-hit")
            }
        }
        val third = object : InjectedHoverProvider {
            override suspend fun provideHover(context: InjectedHoverContext): HoverModel {
                calls += "third"
                return modelWith("third-hit")
            }
        }

        val result = InjectedHoverDispatcher(listOf(first, second, third)).provideHover(dummyContext())
        assertEquals("second-hit", result?.signature?.code)
        assertEquals(listOf("first", "second"), calls)
    }

    @Test
    fun `returns null when all providers decline`(): Unit = runTest {
        val declining = object : InjectedHoverProvider {
            override suspend fun provideHover(context: InjectedHoverContext): HoverModel? = null
        }

        assertNull(InjectedHoverDispatcher(listOf(declining)).provideHover(dummyContext()))
        assertNull(InjectedHoverDispatcher(emptyList()).provideHover(dummyContext()))
    }

    @Test
    fun `propagates CancellationException without swallowing it`(): Unit = runTest {
        val cancelling = object : InjectedHoverProvider {
            override suspend fun provideHover(context: InjectedHoverContext): HoverModel? =
                throw CancellationException("cancelled request")
        }

        assertFailsWith<CancellationException> {
            InjectedHoverDispatcher(listOf(cancelling)).provideHover(dummyContext())
        }
    }
}
