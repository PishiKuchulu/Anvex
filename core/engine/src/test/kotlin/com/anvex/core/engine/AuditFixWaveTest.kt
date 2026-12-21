package com.anvex.core.engine

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the 2026-11-03 audit fix wave (engine partition):
 * ZIP pre-validation.
 */
class AuditFixWaveTest {

    // ---- ZIP writer validates before the first byte (Logic: ArtifactPackager) ----

    @Test
    fun zipToRejectsDuplicatesBeforeWritingAnyByte() {
        val out = ByteArrayOutputStream()
        val files = listOf(
            ArtifactFileSpec("a.txt", "one".toByteArray()),
            ArtifactFileSpec("./a.txt", "two".toByteArray()),
        )
        var threw = false
        try {
            ArtifactPackager.zipTo("x.zip", files.asSequence(), out)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, out.size())
    }
}
