package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun fixtureTool(consume: (String) -> Boolean, name: String, args: JSONObject, id: String = UUID.randomUUID().toString()) {
    val call = JSONObject().put("index", 0).put("id", id).put("function",
        JSONObject().put("name", name).put("arguments", args.toString()))
    val delta = JSONObject().put("tool_calls", JSONArray().put(call))
    consume(JSONObject().put("choices", JSONArray().put(JSONObject()
        .put("delta", delta).put("finish_reason", "tool_calls"))).toString())
    consume("[DONE]")
}

internal fun fixtureText(consume: (String) -> Boolean, text: String) {
    consume(JSONObject().put("choices", JSONArray().put(JSONObject()
        .put("delta", JSONObject().put("content", text)).put("finish_reason", "stop"))).toString())
    consume("[DONE]")
}

internal fun verifyPlugins(app: Context): String {
    val sample = JSONArray("""[
        {"version":1,"id":"disabled","scopes":["main"],"workspace":"other","prompt":"wrong workspace"},
        {"version":1,"id":"sub","scopes":["subagent"],"prompt":"Child {{name}} only"},
        {"version":1,"id":"scope","scopes":["main"],"prompt":"Welcome {{name}}","order":5,
         "runtime":"Private state {{state}} for {{role}}",
         "tools":[{"name":"add","description":"Add a number",
           "inputSchema":{"type":"object","required":["a"],"properties":{"a":{"type":"integer"}},"additionalProperties":false},
           "body":"state.n=(state.n||0)+args.a; return context.name+'='+state.n+':'+typeof window+':'+typeof process+':'+typeof fetch"}]},
        {"version":1,"id":"first","scopes":["main"],"workspace":"w","prompt":"First"}
    ]""")
    val options = JSONObject("""{"openAI":true,"id":"w","fileObservation":{"session":"s","reply":"r"}}""")
    val plugins = AgentPlugins(AgentScope.main(options))
    plugins.install(sample) { ScriptWorker(app) {}.execute(it) }
    val tool = "plugin__scope__add"
    check(plugins.declarations(false).single().getString("name") == tool)
    check(plugins.prompt() == "Plugin first:\nFirst\n\nPlugin scope:\nWelcome lead")
    check(runCatching { plugins.call(tool, JSONObject().put("a", "1")) }.isFailure)
    check(runCatching { plugins.call(tool, JSONObject().put("a", 1).put("x", 2)) }.isFailure)
    val child = AgentPlugins(AgentScope("child", "w", "subagent", "worker", 1))
    child.install(sample) { error("Unexpected tool") }
    check(child.prompt() == "Plugin sub:\nChild worker only")
    check(child.declarations(true).isEmpty() && child.sections().isEmpty())
    val schema = JSONObject("""{"type":"object","properties":{"items":{"type":"array","items":{"oneOf":[{"enum":[1,2]},{"const":"ok"}]}}},"required":["items"]}""")
    ToolSchema.checkDefinition(schema)
    ToolSchema.checkValue(schema, JSONObject("""{"items":[1,"ok"]}"""))
    check(runCatching { ToolSchema.checkValue(schema, JSONObject("""{"items":[3]}""")) }.isFailure)
    val root = File(app.cacheDir, "plugins-" + UUID.randomUUID()).apply { check(mkdir()) }
    try {
        var step = 0
        val events = mutableListOf<JSONObject>()
        val agent = WorkspaceAgent(null, null, File(root, "steps"), options, {}, { error("Unexpected request") },
            { payload, consume ->
                val request = JSONObject(payload)
                val messages = request.getJSONArray("messages").objects()
                check(messages.first().getString("content").endsWith(plugins.prompt()))
                check(!payload.contains("wrong workspace") && !payload.contains("state.n="))
                check(request.getJSONArray("tools").objects().any { it.getJSONObject("function").getString("name") == tool })
                val state = if (step == 0) "{}" else """{"n":$step}"""
                check(messages.last().getString("content").contains("Private state $state for main"))
                if (step > 0) {
                    val value = messages.last { it.optString("role") == "tool" }.getString("content")
                    check(value == "lead=$step:undefined:undefined:undefined") { value }
                }
                if (step++ < 2) fixtureTool(consume, tool, JSONObject().put("a", 1)) else fixtureText(consume, "Done")
                null
            }, plugins = plugins)
        val input = """{"messages":[{"role":"system","content":"base"},{"role":"user","content":"Test"}]}"""
        check(agent.run(input) { if (it.startsWith("{")) events.add(JSONObject(it)) } == null)
        check(step == 3 && events.count { it.optString("type") == "pocketdsh_context" && it.toString().contains("plugin:scope") } == 3)
        check(!File(root, "steps").readText().contains("lead="))
    } finally {
        root.deleteRecursively()
    }
    return "PASS: scoped plugin registration, isolation, JSON Schema, QuickJS tools, context changes and journal privacy.\n"
}
