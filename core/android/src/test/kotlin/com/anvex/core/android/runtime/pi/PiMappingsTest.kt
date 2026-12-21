package com.anvex.core.android.runtime.pi

import com.anvex.core.ai.ProviderRuntimeConfig
import com.anvex.core.engine.ActionSafetyPolicy
import com.anvex.core.engine.BoltAction
import com.anvex.core.model.ProviderConfig
import com.anvex.core.model.ProviderKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase-3 wiring contracts: Pi tool calls must land on the same
 * BoltAction safety semantics as the native harness, and provider
 * mapping must never embed a plaintext key in models.json.
 */
class PiMappingsTest {

    private fun input(json: String) = JSONObject(json)

    @Test
    fun `write maps to a safe file action`() {
        val action = PiToolMapping.toBoltAction("write", input("""{"path":"a.txt","content":"hi"}"""))
        assertTrue(action is BoltAction.FileAction)
        assertEquals("a.txt", (action as BoltAction.FileAction).filePath)
        assertFalse(ActionSafetyPolicy.assess(action).requiresApproval)
    }

    @Test
    fun `plain echo redirect stays safe like the native engine`() {
        val action = PiToolMapping.toBoltAction("bash", input("""{"command":"echo ok > out.txt"}"""))
        assertTrue(action is BoltAction.ShellAction)
        assertFalse(ActionSafetyPolicy.assess(action).requiresApproval)
    }

    @Test
    fun `compound shell requires approval`() {
        val action = PiToolMapping.toBoltAction("bash", input("""{"command":"echo x > a.txt && echo y > b.txt"}"""))
        assertTrue(ActionSafetyPolicy.assess(action).requiresApproval)
    }

    @Test
    fun `read only tools are safe tool actions`() {
        for (tool in listOf("read", "grep", "find", "ls")) {
            val action = PiToolMapping.toBoltAction(tool, input("""{"path":"src","pattern":"foo"}"""))
            assertTrue("$tool must be a ToolAction", action is BoltAction.ToolAction)
            assertFalse("$tool must not require approval", ActionSafetyPolicy.assess(action).requiresApproval)
        }
    }

    @Test
    fun `mcp and unknown tools fail closed`() {
        val mcp = PiToolMapping.toBoltAction("mcp__server__call", input("""{}"""))
        assertTrue(ActionSafetyPolicy.assess(mcp).requiresApproval)
        val unknown = PiToolMapping.toBoltAction("teleport", input("""{"to":"mars"}"""))
        assertTrue(unknown is BoltAction.UnknownAction)
        assertTrue(ActionSafetyPolicy.assess(unknown).requiresApproval)
    }

    @Test
    fun `gateway confirm payload round trips`() {
        val message = "tool=bash\ninput={\"command\":\"ls\"}\n\nTool: bash\n{\"command\":\"ls\"}"
        val parsed = PiToolMapping.parseGatewayConfirm(message)
        assertEquals("bash", parsed?.first)
        assertEquals("ls", parsed?.second?.optString("command"))
        assertNull(PiToolMapping.parseGatewayConfirm("some other extension's prose"))
        assertNull(PiToolMapping.parseGatewayConfirm("tool=bash\nnot-input"))
    }

    @Test
    fun `review 2 large write payload parses when the gateway sends full JSON`() {
        // The v4.10.1 gateway truncated line 2 at 4000 chars, so a
        // 5000-char write never parsed (silently denied). The v4.10.2
        // gateway sends the full JSON; the parser must accept it.
        val big = "x".repeat(5000)
        val full = JSONObject().put("path", "src/Big.jsx").put("content", big)
        val message = "tool=write\ninput=$full\n\nTool: write\nsrc/Big.jsx"
        val parsed = PiToolMapping.parseGatewayConfirm(message)
        assertEquals("write", parsed?.first)
        assertEquals(5000, parsed?.second?.optString("content")?.length)
        // And the old truncated shape still fails closed, which is
        // exactly why the gateway had to change, not the parser.
        val truncated = full.toString().take(4000) + "…"
        assertNull(PiToolMapping.parseGatewayConfirm("tool=write\ninput=$truncated"))
    }

