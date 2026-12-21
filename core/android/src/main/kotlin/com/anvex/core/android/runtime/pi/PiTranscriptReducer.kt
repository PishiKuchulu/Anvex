package com.anvex.core.android.runtime.pi

import com.anvex.core.model.ActionStatus
import com.anvex.core.model.Usage
import org.json.JSONObject

/**
 * Reduces Pi's JSONL event stream into chat-shaped state:
 *  - [streamText]: the in-flight assistant message's text (for the
 *    streaming bubble), reset at each new assistant message;
 *  - [streamReasoning]: live extended-thinking / reasoning text;
 *  - [statusLine]: the tool currently running, if any;
 *  - [finalText]: the text of the last non-empty COMPLETED assistant message;
 *  - [finalReasoning]: accumulated reasoning blocks across the turn;
 *  - [usage]: accumulated token usage across assistant messages in the turn;
 *  - [toolActions]: ordered tool-call records for live and persisted UI cards;
 *  - [errorText]: provider/agent error text when a message ends in an
 *    error stop reason.
 * Pure and deterministic — unit-tested on the JVM with canned records.
 */
class PiTranscriptReducer {

    data class ToolCallUi(
        val id: String,
        val toolName: String,
        val target: String? = null,
        val status: ActionStatus = ActionStatus.RUNNING,
    )

    var streamText: String = ""
        private set
    var streamReasoning: String = ""
        private set
    var statusLine: String? = null
        private set
    var finalText: String = ""
        private set
    var finalReasoning: String = ""
        private set
    var usage: Usage? = null
        private set
    var errorText: String? = null
        private set

    val toolActions: List<ToolCallUi>
        get() = toolOrder.mapNotNull { toolMap[it] }

    private val buffer = StringBuilder()
    private val thinkingBuffer = StringBuilder()
    private val reasoningAll = StringBuilder()
    private val toolOrder = ArrayList<String>()
    private val toolMap = LinkedHashMap<String, ToolCallUi>()
    private var inAssistantMessage = false

    fun onEvent(record: JSONObject) {
        when (record.optString("type")) {
            "message_start" -> {
                val role = record.optJSONObject("message")?.optString("role")
                inAssistantMessage = role == "assistant"
                if (inAssistantMessage) {
                    buffer.setLength(0)
                    thinkingBuffer.setLength(0)
                    streamText = ""
                    streamReasoning = ""
                }
            }
            "message_update" -> {
                if (!inAssistantMessage) return
                val ev = record.optJSONObject("assistantMessageEvent") ?: return
                when (ev.optString("type")) {
                    "text_delta" -> {
                        buffer.append(ev.optString("delta"))
                        streamText = buffer.toString()
                    }
                    "thinking_delta" -> {
                        thinkingBuffer.append(ev.optString("delta"))
                        streamReasoning = thinkingBuffer.toString()
                    }
                }
            }
            "message_end" -> {
                val message = record.optJSONObject("message") ?: return
                if (message.optString("role") != "assistant") return
                inAssistantMessage = false
                val text = extractText(message)
                if (text.isNotBlank()) finalText = text
                val thought = extractThinking(message)
                if (thought.isNotBlank()) {
                    if (reasoningAll.isNotEmpty()) reasoningAll.append("\n\n")
                    reasoningAll.append(thought)
                    finalReasoning = reasoningAll.toString()
                }
                message.optJSONObject("usage")?.let { u ->
                    val input = u.optLong("input", 0L)
                    val output = u.optLong("output", 0L)
                    val total = u.optLong("totalTokens", input + output)
                    if (input > 0L || output > 0L || total > 0L) {
                        val cur = usage
                        usage = Usage(
                            promptTokens = (cur?.promptTokens ?: 0L) + input,
                            completionTokens = (cur?.completionTokens ?: 0L) + output,
                            totalTokens = (cur?.totalTokens ?: 0L) + total,
                        )
                    }
                }
                if (message.optString("stopReason") == "error") {
                    errorText = message.optString("errorMessage").ifBlank { "The provider reported an error." }
                }
                streamText = ""
                streamReasoning = ""
                buffer.setLength(0)
                thinkingBuffer.setLength(0)
            }
            "tool_execution_start" -> {
                val toolName = record.optString("toolName")
                val id = record.optString("toolCallId").ifBlank { "tool-${toolOrder.size}" }
                val args = record.optJSONObject("args")
                val target = args?.let {
                    it.optString("path")
                        .ifBlank { it.optString("command") }
                        .ifBlank { it.optString("pattern") }
                        .ifBlank { it.optString("query") }
                        .ifBlank { it.optString("url") }
                        .ifBlank { it.optString("outputName") }
                        .ifBlank {
                            listOf(it.optString("server"), it.optString("tool"))
                                .filter { s -> s.isNotBlank() }
                                .joinToString("/")
                        }
                        .ifBlank { it.optString("op") }
                }?.takeIf { it.isNotBlank() }
                if (!toolMap.containsKey(id)) toolOrder.add(id)
                toolMap[id] = ToolCallUi(id = id, toolName = toolName, target = target, status = ActionStatus.RUNNING)
                statusLine = "Running $toolName…"
            }
            "tool_execution_end" -> {
                val toolName = record.optString("toolName")
                val isError = record.optBoolean("isError")
                val nextStatus = if (isError) ActionStatus.FAILED else ActionStatus.COMPLETE
                val rawId = record.optString("toolCallId")
                val matchId = when {
                    rawId.isNotBlank() && toolMap.containsKey(rawId) -> rawId
                    else -> toolOrder.lastOrNull { id ->
                        val entry = toolMap[id]
                        entry != null && entry.toolName == toolName && entry.status == ActionStatus.RUNNING
                    }
                }
                if (matchId != null) {
                    toolMap[matchId]?.let { toolMap[matchId] = it.copy(status = nextStatus) }
                }
                statusLine = null
            }
            "agent_settled" -> {
                statusLine = null
            }
        }
    }

    private fun extractText(message: JSONObject): String {
        val content = message.optJSONArray("content") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            if (block.optString("type") == "text") {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(block.optString("text"))
            }
        }
        return sb.toString()
    }

    private fun extractThinking(message: JSONObject): String {
        val content = message.optJSONArray("content") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            if (block.optString("type") == "thinking") {
                val t = block.optString("thinking").ifBlank { block.optString("text") }
                if (t.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(t)
                }
            }
        }
        return sb.toString()
    }
}
