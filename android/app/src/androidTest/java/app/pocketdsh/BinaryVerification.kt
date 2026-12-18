package app.pocketdsh

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Check both model protocols, including full-input and streaming tool calls. */
internal fun verifyBinaryAgent(cache: File) {
    val home = LocalHomeStorage(File(cache, "binary-home").apply { check(mkdir()) })
    val path = "~/.dsh/data/source.bin"
    val bytes = byteArrayOf(0, -117, 41, 12, 0, 76, 80)
    val payload = BinaryFiles.encode(bytes)
    val hash = WorkspaceTransaction.digest(bytes).gitHex()
    home.createFolder("data")
    home.write("data/source.bin") { it.write(bytes) }
    for (openAI in listOf(false, true)) for (policy in listOf("read-only", "ask", "request-write")) {
        val journal = File(cache, "binary-$openAI-$policy.jsonl")
        val key = "output/$openAI-$policy.bin"
        val target = "~/.dsh/$key"
        var step = 0
        var approvals = 0
        lateinit var gate: UserQuestions
        gate = UserQuestions { approval ->
            if (approval == true) {
                val batch = checkNotNull(gate.snapshot())
                val request = batch.getJSONObject("approval")
                val args = request.getJSONObject("arguments")
                check(request.getString("tool") == "write_binary" && !args.has("data"))
                check(args.getString("sha256") == hash && args.getInt("bytes") == bytes.size)
                check(!home.exists(key))
                approvals++
                gate.decide(batch.getString("token"), policy == "request-write")
            }
        }
        val events = mutableListOf<String>()
        val agent = WorkspaceAgent(null, null, journal, JSONObject().put("openAI", openAI).put("filePolicy", policy),
            {}, { error("Unexpected request") }, { body, consume ->
                val request = JSONObject(body)
                val tools = request.getJSONArray("tools").objects().map {
                    (if (openAI) it.getJSONObject("function") else it).getString("name")
                }
                check("read_binary" in tools && ("write_binary" in tools) == (policy != "read-only"))
                val name = when (step++) {
                    0 -> "read_binary"
                    1 -> {
                        val messages = request.getJSONArray("messages")
                        val response = messages.getJSONObject(messages.length() - 1)
                        val content = if (openAI) response.getString("content")
                            else response.getJSONArray("content").getJSONObject(0).getString("content")
                        check(JSONObject(content).getString("data") == payload)
                        "write_binary"
                    }
                    2 -> null
                    else -> error("Unexpected model step")
                }
                val args = if (name == "read_binary") JSONObject().put("file_path", path)
                    else JSONObject().put("file_path", target).put("data", payload).apply {
                        if (policy == "request-write") put("sandbox_permissions", "workspace-write").put("justification", "Copy")
                    }
                if (openAI) {
                    val delta = if (name == null) JSONObject().put("content", "Done") else JSONObject().put("tool_calls",
                        JSONArray().put(JSONObject().put("index", 0).put("id", "binary-$step").put("type", "function")
                            .put("function", JSONObject().put("name", name).put("arguments", args.toString()))))
                    val choice = JSONObject().put("delta", delta).put("finish_reason", if (name == null) "stop" else "tool_calls")
                    consume(JSONObject().put("choices", JSONArray().put(choice)).toString())
                    consume("[DONE]")
                } else {
                    val block = if (name == null) JSONObject().put("type", "text").put("text", "Done")
                        else JSONObject().put("type", "tool_use").put("name", name).put("id", "binary-$step").put("input", args)
                    consume(JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", block).toString())
                    val reason = if (name == null) "end_turn" else "tool_use"
                    consume("""{"type":"message_delta","delta":{"stop_reason":"$reason"}}""")
                    consume("""{"type":"message_stop"}""")
                }
                null
            }, home, questions = gate)
        val input = if (openAI) """{"messages":[{"role":"system","content":"test"},{"role":"user","content":"copy"}]}"""
            else """{"system":"test","messages":[{"role":"user","content":"copy"}]}"""
        check(agent.run(input) { events.add(it) } == null)
        check(step == 3 && approvals == if (policy == "read-only") 0 else 1)
        check(events.none { payload in it } && payload !in journal.readText())
        val results = events.filter { it.startsWith("{") }.mapNotNull { JSONObject(it).optJSONObject("result") }
        check(results.size == 2)
        val summary = JSONObject(results.first().getString("output"))
        check(!summary.has("data") && summary.getBoolean("dataOmitted"))
        check(!JSONObject(results.last().getString("input")).has("data"))
        check(results.last().getBoolean("isError") == (policy != "request-write"))
        if (policy == "request-write") {
            check(home.readBounded(key, 1024).contentEquals(bytes))
            check(results.last().getJSONObject("workspaceChange").getString("state") == "binary")
        } else check(!home.exists(key))
    }
}
