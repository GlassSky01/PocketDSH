package app.pocketdsh

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

internal class WorkspaceMcpTools : AutoCloseable {
    private val clients = linkedMapOf<String, WorkspaceMcp>()
    private val tools = linkedMapOf<String, Pair<WorkspaceMcp, WorkspaceMcp.Tool>>()

    fun connect(config: JSONArray?, ensureActive: () -> Unit) {
        for (entry in config?.objects().orEmpty().take(4)) {
            ensureActive()
            val client = runCatching { WorkspaceMcp(entry, ensureActive) }.getOrNull() ?: continue
            if (client.name in clients) continue
            try {
                val definitions = client.initialize()
                clients[client.name] = client
                definitions.forEach { tools.putIfAbsent(it.name, client to it) }
            } catch (_: Exception) {
                runCatching { client.close() }
                ensureActive()
                Log.w("PocketDSH", "Could not connect to configured MCP server ${client.name}")
            }
        }
    }

    private val resourceServers get() = clients.values.filter { it.resources }.map { it.name }

    fun prompt(): String = buildList {
        for (client in clients.values) {
            if (client.instructions.isNotEmpty()) add("MCP server ${client.name} instructions:\n${client.instructions}")
        }
        if (resourceServers.isNotEmpty()) {
            add("MCP resources are available from these configured servers: ${JSONArray(resourceServers)}.")
        }
    }.joinToString("\n\n")

    fun declarations(openAI: Boolean): List<JSONObject> = buildList {
        for ((_, tool) in tools.values) {
            add(toolDeclaration(openAI, tool.name, tool.description, tool.schema))
        }
        if (resourceServers.isEmpty()) return@buildList
        for ((name, method) in resourceMethods) {
            val fields = JSONObject().put("server", JSONObject().put("type", "string"))
            val key = if (method == "resources/read") "uri" else "cursor"
            fields.put(key, JSONObject().put("type", "string"))
            val required = if (key == "uri") listOf("server", key) else listOf("server")
            val description = when (method) {
                "resources/list" -> "List resources provided by a configured MCP server."
                "resources/templates/list" -> "List resource URI templates provided by a configured MCP server."
                else -> "Read a resource URI from a configured MCP server."
            }
            add(toolDeclaration(openAI, name, description, JSONObject().put("type", "object")
                .put("properties", fields).put("required", JSONArray(required)).put("additionalProperties", false)))
        }
    }

    fun contains(name: String) = name in tools || (name in resourceMethods && resourceServers.isNotEmpty())

    fun call(name: String, args: JSONObject): WorkspaceMcp.Result {
        tools[name]?.let { (client, tool) -> return client.call(tool, args) }
        val client = clients[args.getString("server")] ?: error("Unknown MCP resource server.")
        val params = JSONObject()
        for (key in listOf("cursor", "uri")) {
            if (args.has(key)) params.put(key, args.getString(key))
        }
        return client.resourceCall(resourceMethods.getValue(name), params)
    }

    override fun close() {
        clients.values.forEach { runCatching { it.close() } }
    }

    companion object {
        private val resourceMethods = mapOf(
            "list_mcp_resources" to "resources/list",
            "list_mcp_resource_templates" to "resources/templates/list",
            "read_mcp_resource" to "resources/read",
        )
    }
}

internal fun toolDeclaration(openAI: Boolean, name: String, description: String, schema: JSONObject): JSONObject {
    val definition = JSONObject().put("name", name).put("description", description)
    return if (openAI) JSONObject().put("type", "function").put("function", definition.put("parameters", schema))
    else definition.put("input_schema", schema)
}
