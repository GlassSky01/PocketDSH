package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifyApprovals(cache: File) {
    val root = File(cache, "approvals-${UUID.randomUUID()}").apply { check(mkdir()) }
    try {
        for (policy in listOf("read-only", "ask", "request-write")) {
            val history = mutableListOf<Boolean?>()
            val decisions = mutableListOf<String>()
            lateinit var gate: UserQuestions
            gate = UserQuestions { approval ->
                history.add(approval)
                if (approval == true) {
                    val batch = checkNotNull(gate.snapshot())
                    val token = batch.getString("token")
                    val operation = batch.getJSONObject("approval")
                    val path = operation.getJSONObject("arguments").getString("file_path")
                    check(operation.getString("tool") == "write" && !File(root, path).exists())
                    check(runCatching { gate.answer(token, JSONArray()) }.isFailure)
                    decisions.lastOrNull()?.let { old -> check(runCatching { gate.decide(old, true) }.isFailure) }
                    decisions.add(token)
                    gate.decide(token, path == "allowed")
                    check(runCatching { gate.decide(token, true) }.isFailure)
                }
            }
            val events = mutableListOf<JSONObject>()
            var step = 0
            val agent = WorkspaceAgent(LocalHomeStorage(root), null, File(root, "journal"),
                JSONObject().put("openAI", false).put("filePolicy", policy), {},
                { error("Unexpected request") }, { body, consume ->
                    val tools = JSONObject(body).getJSONArray("tools").objects().map { it.getString("name") }
                    check(("write" in tools) == (policy != "read-only"))
                    if (policy == "read-only") check(tools.none { it.startsWith("delete_") || it in listOf("edit", "apply_patch") })
                    val first = ++step == 1
                    check(step <= 2)
                    if (first) {
                        for ((i, path) in listOf("denied", "allowed").withIndex()) {
                            val input = JSONObject().put("file_path", path).put("content", "test")
                            if (policy == "request-write" && path == "allowed") {
                                input.put("sandbox_permissions", "workspace-write").put("justification", "Create test file")
                            }
                            val block = """{"type":"tool_use","id":"test-$i","name":"write","input":$input}"""
                            consume("""{"type":"content_block_start","index":$i,"content_block":$block}""")
                        }
                    } else {
                        consume("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"Done"}}""")
                    }
                    val reason = if (first) "tool_use" else "end_turn"
                    consume("""{"type":"message_delta","delta":{"stop_reason":"$reason"}}""")
                    consume("""{"type":"message_stop"}""")
                    null
                }, questions = gate)
            check(agent.run("""{"system":"test","messages":[{"role":"user","content":"test"}]}""") {
                events.add(JSONObject(it))
            } == null)
            val results = events.filter { it.optString("type") == "pocketdsh_result" }.map { it.getJSONObject("result") }
            check(!File(root, "denied").exists())
            if (policy == "ask") {
                check(history == listOf(true, null, true, null))
                check(results.map { it.getString("approval") } == listOf("rejected", "approved"))
                check(File(root, "allowed").readText() == "test")
                check(File(root, "allowed").delete())
            } else if (policy == "request-write") {
                check(history == listOf(true, null))
                check(results.first().getBoolean("isError") && results.last().getString("approval") == "approved")
                check(File(root, "allowed").readText() == "test")
            } else {
                check(history.isEmpty() && results.size == 2 && results.all { it.getBoolean("isError") })
                check(!File(root, "allowed").exists())
            }
        }
    } finally {
        root.deleteRecursively()
    }
}
