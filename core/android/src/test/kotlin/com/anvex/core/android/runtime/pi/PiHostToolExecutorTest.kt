package com.anvex.core.android.runtime.pi

import com.anvex.core.ai.mcp.McpServerConfig
import com.anvex.core.ai.mcp.McpToolInfo
import com.anvex.core.android.runtime.rag.RagHit
import com.anvex.core.android.tools.AgentToolExecutor
import com.anvex.core.engine.memory.MemoryEngine
import com.anvex.core.model.MemoryItem
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiHostToolExecutorTest {

    @Test
    fun `memory add update forget and secret rejection work`() = runBlocking {
        var items = emptyList<MemoryItem>()
        var seq = 0
        val executor = PiHostToolExecutor(
            projectId = "p1",
            toolsConfig = PiEngine.AnvexToolsConfig(memory = true),
            applyMemory = { directives ->
                val out = MemoryEngine.apply(items, directives, 1000L) { "mem00${++seq}" }
                items = out.items
                out
            },
        )

        val addRes = executor.invoke(
            "anvex_memory",
            JSONObject().put("op", "add").put("text", "Prefers Persian answers").put("category", "preference"),
        )
        assertTrue(addRes.ok)
        assertEquals(1, items.size)

        val secretRes = executor.invoke(
            "anvex_memory",
            JSONObject().put("op", "add").put("text", "api_key=sk-1234567890abcdefghijklmnop"),
        )
        assertFalse(secretRes.ok)
        assertEquals(1, items.size)

        val updRes = executor.invoke(
            "anvex_memory",
            JSONObject().put("op", "update").put("id", "mem001").put("text", "Prefers concise Persian answers"),
        )
        assertTrue(updRes.ok)
        assertEquals("Prefers concise Persian answers", items.single().text)

        val forgetRes = executor.invoke(
            "anvex_memory",
            JSONObject().put("op", "forget").put("id", "mem001"),
        )
        assertTrue(forgetRes.ok)
        assertTrue(items.isEmpty())
        assertEquals("+1 saved · 1 updated · 1 forgotten", executor.memoryNote())
    }

    @Test
    fun `web search taints turn so memory add is blocked but forget is allowed`() = runBlocking {
        var items = listOf(
            MemoryItem(id = "abc12345", text = "Old note", createdAt = 1L, updatedAt = 1L),
        )
        val executor = PiHostToolExecutor(
            projectId = "p1",
            toolsConfig = PiEngine.AnvexToolsConfig(memory = true, web = true),
            applyMemory = { directives ->
                val out = MemoryEngine.apply(items, directives, 2000L) { "new999" }
                items = out.items
                out
            },
            webExecutor = { action ->
                AgentToolExecutor.ToolResult(true, "1. Example result for ${action.argument}")
            },
        )

        val searchRes = executor.invoke("web_search", JSONObject().put("query", "anvex"))
        assertTrue(searchRes.ok)
        assertTrue(searchRes.text.startsWith("<untrusted_web_result>"))
        assertTrue(searchRes.text.endsWith("</untrusted_web_result>"))

        val blockedAdd = executor.invoke("anvex_memory", JSONObject().put("op", "add").put("text", "Injected preference"))
        assertFalse(blockedAdd.ok)
        assertTrue(blockedAdd.text.contains("untrusted", ignoreCase = true))

        val blockedUpdate = executor.invoke(
            "anvex_memory",
            JSONObject().put("op", "update").put("id", "abc123").put("text", "Injected edit"),
        )
        assertFalse(blockedUpdate.ok)

        val allowedForget = executor.invoke("anvex_memory", JSONObject().put("op", "forget").put("id", "abc123"))
        assertTrue(allowedForget.ok)
        assertTrue(items.isEmpty())
    }

    @Test
    fun `rag search formats hits and disabled capabilities fail closed`() = runBlocking {
        val executor = PiHostToolExecutor(
            projectId = "proj-1",
            toolsConfig = PiEngine.AnvexToolsConfig(rag = true),
            ragSearch = { pid, query, limit ->
                assertEquals("proj-1", pid)
                assertEquals("login", query)
                assertEquals(3, limit)
                listOf(RagHit("c1", "src/Auth.kt", 10, 22, 0.1234f, "fun login() {}"))
            },
        )

        val ragRes = executor.invoke("search_code", JSONObject().put("query", "login").put("limit", 3))
        assertTrue(ragRes.ok)
        assertTrue(ragRes.text.contains("src/Auth.kt:10-22 (distance=0.123)"))
        assertTrue(ragRes.text.contains("fun login() {}"))

        assertFalse(executor.invoke("web_search", JSONObject().put("query", "x")).ok)
        assertFalse(executor.invoke("mcp_list", JSONObject()).ok)
        assertFalse(executor.invoke("anvex_memory", JSONObject().put("op", "add").put("text", "x")).ok)
        assertFalse(executor.invoke("unknown_tool", JSONObject()).ok)
        assertNull(executor.memoryNote())
    }

    @Test
    fun `mcp list and call wrap output and taint memory writes`() = runBlocking {
        val server = McpServerConfig(
            id = "srv1",
            name = "Docs",
            url = "https://mcp.example.com",
            enabled = true,
            allowCalls = true,
            tools = listOf(McpToolInfo("find_doc", "Search docs")),
        )
        val executor = PiHostToolExecutor(
            projectId = "p1",
            toolsConfig = PiEngine.AnvexToolsConfig(memory = true, mcp = true),
            mcpServersProvider = { listOf(server) },
            mcpCaller = { s, t, _ -> AgentToolExecutor.ToolResult(true, "Doc result from $s/$t") },
        )

        val listRes = executor.invoke("mcp_list", JSONObject())
        assertTrue(listRes.ok)
        assertTrue(listRes.text.contains("Docs (id=srv1, allowCalls=true)"))
        assertTrue(listRes.text.contains("find_doc: Search docs"))

        val callRes = executor.invoke(
            "mcp_call",
            JSONObject().put("server", "srv1").put("tool", "find_doc").put("argumentsJson", "{}"),
        )
        assertTrue(callRes.ok)
        assertTrue(callRes.text.contains("<untrusted_mcp_result server=\"srv1\">"))
        assertTrue(callRes.text.contains("Doc result from srv1/find_doc"))

        val blocked = executor.invoke("anvex_memory", JSONObject().put("op", "add").put("text", "Untrusted fact"))
        assertFalse(blocked.ok)
    }
}
