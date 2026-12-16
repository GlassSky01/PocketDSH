package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI

/** A session-scoped Streamable HTTP MCP client. All network targets come from user settings. */
internal class WorkspaceMcp(config: JSONObject, var ensureActive: () -> Unit) : AutoCloseable {
    val name = config.getString("name").also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,20}"))) }
    private val endpoint = URI(config.getString("url")).also {
        require(it.scheme == "https" && it.host != null && it.userInfo == null && it.fragment == null &&
            it.host != "appassets.androidplatform.net")
    }.toURL()
    private val token = config.optString("token")
    private var session: String? = null
    private var protocol: String? = null
    private var requestId = 0
    private var hasTools = false
    var dirty = false
        private set
    var disconnected = false
        private set

    var instructions = ""
        private set
    var resources = false
        private set

    data class Tool(val remoteName: String, val name: String, val description: String, val schema: JSONObject)
    data class Result(val content: String, val isError: Boolean = false)

    fun initialize(): List<Tool> {
        val result = rpc("initialize", JSONObject().put("protocolVersion", "2025-11-25")
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "PocketDSH").put("version", "0.1.4")))
        protocol = result.getString("protocolVersion").also {
            require(it in setOf("2025-11-25", "2025-06-18", "2025-03-26")) { "Unsupported MCP protocol version." }
        }
        send(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), null)
        val capabilities = result.getJSONObject("capabilities")
        resources = capabilities.has("resources")
        instructions = utf8Prefix(result.optString("instructions").trim(), 32_768)
        hasTools = capabilities.has("tools")
        return listTools()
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
        val error = response.optJSONObject("error")
        check(error == null) { utf8Prefix(error?.optString("message").orEmpty(), 2048) }
        return response.getJSONObject("result")
    }

    private fun connect(method: String): HttpURLConnection = (endpoint.openConnection() as HttpURLConnection).apply {
        requestMethod = method
        instanceFollowRedirects = false
        connectTimeout = 8_000
        readTimeout = 15_000
        setRequestProperty("Accept", "application/json, text/event-stream")
        if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
        protocol?.let { setRequestProperty("MCP-Protocol-Version", it) }
        session?.let { setRequestProperty("Mcp-Session-Id", it) }
    }

    private fun send(payload: JSONObject, id: Int?): JSONObject? {
        ensureActive()
        val connection = connect("POST")
        try {
            connection.setRequestProperty("Content-Type", "application/json")
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            if (status == 404 && session != null) {
                session = null
                error("MCP session expired. No result received. Verify the operation before retrying.")
            }
            check(status in 200..299) { "MCP server $name returned HTTP $status." }
            connection.getHeaderField("Mcp-Session-Id")?.let {
                require(it.length <= 256 && it.all { char -> char.code in 33..126 })
                session = it
            }
            if (id == null) return null
            val isSse = connection.contentType.orEmpty().startsWith("text/event-stream", ignoreCase = true)
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val body = StringBuilder()
                val line = StringBuilder()
                var count = 0
                while (true) {
                    ensureActive()
                    val char = reader.read()
                    if (char == -1) break
                    check(++count <= 1_048_576) { "MCP response exceeds 1 Mi characters." }
                    if (!isSse) body.append(char.toChar())
                    else if (char == '\n'.code) {
                        val field = line.toString().trimEnd('\r')
                        line.clear()
                        if (field.startsWith("data:")) body.append(field.removePrefix("data:").removePrefix(" ")).append('\n')
                        if (field.isEmpty() && body.isNotEmpty()) {
                            val event = JSONObject(body.toString())
                            if (event.optString("method") == "notifications/tools/list_changed") dirty = true
                            if (!event.has("method") && event.has("id") && event.optInt("id") == id) return@use event
                            body.clear()
                        }
                    } else line.append(char.toChar())
                }
                JSONObject(body.toString()).also { check(it.has("id") && it.optInt("id") == id) { "MCP response ID mismatch." } }
            }
        } finally {
            connection.disconnect()
        }
    }

    override fun close() {
        if (session == null) return
        val connection = connect("DELETE").apply { connectTimeout = 2_000; readTimeout = 2_000 }
        try {
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }
}