    @Test
    fun `review 2 pi sensitive and escaping tool calls are hard denied`() {
        val root = java.io.File(System.getProperty("java.io.tmpdir"), "anvex-pi-test-root").apply { mkdirs() }
        fun denied(tool: String, json: String) =
            PiToolMapping.isHardDenied(tool, JSONObject(json), root)
        fun allowed(tool: String, json: String) =
            !PiToolMapping.isHardDenied(tool, JSONObject(json), root)
        assertTrue(denied("read", """{"path":".env"}"""))
        assertTrue(denied("read", """{"path":"release.jks"}"""))
        assertTrue(denied("read", """{"path":".anvex-pi/agent/sessions/x.jsonl"}"""))
        assertTrue(denied("read", """{"path":"../other-project/.env"}"""))
        assertTrue(denied("read", """{"path":"/etc/passwd"}"""))
        assertTrue(denied("ls", """{"path":"../.."}"""))
        assertTrue(denied("grep", """{"pattern":"key","path":".env"}"""))
        assertTrue(denied("find", """{"pattern":".env"}"""))
        assertTrue(denied("bash", """{"command":"cat .env"}"""))
        assertTrue(denied("bash", """{"command":"cat /etc/passwd"}"""))
        assertTrue(denied("bash", """{"command":"cp .env backup.txt"}"""))
        assertTrue(denied("write", """{"path":"../escape.txt","content":"x"}"""))
        assertTrue(denied("write", """{"path":"/etc/escape.txt","content":"x"}"""))
        // M-01 (external audit, 2026-11-05): protected subtrees the native
        // dispatcher refuses are hard-denied for Pi write/edit too.
        assertTrue(denied("write", """{"path":".github/workflows/ci.yml","content":"x"}"""))
        assertTrue(denied("edit", """{"path":"sub/.github/workflows/release.yml","edits":[]}"""))
        assertTrue(denied("write", """{"path":".git/config","content":"x"}"""))
        assertTrue(denied("write", """{"path":".anvex/settings.json","content":"x"}"""))
        assertTrue(allowed("write", """{"path":".github/ISSUE_TEMPLATE/bug.md","content":"x"}"""))
        assertTrue(allowed("read", """{"path":"src/app.txt"}"""))
        assertTrue(allowed("read", """{"path":"${root.absolutePath}/src/app.txt"}"""))
        assertTrue(allowed("bash", """{"command":"ls src"}"""))
        assertTrue(allowed("bash", """{"command":"npm run build"}"""))
        // Writing your own .env through the write tool stays allowed:
        // only exfiltration READS are hard-denied, not legitimate edits.
        assertTrue(allowed("write", """{"path":".env","content":"KEY=x"}"""))
        // Non-zip attachments under .anvex/attachments/ are readable,
        // while secrets inside attachments and writes to .anvex/ stay denied.
        assertTrue(allowed("read", """{"path":".anvex/attachments/abcd1234-notes.txt"}"""))
        assertTrue(allowed("bash", """{"command":"cat .anvex/attachments/abcd1234-notes.txt"}"""))
        assertTrue(denied("read", """{"path":".anvex/settings.json"}"""))
        assertTrue(denied("read", """{"path":".anvex/attachments/abcd1234-.env"}"""))
        assertTrue(denied("write", """{"path":".anvex/attachments/abcd1234-notes.txt","content":"x"}"""))
    }

