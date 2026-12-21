package com.anvex.core.android.runtime.pi

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The chat surface renders exactly what this reducer derives from Pi's event stream. */
class PiTranscriptReducerTest {

    private fun rec(json: String) = JSONObject(json)

    private fun assistantStart() = rec("""{"type":"message_start","message":{"role":"assistant","content":[]}}""")

    private fun delta(text: String) =
        rec("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"$text"}}""")

    private fun assistantEnd(text: String, stopReason: String = "stop") = rec(
        """{"type":"message_end","message":{"role":"assistant","stopReason":"$stopReason","content":[{"type":"text","text":"$text"}]}}""",
    )

    @Test
    fun `deltas stream and message end finalizes`() {
        val r = PiTranscriptReducer()
        r.onEvent(assistantStart())
        r.onEvent(delta("Hel"))
        r.onEvent(delta("lo"))
        assertEquals("Hello", r.streamText)
        r.onEvent(assistantEnd("Hello"))
        assertEquals("Hello", r.finalText)
        assertEquals("", r.streamText)
    }

    @Test
    fun `second message replaces stream and final text`() {
        val r = PiTranscriptReducer()
        r.onEvent(assistantStart())
        r.onEvent(delta("first"))
        r.onEvent(assistantEnd("first"))
        r.onEvent(assistantStart())
        r.onEvent(delta("second"))
        assertEquals("second", r.streamText)
        assertEquals("first", r.finalText)
        r.onEvent(assistantEnd("second"))
        assertEquals("second", r.finalText)
    }

    @Test
    fun `user message events are ignored`() {
        val r = PiTranscriptReducer()
        r.onEvent(rec("""{"type":"message_start","message":{"role":"user","content":[]}}"""))
        r.onEvent(delta("nope"))
        assertEquals("", r.streamText)
    }

    @Test
    fun `tool activity drives the status line`() {
        val r = PiTranscriptReducer()
        r.onEvent(rec("""{"type":"tool_execution_start","toolName":"bash"}"""))
        assertEquals("Running bash…", r.statusLine)
        r.onEvent(rec("""{"type":"tool_execution_end","toolName":"bash"}"""))
        assertNull(r.statusLine)
    }

    @Test
    fun `error stop reason surfaces error text`() {
        val r = PiTranscriptReducer()
        r.onEvent(assistantStart())
        r.onEvent(
            rec("""{"type":"message_end","message":{"role":"assistant","stopReason":"error","errorMessage":"boom","content":[]}}"""),
        )
        assertEquals("boom", r.errorText)
    }

    @Test
    fun `thinking deltas and message end thinking blocks accumulate`() {
        val r = PiTranscriptReducer()
        r.onEvent(assistantStart())
        r.onEvent(rec("""{"type":"message_update","assistantMessageEvent":{"type":"thinking_delta","delta":"Step 1"}}"""))
        r.onEvent(rec("""{"type":"message_update","assistantMessageEvent":{"type":"thinking_delta","delta":" done"}}"""))
        assertEquals("Step 1 done", r.streamReasoning)
        r.onEvent(
            rec(
                """{"type":"message_end","message":{"role":"assistant","stopReason":"stop","content":[{"type":"thinking","thinking":"Step 1 done"},{"type":"text","text":"Answer"}],"usage":{"input":100,"output":25,"totalTokens":125}}}""",
            ),
        )
        assertEquals("", r.streamReasoning)
        assertEquals("Step 1 done", r.finalReasoning)
        assertEquals("Answer", r.finalText)
        assertEquals(100L, r.usage?.promptTokens)
        assertEquals(25L, r.usage?.completionTokens)
        assertEquals(125L, r.usage?.totalTokens)
    }

    @Test
    fun `tool execution start and end track status cards`() {
        val r = PiTranscriptReducer()
        r.onEvent(rec("""{"type":"tool_execution_start","toolCallId":"t1","toolName":"read","args":{"path":"a.txt"}}"""))
        r.onEvent(rec("""{"type":"tool_execution_end","toolCallId":"t1","toolName":"read","isError":false}"""))
        r.onEvent(rec("""{"type":"tool_execution_start","toolCallId":"t2","toolName":"bash","args":{"command":"ls"}}"""))
        r.onEvent(rec("""{"type":"tool_execution_end","toolCallId":"t2","toolName":"bash","isError":true}"""))
        assertEquals(2, r.toolActions.size)
        assertEquals("read", r.toolActions[0].toolName)
        assertEquals("a.txt", r.toolActions[0].target)
        assertEquals(com.anvex.core.model.ActionStatus.COMPLETE, r.toolActions[0].status)
        assertEquals("bash", r.toolActions[1].toolName)
        assertEquals("ls", r.toolActions[1].target)
        assertEquals(com.anvex.core.model.ActionStatus.FAILED, r.toolActions[1].status)
    }

    @Test
    fun `stage 3 host tool targets are extracted cleanly`() {
        val r = PiTranscriptReducer()
        r.onEvent(rec("""{"type":"tool_execution_start","toolCallId":"h1","toolName":"web_search","args":{"query":"pi agent"}}"""))
        r.onEvent(rec("""{"type":"tool_execution_start","toolCallId":"h2","toolName":"web_fetch","args":{"url":"https://example.com"}}"""))
        r.onEvent(rec("""{"type":"tool_execution_start","toolCallId":"h3","toolName":"anvex_artifact","args":{"format":"pdf","outputName":"notes.pdf"}}"""))
        r.onEvent(rec("""{"type":"tool_execution_start","toolCallId":"h4","toolName":"mcp_call","args":{"server":"docs","tool":"lookup"}}"""))
        r.onEvent(rec("""{"type":"tool_execution_start","toolCallId":"h5","toolName":"anvex_memory","args":{"op":"add","text":"Concise"}}"""))
        assertEquals("pi agent", r.toolActions[0].target)
        assertEquals("https://example.com", r.toolActions[1].target)
        assertEquals("notes.pdf", r.toolActions[2].target)
        assertEquals("docs/lookup", r.toolActions[3].target)
        assertEquals("add", r.toolActions[4].target)
    }
}
