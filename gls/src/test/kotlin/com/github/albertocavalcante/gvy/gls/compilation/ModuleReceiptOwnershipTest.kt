package com.github.albertocavalcante.gvy.gls.compilation

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModuleReceiptOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `a new main compilation cannot expose a module from an older source`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val compiler = fixture.service.getWorkspaceCompiler()
        assertTrue(compiler.compileWorkspace().success)
        assertNotNull(compiler.getResolvedModule(fixture.uri))

        val newer = "class Example { String currentMember }"
        assertTrue(fixture.service.compile(fixture.uri, newer).isSuccess)
        fixture.assertPublished(newer, "currentMember")

        assertNull(compiler.getResolvedModule(fixture.uri), "The current source has no compatible workspace module")
    }
}