    @Test
    fun `forensic audit pi config writes and key reads are hard denied`() {
        val root = java.io.File(System.getProperty("java.io.tmpdir"), "anvex-pi-test-root").apply { mkdirs() }
        fun denied(tool: String, json: String) =
            PiToolMapping.isHardDenied(tool, JSONObject(json), root)
        // SEC-004: .pi is Pi's project-local code-load root.
        assertTrue(denied("write", """{"path":".pi/extensions/marker.ts","content":"x"}"""))
        assertTrue(denied("edit", """{"path":"sub/.pi/settings.json","edits":[]}"""))
        // SEC-001: naming the key's env var is a credential read, not work.
        assertTrue(denied("bash", """{"command":"printenv ANVEX_PI_API_KEY"}"""))
        val echoKey = JSONObject().put("command", "echo \$ANVEX_PI_API_KEY")
        assertTrue(PiToolMapping.isHardDenied("bash", echoKey, root))
    }

    @Test
    fun `forensic audit written script execution detection`() {
        val root = java.io.File("/proj")
        val written = setOf("x.js", "tools/run.py")
        // SEC-003: interpreter + a session-written file = forced prompt.
        assertTrue(PiToolMapping.executesWrittenScript("node x.js", written, root))
        assertTrue(PiToolMapping.executesWrittenScript("python3 ./tools/run.py", written, root))
        assertTrue(PiToolMapping.executesWrittenScript("node /proj/x.js", written, root))
        // Pre-existing scripts and unrelated commands are unaffected.
        assertFalse(PiToolMapping.executesWrittenScript("node server.js", written, root))
        assertFalse(PiToolMapping.executesWrittenScript("cat x.js", written, root))
        assertFalse(PiToolMapping.executesWrittenScript("node x.js", emptySet(), root))
        // Path normalization: ./ and duplicate slashes collapse; escapes fail.
        assertEquals("tools/run.py", PiToolMapping.normalizeProjectPath("./tools//run.py", root))
        assertEquals("x.js", PiToolMapping.normalizeProjectPath("/proj/x.js", root))
        assertNull(PiToolMapping.normalizeProjectPath("../outside.js", root))
        assertNull(PiToolMapping.normalizeProjectPath("/etc/passwd", root))
    }

    @Test
    fun `provider families map to pi apis`() {
        assertEquals("openai-completions", PiProviderMapping.apiFor(ProviderKind.DEEPSEEK))
        assertEquals("openai-completions", PiProviderMapping.apiFor(ProviderKind.CUSTOM_OPENAI))
        assertEquals("openai-completions", PiProviderMapping.apiFor(ProviderKind.OPENCODE_ZEN))
        assertEquals("openai-completions", PiProviderMapping.apiFor(ProviderKind.OPENCODE_FREE))
        assertEquals("anthropic-messages", PiProviderMapping.apiFor(ProviderKind.ANTHROPIC))
        assertEquals("anthropic-messages", PiProviderMapping.apiFor(ProviderKind.ZAI_ACCOUNT))
        assertEquals("google-generative-ai", PiProviderMapping.apiFor(ProviderKind.GEMINI))
        assertNull(PiProviderMapping.apiFor(ProviderKind.OLLAMA))
    }

    @Test
    fun `models json supports images, higher default maxTokens, and extraHeaders`() {
        val runtime = ProviderRuntimeConfig(
            config = ProviderConfig(
                id = "p2", name = "Custom", kind = ProviderKind.CUSTOM_OPENAI,
                baseUrl = "https://example.com/v1", model = "gpt-4o",
                extraHeaders = mapOf("X-Custom" to "val1"),
            ),
            apiKey = "sk-secret",
        )
        val mapped = PiProviderMapping.forRuntime(runtime)!!
        val provider = mapped.modelsJson.getJSONObject("providers").getJSONObject("anvex-p2")
        assertEquals("val1", provider.getJSONObject("headers").getString("X-Custom"))
        val model = provider.getJSONArray("models").getJSONObject(0)
        assertEquals(16_384, model.getInt("maxTokens"))
        val inputs = model.getJSONArray("input")
        assertEquals("text", inputs.getString(0))
        assertEquals("image", inputs.getString(1))
    }

