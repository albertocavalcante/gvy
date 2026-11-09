package com.github.albertocavalcante.gvy.gls.compilation

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class ArtifactPublicationGuardTest {
    private val uri = URI.create("untitled:ownership")

    @Test
    fun `a derived candidate cannot acquire newer authority than its original source observation`() {
        val guard = ArtifactPublicationGuard()
        guard.capture(uri).use { source ->
            guard.capture(uri).use { newer ->
                assertTrue(guard.activate(newer, "newer source"))
                guard.capture(uri, source.sequence).use { retry ->
                    assertFalse(guard.activate(retry, "retired source"))
                    assertTrue(guard.commit(newer) {})
                }
            }
        }
    }

    @Test
    fun `later captured source can supersede an owner activated during input preparation`() {
        val guard = ArtifactPublicationGuard()
        guard.capture(uri).use { first ->
            guard.capture(uri).use { second ->
                assertTrue(guard.activate(first, "first"))
                assertTrue(guard.activate(second, "second"))
                assertFalse(guard.commit(first) { error("retired first owner published") })
                assertTrue(guard.commit(second) {})
            }
        }
    }

    @Test
    fun `older incompatible source cannot supersede an already selected newer owner`() {
        val guard = ArtifactPublicationGuard()
        guard.capture(uri).use { first ->
            guard.capture(uri).use { second ->
                assertTrue(guard.activate(second, "second"))
                assertFalse(guard.activate(first, "first"))
                assertTrue(guard.commit(second) {})
            }
        }
    }

    @Test
    fun `compatible preparations share publication authority without reviving invalidated work`() {
        val guard = ArtifactPublicationGuard()
        guard.capture(uri).use { first ->
            guard.capture(uri).use { second ->
                assertTrue(guard.activate(first, "same"))
                assertTrue(guard.activate(second, "same"))
                assertTrue(guard.commit(first) {})
                assertTrue(guard.commit(second) {})
                guard.invalidate(uri) {}
                assertFalse(guard.activate(first, "same"))
                assertFalse(guard.activate(second, "same"))
                assertFalse(guard.commit(second) { error("invalidated owner published") })
            }
        }
    }
}
