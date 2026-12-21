package com.anvex.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the 2026-10-23 external review findings
 * (SEC-03, SEC-11, BUG-11). Legacy ActionDispatcher/ContextBuilder tests were
 * removed with the Bolt-XML engine.
 */
class ExternalReviewRegressionTest {

    // ------------------------------------------------------------- SEC-03

    @Test
    fun `SEC-03 assessor bypass table now requires approval`() {
        val approval = ActionSafetyPolicy.Risk.REQUIRES_APPROVAL
        listOf(
            "/bin/rm -rf build",
            "env rm -rf .",
            "busybox rm -rf .",
            "xargs rm -rf",
            "rm\${IFS}-rf\${IFS}build",
            "rm -f *",
            "rm *",
            "find . -delete",
            "git -C . reset --hard",
            "git checkout -- .",
            "git push --force",
            "echo hi > ../../x",
            "echo hi > ~/.bashrc",
        ).forEach { cmd ->
            assertEquals("expected approval for: $cmd", approval, ActionSafetyPolicy.assess(cmd).risk)
        }
    }

    @Test
    fun `SEC-03 everyday commands stay safe`() {
        val safe = ActionSafetyPolicy.Risk.SAFE
        listOf(
            "ls src",
            "cat package.json",
            "echo hello > note.txt",
            "echo hello >> note.txt",
            "git status",
            "git checkout -b feature",
            "git commit -m init",
            "mv a.txt b.txt",
            "rm old.txt",
            "npm run build",
        ).forEach { cmd ->
            assertEquals("expected SAFE for: $cmd", safe, ActionSafetyPolicy.assess(cmd).risk)
        }
    }

    // ------------------------------------------------------------- SEC-11

    @Test
    fun `SEC-11 bidi override in a path segment is rejected`() {
        assertEquals(null, PathSanitizer.sanitizeOrNull("evil\u202Etxt.exe"))
    }

    // ------------------------------------------------------------- BUG-11

    @Test
    fun `BUG-11 export filter drops junk but keeps user files`() {
        assertFalse(ZipCodec.isExportable("node_modules/pkg/index.js"))
        assertFalse(ZipCodec.isExportable(".git/config"))
        assertFalse(ZipCodec.isExportable("build/outputs/app.apk"))
        assertFalse(ZipCodec.isExportable(".anvex-shell-123.log"))
        assertTrue(ZipCodec.isExportable("src/main.kt"))
        assertTrue(ZipCodec.isExportable(".anvex/attachments/photo.png"))
        assertTrue(ZipCodec.isExportable("core/src/build/notes.txt"))
    }
}
