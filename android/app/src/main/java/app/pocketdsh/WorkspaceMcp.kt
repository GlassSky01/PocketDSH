package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Server endpoints and local argv come only from user settings. */
internal class WorkspaceMcp(config: JSONObject, @Volatile var ensureActive: () -> Unit, private val directory: File? = null) : AutoCloseable {
    val name = config.getString("name").also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,20}"))) }
    private val local = when (config.optString("transport", "http")) {
        "stdio" -> true
        "http" -> false
        else -> error("Unsupported MCP transport.")
    }
    private val http = if (local) null else McpHttp(config, ::receive) { disconnected = true }
    private val command = if (local) JSONObject(config.toString()) else null
    @Volatile private var stdio: McpStdio? = null
    private var protocol: String? = null
    private var requestId = 0
    private var hasTools = false
    @Volatile var dirty = false
        private set
    @Volatile var disconnected = false
        private set

    var instructions = ""
        private set
    var resources = false
        private set

    data class Tool(val remoteName: String, val name: String, val description: String, val schema: JSONObject)
    data class Result(val content: String, val isError: Boolean = false)

    fun initialize(): List<Tool> {
        command?.let {
            val cwd = File(checkNotNull(directory) { "Missing MCP working directory." }, name)
            stdio = McpStdio(it, cwd, ::receive) { disconnected = true }
        }
        val result = rpc("initialize", JSONObject().put("protocolVersion", "2025-11-25")
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "PocketDSH").put("version", "0.1.4")))
        protocol = result.getString("protocolVersion").also {
            require(it in setOf("2025-11-25", "2025-06-18", "2025-03-26")) { "Unsupported MCP protocol version." }
        }
        http?.protocol = protocol
        send(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), null)
        val capabilities = result.getJSONObject("capabilities")
        resources = capabilities.has("resources")
        instructions = utf8Prefix(result.optString("instructions").trim(), 32_768)
        hasTools = capabilities.has("tools")
        val tools = listTools()
        http?.listen()
        return tools
    }

    fun listTools(): List<Tool> {
        dirty = false
        if (!hasTools) return emptyList()
        val tools = linkedMapOf<String, Tool>()
        val cursors = mutableSetOf<String>()
        var cursor = ""
        do {
            check(cursors.add(cursor) && cursors.size <= 16) { "MCP tool list exceeds its page limit." }
            val params = JSONObject()
            if (cursor.isNotEmpty()) params.put("cursor", cursor)
            val page = rpc("tools/list", params)
            for (entry in page.getJSONArray("tools").objects()) {
                val remote = entry.getString("name")
                val local = "mcp__${name}__$remote"
                if (!local.matches(Regex("[A-Za-z0-9_-]{1,64}"))) continue
                val schema = entry.getJSONObject("inputSchema")
                if (schema.toString().length > 16_384) continue
                tools[local] = Tool(remote, local, utf8Prefix(entry.optString("description"), 4096), schema)
                check(tools.size <= 128) { "MCP tool list exceeds its tool limit." }
            }
            cursor = page.optString("nextCursor")
        } while (cursor.isNotEmpty())
        return tools.values.toList()
    }

    fun call(tool: Tool, args: JSONObject): Result {
        val result = rpc("tools/call", JSONObject().put("name", tool.remoteName).put("arguments", args))
        val content = result.optJSONArray("content")?.objects().orEmpty().map { block ->
            when (block.optString("type")) {
                "image", "audio" -> JSONObject().put("type", block.getString("type")).put("omitted", "Binary data")
                "resource" -> JSONObject().put("type", "resource")
                    .put("resource", resource(block.getJSONObject("resource")))
                else -> block
            }
        }
        val structured = result.optJSONObject("structuredContent")
        val output = if (structured == null && content.all { it.optString("type") == "text" }) {
            content.joinToString("\n") { it.optString("text") }
        } else {
            JSONObject().put("content", JSONArray(content)).put("structuredContent", structured).toString()
        }
        return Result(output, result.optBoolean("isError"))
    }

    fun resourceCall(method: String, args: JSONObject): Result {
        check(resources) { "Resources are unavailable for this MCP server." }
        val result = rpc(method, args)
        if (method == "resources/read") {
            result.put("contents", JSONArray(result.getJSONArray("contents").objects().map(::resource)))
        }
        return Result(result.toString())
    }

    private fun resource(value: JSONObject) = JSONObject(value.toString()).apply {
        if (has("blob")) put("blob", "[Binary data omitted]")
    }

    private fun rpc(method: String, params: JSONObject): JSONObject {
        val id = ++requestId
        val payload = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params).put("id", id)
        val response = try {
            checkNotNull(send(payload, id))
        } catch (error: Exception) {
            disconnected = true
            throw error
        }
        check(response.optString("jsonrpc") == "2.0") { "Invalid MCP response." }
        val error = response.optJSONObject("error")
        check(error == null) { utf8Prefix(error?.optString("message").orEmpty(), 2048) }
        return response.getJSONObject("result")
    }

    private fun receive(event: JSONObject): JSONObject? {
        val method = event.optString("method")
        if (method == "notifications/tools/list_changed" || method == "notifications/resources/list_changed") dirty = true
        if (!event.has("id")) return null
        val answer = JSONObject().put("jsonrpc", "2.0").put("id", event.get("id"))
        return if (method == "ping") answer.put("result", JSONObject()) else
            answer.put("error", JSONObject().put("code", -32601).put("message", "Method not found"))
    }

    private fun send(payload: JSONObject, id: Int?): JSONObject? {
        check(!disconnected) { "MCP server is disconnected." }
        return rpcWorkers.run(ensureActive, 30_000, {
            disconnected = true
            stdio?.close()
            http?.cancel()
        }) { active ->
            val process = stdio
            if (process != null) process.send(payload, id, active)
            else checkNotNull(http).send(payload, id, active)
        }
    }

    override fun close() {
        disconnected = true
        stdio?.close()
        http?.close()
    }

    companion object {
        private val rpcWorkers = ToolDeadline("mcp", "Too many MCP requests are still running.")
    }
}
