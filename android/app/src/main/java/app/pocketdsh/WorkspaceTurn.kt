package app.pocketdsh

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

internal class WorkspaceStreamError(message: String, val code: String = "") : Exception(message)

internal fun isContextOverflow(code: String, message: String): Boolean =
    code.lowercase() in setOf("context_length_exceeded", "context_window_exceeded", "model_context_window_exceeded") ||
        Regex("maximum context length|context (?:length|window) (?:is |was )?exceeded|prompt is too long|input exceeds (?:the )?context", RegexOption.IGNORE_CASE)
            .containsMatchIn(message)

/** Publishes visible deltas while collecting the assistant message needed for the next tool turn. */
internal class WorkspaceTurn(
    private val openAI: Boolean,
    private val blockOffset: Int,
    private val emit: (String) -> Unit,
) {
    private val blocks = sortedMapOf<Int, MessageBlock>()
    private val completionTools = sortedMapOf<Int, CompletionTool>()
    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private val messageDelta = JSONObject()
    private var stopEvent: JSONObject? = null
    val usage = JSONObject()
    private val startedAt = SystemClock.elapsedRealtime()
    private var firstTokenAt: Long? = null
    private var completionUsage: JSONObject? = null
    private var finishReason: String? = null
    private var done = false
    var emittedContent = false
        private set

    val blockCount: Int get() = if (blocks.isEmpty()) 0 else blocks.lastKey() + 1
    val requestsTools: Boolean get() =
        if (openAI) finishReason == "tool_calls" else messageDelta.optString("stop_reason") == "tool_use"

    fun accept(data: String): Boolean {
        if (data == "[DONE]") {
            done = true
            return true
        }
        val event = JSONObject(data)
        event.optJSONObject("error")?.let {
            throw WorkspaceStreamError(it.optString("message", "The model stream failed."), it.optString("code"))
        }
        if (openAI) acceptCompletion(event) else acceptMessage(event)
        return stopEvent != null
    }

    fun assistant(): JSONObject {
        if (openAI) {
            check(done || finishReason != null) { "Incomplete completion stream" }
            check(finishReason != "tool_calls" || completionTools.isNotEmpty()) { "Missing tool calls" }
            return JSONObject()
                .put("content", if (text.isEmpty()) JSONObject.NULL else text.toString())
                .apply {
                    if (reasoning.isNotEmpty()) put("reasoning_content", reasoning.toString())
                    if (completionTools.isNotEmpty()) put("tool_calls", JSONArray(completionTools.values.map { it.toJson() }))
                }
        }
        check(stopEvent != null) { "Incomplete Messages stream" }
        return JSONObject().put("content", JSONArray(blocks.values.map { it.toJson() }))
    }

    fun summary(): String? {
        val complete = if (openAI) finishReason == "stop"
            else stopEvent != null && messageDelta.optString("stop_reason") == "end_turn"
        if (!complete) return null
        val summary = if (openAI) text.toString() else blocks.values.map { it.toJson() }
            .filter { it.optString("type") == "text" }.joinToString("\n") { it.optString("text") }
        return summary.trim().takeIf(String::isNotEmpty)
    }

    fun finish(totalUsage: JSONObject) {
        if (openAI) {
            emitChoice(JSONObject().put("finish_reason", finishReason ?: "stop"))
            emit("[DONE]")
        } else {
            if (!messageDelta.has("stop_reason")) messageDelta.put("stop_reason", "end_turn")
            if (!messageDelta.has("stop_sequence")) messageDelta.put("stop_sequence", JSONObject.NULL)
            emit(JSONObject().put("type", "message_delta").put("delta", messageDelta).put("usage", totalUsage).toString())
            emit(checkNotNull(stopEvent).toString())
        }
    }

    fun publishMetrics(toolDefinitionTokens: Int) {
        val endedAt = SystemClock.elapsedRealtime()
        val metrics = JSONObject().put("llmMs", endedAt - startedAt)
            .put("toolDefinitionTokens", toolDefinitionTokens)
        firstTokenAt?.let {
            metrics.put("ttftMs", it - startedAt).put("decodeMs", endedAt - it)
        }
        if (openAI) {
            completionUsage?.let {
                if (it.has("prompt_tokens")) metrics.put("promptTokens", it.optLong("prompt_tokens"))
                if (it.has("completion_tokens")) metrics.put("outputTokens", it.optLong("completion_tokens"))
            }
        } else {
            val inputs = listOf("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens")
            if (inputs.any(usage::has)) metrics.put("promptTokens", inputs.sumOf(usage::optLong))
            if (usage.has("output_tokens")) metrics.put("outputTokens", usage.optLong("output_tokens"))
        }
        emit(JSONObject().put("type", "pocketdsh_step").put("metrics", metrics).toString())
    }

    private fun markFirstToken() {
        if (firstTokenAt == null) firstTokenAt = SystemClock.elapsedRealtime()
    }

    private fun acceptMessage(event: JSONObject) {
        when (event.getString("type")) {
            "message_start" -> {
                mergeUsage(event.optJSONObject("message")?.optJSONObject("usage"))
                if (blockOffset == 0) emit(event.toString())
            }
            "content_block_start", "content_block_delta", "content_block_stop" -> {
                emittedContent = true
                val index = event.getInt("index")
                require(index in 0..10_000) { "Invalid content block index" }
                when (event.getString("type")) {
                    "content_block_start" -> {
                        val block = event.getJSONObject("content_block")
                        blocks[index] = MessageBlock(JSONObject(block.toString()))
                        if (block.optString("type") == "tool_use" && block.optString("name") == "write_binary") {
                            block.put("input", JSONObject())
                        }
                        if (block.optString("text").isNotEmpty() || block.optString("thinking").isNotEmpty()) {
                            markFirstToken()
                        }
                    }
                    "content_block_delta" -> {
                        val delta = event.getJSONObject("delta")
                        if (listOf("text", "thinking", "partial_json").any { delta.optString(it).isNotEmpty() }) {
                            markFirstToken()
                        }
                        blocks.getValue(index).append(delta)
                        if (delta.optString("type") == "input_json_delta") return
                    }
                }
                emit(event.put("index", blockOffset + index).toString())
            }
            "message_delta" -> {
                val delta = event.getJSONObject("delta")
                for (key in delta.keys()) messageDelta.put(key, delta.get(key))
                mergeUsage(event.optJSONObject("usage"))
            }
            "message_stop" -> stopEvent = event
        }
    }

    private fun acceptCompletion(event: JSONObject) {
        event.optJSONObject("usage")?.let {
            completionUsage = it
            emit(JSONObject().put("usage", it).toString())
        }
        val choice = event.optJSONArray("choices")?.optJSONObject(0) ?: return
        (choice.opt("finish_reason") as? String)?.let { finishReason = it }
        val delta = choice.optJSONObject("delta") ?: return
        val visible = JSONObject()
        for ((key, accumulator) in listOf("content" to text, "reasoning_content" to reasoning)) {
            (delta.opt(key) as? String)?.let {
                if (it.isNotEmpty()) markFirstToken()
                accumulator.append(it)
                visible.put(key, it)
            }
        }
        if (visible.length() > 0) {
            emittedContent = true
            emitChoice(JSONObject().put("delta", visible))
        }
        delta.optJSONArray("tool_calls")?.let { calls ->
            if (calls.length() > 0) markFirstToken()
            for (position in 0 until calls.length()) {
                val part = calls.getJSONObject(position)
                completionTools.getOrPut(part.getInt("index")) { CompletionTool() }.append(part)
            }
        }
    }

    private fun mergeUsage(report: JSONObject?) {
        for (key in listOf("input_tokens", "output_tokens", "cache_creation_input_tokens", "cache_read_input_tokens")) {
            val count = report?.opt(key) as? Number ?: continue
            if (count.toLong() >= 0L) usage.put(key, count.toLong())
        }
    }

    private fun emitChoice(choice: JSONObject) =
        emit(JSONObject().put("choices", JSONArray().put(choice)).toString())

    private class MessageBlock(private val block: JSONObject) {
        private val fragments = mutableMapOf<String, StringBuilder>()
        private val json = StringBuilder()

        fun append(delta: JSONObject) {
            val key = when (delta.optString("type")) {
                "text_delta" -> "text"
                "thinking_delta" -> "thinking"
                "signature_delta" -> "signature"
                "input_json_delta" -> {
                    json.append(delta.getString("partial_json"))
                    return
                }
                "citations_delta" -> {
                    val citations = block.optJSONArray("citations") ?: JSONArray().also { block.put("citations", it) }
                    citations.put(delta.getJSONObject("citation"))
                    return
                }
                else -> return
            }
            fragments.getOrPut(key) { StringBuilder(block.optString(key, "")) }.append(delta.getString(key))
        }

        fun toJson(): JSONObject {
            for ((key, value) in fragments) block.put(key, value.toString())
            if (json.isNotEmpty()) block.put("input", runCatching { JSONObject(json.toString()) }.getOrNull() ?: JSONObject.NULL)
            return block
        }
    }

    private class CompletionTool {
        private val id = StringBuilder()
        private val name = StringBuilder()
        private val arguments = StringBuilder()

        fun append(part: JSONObject) {
            (part.opt("id") as? String)?.let { id.append(it) }
            val function = part.optJSONObject("function") ?: return
            (function.opt("name") as? String)?.let { name.append(it) }
            (function.opt("arguments") as? String)?.let { arguments.append(it) }
        }

        fun toJson(): JSONObject {
            check(id.isNotEmpty() && name.isNotEmpty()) { "Incomplete function call" }
            return JSONObject().put("id", id.toString()).put("type", "function")
                .put("function", JSONObject().put("name", name.toString()).put("arguments", arguments.toString()))
        }
    }
}
