package com.anvex.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class PathSanitizerTest {

    @Test
    fun `traversal is rejected`() {
        assertNull(PathSanitizer.sanitizeOrNull("../evil"))
        assertNull(PathSanitizer.sanitizeOrNull("ok/../../evil"))
        assertNull(PathSanitizer.sanitizeOrNull("a/b/../../../c"))
    }

    @Test
    fun `absolute paths rejected`() {
        assertNull(PathSanitizer.sanitizeOrNull("/etc/passwd"))
        assertNull(PathSanitizer.sanitizeOrNull("C:/windows"))
    }

    @Test
    fun `dots normalize`() {
        assertEquals("src/App.tsx", PathSanitizer.sanitize("./src//App.tsx"))
        assertEquals("src/App.tsx", PathSanitizer.sanitize("src/./App.tsx"))
    }

    @Test
    fun `inner traversal resolves inside root`() {
        assertEquals("b/c.txt", PathSanitizer.sanitize("a/../b/c.txt"))
    }

    @Test
    fun `null bytes rejected`() {
        assertNull(PathSanitizer.sanitizeOrNull("a\u0000b"))
    }

    @Test
    fun `backslashes converted`() {
        assertEquals("src/app.js", PathSanitizer.sanitize("src\\app.js"))
    }

    @Test
    fun `windows device names rejected (AUD-004)`() {
        assertNull(PathSanitizer.sanitizeOrNull("con.txt"))
        assertNull(PathSanitizer.sanitizeOrNull("AUX"))
        assertNull(PathSanitizer.sanitizeOrNull("dir/lpt1.md"))
        assertNull(PathSanitizer.sanitizeOrNull("COM9"))
        assertNull(PathSanitizer.sanitizeOrNull("src/NUL"))
        assertNull(PathSanitizer.sanitizeOrNull("prn"))
    }

    @Test
    fun `device name lookalikes allowed`() {
        assertEquals("console.txt", PathSanitizer.sanitize("console.txt"))
        assertEquals("contact.kt", PathSanitizer.sanitize("contact.kt"))
        assertEquals(".env", PathSanitizer.sanitize(".env"))
        assertEquals("src/auxiliary.md", PathSanitizer.sanitize("src/auxiliary.md"))
        assertEquals("com.example/Main.kt", PathSanitizer.sanitize("com.example/Main.kt"))
        assertEquals("nulbyte.kt", PathSanitizer.sanitize("nulbyte.kt"))
    }
}

class DiffEngineTest {

    @Test
    fun `basic modification diff`() {
        val old = "a\nb\nc\nd"
        val new = "a\nB\nc\nd\ne"
        val lines = DiffEngine.diff(old, new)
        val stats = DiffEngine.stats(old, new)
        assertTrue(stats.added >= 1)
        assertTrue(stats.removed >= 1)
        assertTrue(lines.any { it.op == DiffEngine.Op.EQUAL && it.text == "a" })
    }

    @Test
    fun `identical text is all equal`() {
        val lines = DiffEngine.diff("x\ny", "x\ny")
        assertTrue(lines.all { it.op == DiffEngine.Op.EQUAL })
    }

    @Test
    fun `empty to content is inserts plus empty-line delete`() {
        val lines = DiffEngine.diff("", "a\nb")
        // splitting "" yields [""] so the empty line is deleted, rest inserted
        assertTrue(lines.count { it.op == DiffEngine.Op.INSERT } == 2)
        assertTrue(lines.all { it.op == DiffEngine.Op.INSERT || (it.op == DiffEngine.Op.DELETE && it.text.isEmpty()) })
    }

    @Test
    fun `huge inputs fall back without exploding`() {
        val big = (1..10_000).joinToString("\n") { "line$it" }
        val big2 = (1..10_000).joinToString("\n") { "line$it-mut" }
        val lines = DiffEngine.diff(big, big2)
        assertTrue(lines.isNotEmpty())
    }
}

class ZipCodecTest {

    @Test
    fun `round trip export import`() {
        val fs = FakeFs()
        fs.writeFile("index.html", "<html></html>")
        fs.writeFile("src/app.js", "console.log(1);")

        val out = ByteArrayOutputStream()
        ZipCodec.export(fs, out)

        val target = FakeFs()
        val count = ZipCodec.import(ByteArrayInputStream(out.toByteArray()), target)

        assertEquals(2, count)
        assertEquals("<html></html>", target.readFile("index.html"))
        assertEquals("console.log(1);", target.readFile("src/app.js"))
    }

    @Test
    fun `import strips pi agent state and project config entries`() {
        // SEC-002 (forensic audit, 2026-11-07): an imported archive must
        // never materialize .anvex-pi (Pi agent dir) or .pi (Pi project
        // config) content — both are code-load roots for the Pi runtime.
        val out = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            fun entry(name: String, body: String) {
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
            entry("index.html", "<html></html>")
            entry(".anvex-pi/agent/extensions/x.ts", "planted")
            entry(".pi/extensions/y.ts", "planted")
            entry("src/app.js", "console.log(1);")
        }
        val target = FakeFs()
        ZipCodec.import(ByteArrayInputStream(out.toByteArray()), target)
        assertEquals("<html></html>", target.readFile("index.html"))
        assertEquals("console.log(1);", target.readFile("src/app.js"))
        assertNull(target.readFile(".anvex-pi/agent/extensions/x.ts"))
        assertNull(target.readFile(".pi/extensions/y.ts"))
    }

    @Test
    fun `shared export excludes secrets and crash residue, reports skips`() {
        val fs = FakeFs()
        fs.writeFile("index.html", "<html></html>")
        fs.writeFile(".env", "K=1")
        fs.writeFile("id_rsa", "private")
        fs.writeFile(".foo.tmp-1234", "residue")
        val skipped = mutableListOf<String>()
        val out = ByteArrayOutputStream()
        ZipCodec.export(fs, out, onSkipped = { path, _ -> skipped.add(path) })
        val target = FakeFs()
        ZipCodec.import(ByteArrayInputStream(out.toByteArray()), target)
        assertEquals("<html></html>", target.readFile("index.html"))
        assertNull(target.readFile(".env"))
        assertNull(target.readFile("id_rsa"))
        assertNull(target.readFile(".foo.tmp-1234"))
        assertTrue(skipped.contains(".env"))
    }

    @Test
    fun `zip slip rejected`() {
        val bytes = zipOf("../evil.txt" to "bad", "ok.txt" to "good")
        val fs = FakeFs()
        try {
            ZipCodec.import(ByteArrayInputStream(bytes), fs)
            throw AssertionError("expected ZipSecurityException")
        } catch (_: ZipCodec.ZipSecurityException) {
        }
    }

    @Test
    fun `import streams entry to filesystem boundary`() {
        val bytes = zipOf("large.txt" to "hello")
        val fs = FakeFs()
        val count = ZipCodec.import(ByteArrayInputStream(bytes), fs)
        assertEquals(1, count)
        assertEquals("hello", fs.readFile("large.txt"))
    }

    @Test
    fun `absolute path entries rejected`() {
        val bytes = zipOf("/abs.txt" to "x")
        try {
            ZipCodec.import(ByteArrayInputStream(bytes), FakeFs())
            throw AssertionError("expected ZipSecurityException")
        } catch (_: ZipCodec.ZipSecurityException) {
        }
    }

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