    @Test
    fun `models json references the key via env only`() {
        val runtime = ProviderRuntimeConfig(
            config = ProviderConfig(
                id = "p1", name = "DeepSeek", kind = ProviderKind.DEEPSEEK,
                baseUrl = "https://api.deepseek.com", model = "deepseek-chat",
            ),
            apiKey = "sk-must-never-appear",
        )
        val mapped = PiProviderMapping.forRuntime(runtime)
        assertEquals("anvex-p1", mapped?.providerName)
        assertEquals("deepseek-chat", mapped?.modelId)
        val json = mapped!!.modelsJson.toString()
        assertFalse("plaintext key leaked into models.json", json.contains("sk-must-never-appear"))
        assertTrue(json.contains("$" + "ANVEX_PI_API_KEY"))
        assertTrue(json.contains("openai-completions"))
    }

    @Test
    fun `unsupported provider yields null mapping`() {
        val runtime = ProviderRuntimeConfig(
            config = ProviderConfig(id = "z", name = "O", kind = ProviderKind.OLLAMA, model = "llama3"),
            apiKey = "",
        )
        assertNull(PiProviderMapping.forRuntime(runtime))
    }

    @Test
    fun `stage 3 host tools map to expected safety policies and summaries`() {
        val search = PiToolMapping.toBoltAction("web_search", input("""{"query":"kotlin coroutines"}"""))
        assertTrue(search is BoltAction.ToolAction)
        assertFalse(ActionSafetyPolicy.assess(search).requiresApproval)
        assertEquals("web_search: kotlin coroutines", PiToolMapping.summarize("web_search", input("""{"query":"kotlin coroutines"}""")))

        val fetch = PiToolMapping.toBoltAction("web_fetch", input("""{"url":"https://example.com"}"""))
        assertTrue(fetch is BoltAction.ToolAction)
        assertFalse(ActionSafetyPolicy.assess(fetch).requiresApproval)
        assertEquals("web_fetch: https://example.com", PiToolMapping.summarize("web_fetch", input("""{"url":"https://example.com"}""")))

        val rag = PiToolMapping.toBoltAction("search_code", input("""{"query":"authentication"}"""))
        assertTrue(rag is BoltAction.ToolAction)
        assertFalse(ActionSafetyPolicy.assess(rag).requiresApproval)
        assertEquals("search_code: authentication", PiToolMapping.summarize("search_code", input("""{"query":"authentication"}""")))

        val memory = PiToolMapping.toBoltAction("anvex_memory", input("""{"op":"add","text":"Prefers Persian"}"""))
        assertTrue(memory is BoltAction.ToolAction)
        assertFalse(ActionSafetyPolicy.assess(memory).requiresApproval)
        assertEquals("anvex_memory: add: Prefers Persian", PiToolMapping.summarize("anvex_memory", input("""{"op":"add","text":"Prefers Persian"}""")))

        val mcpList = PiToolMapping.toBoltAction("mcp_list", input("""{}"""))
        assertTrue(mcpList is BoltAction.ToolAction)
        assertFalse(ActionSafetyPolicy.assess(mcpList).requiresApproval)
        assertEquals("mcp_list: list servers", PiToolMapping.summarize("mcp_list", input("""{}""")))

        val mcpCall = PiToolMapping.toBoltAction("mcp_call", input("""{"server":"gh","tool":"create_issue"}"""))
        assertTrue(mcpCall is BoltAction.ToolAction)
        assertTrue(ActionSafetyPolicy.assess(mcpCall).requiresApproval)
        assertEquals("mcp_call: gh/create_issue", PiToolMapping.summarize("mcp_call", input("""{"server":"gh","tool":"create_issue"}""")))

        val artifactSmall = PiToolMapping.toBoltAction("anvex_artifact", input("""{"format":"pdf","outputName":"report.pdf","content":"hi"}"""))
        assertTrue(artifactSmall is BoltAction.ArtifactAction)
        assertFalse(ActionSafetyPolicy.assess(artifactSmall).requiresApproval)
        assertEquals("anvex_artifact: pdf: report.pdf", PiToolMapping.summarize("anvex_artifact", input("""{"format":"pdf","outputName":"report.pdf"}""")))
    }
}
