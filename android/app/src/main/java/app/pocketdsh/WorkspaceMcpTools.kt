package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A lease belongs to one model loop. Idle leases retain no request or Activity callback. */
internal object McpConnections {
    class Slot(val id: String, val scope: String, val config: String) {
        @Volatile var client: WorkspaceMcp? = null
        var tools = emptyList<WorkspaceMcp.Tool>()
        var attempts = 0
        var retryAt = 0L
        var refreshAt = 0L
        var generation = 0L
        @Volatile var invalid = false
        @Volatile var state = "connecting"
        @Volatile var count = 0
        var leased = true
    }

    private val pool = mutableListOf<Slot>()
    private val cleanup = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "PocketDSH-MCP-idle").apply { isDaemon = true }
    }

    @Synchronized
    fun acquire(scope: String, entry: JSONObject): Slot {
        val id = entry.optString("id", entry.getString("name"))
        val key = entry.toString()
        val slot = pool.firstOrNull { !it.leased && !it.invalid && it.id == id && it.scope == scope && it.config == key }
            ?: Slot(id, scope, key).also { pool.add(it) }
        slot.leased = true
        slot.generation++
        return slot
    }

    private fun retire(slot: Slot) {
        pool.remove(slot)
        slot.client?.let { cleanup.execute { runCatching { it.close() } } }
    }

    @Synchronized
    fun release(slot: Slot) {
        slot.client?.ensureActive = {}
        if (slot.client?.disconnected == true) slot.state = "retrying"
        slot.leased = false
        if (slot.invalid || slot.scope.isBlank()) return retire(slot)
        val version = slot.generation
        cleanup.schedule({
            synchronized(this) {
                if (!slot.leased && slot.generation == version && slot in pool) retire(slot)
            }
        }, 5, TimeUnit.MINUTES)
        while (pool.count { !it.leased } > 16) retire(pool.first { !it.leased })
    }

    @Synchronized
    fun reset(id: String? = null, scope: String? = null): JSONObject {
        for (slot in pool.filter { (id == null || it.id == id) && (scope == null || it.scope == scope) }) {
            slot.invalid = true
            if (!slot.leased) retire(slot) else slot.client?.let { cleanup.execute { runCatching { it.close() } } }
        }
        return JSONObject()
    }

    @Synchronized
    fun status() = JSONObject().apply {
        for (slot in pool.filterNot { it.invalid }.sortedBy { it.leased }) {
            val lost = slot.client?.disconnected == true
            put(slot.id, JSONObject().put("state", if (lost) "retrying" else slot.state).put("count", if (lost) 0 else slot.count))
        }
    }
}

internal class WorkspaceMcpTools(
    private val scope: String = "", private val directory: java.io.File? = null
) : AutoCloseable {
    private val clients = linkedMapOf<String, WorkspaceMcp>()
    private val tools = linkedMapOf<String, Pair<WorkspaceMcp, WorkspaceMcp.Tool>>()
    private val slots = linkedMapOf<String, McpConnections.Slot>()
    private var active: () -> Unit = {}

    fun connect(config: JSONArray?, ensureActive: () -> Unit) {
        active = ensureActive
        for (entry in config?.objects().orEmpty().take(4)) {
            val name = entry.optString("name")
            if (name.isBlank() || name in slots) continue
            slots[name] = McpConnections.acquire(scope, entry)
        }
        refresh(force = true)
    }

    private fun connect(slot: McpConnections.Slot) {
        slot.state = if (slot.attempts > 0) "reconnecting" else "connecting"
        val client = WorkspaceMcp(JSONObject(slot.config), active, directory)
        slot.client = client
        check(!slot.invalid)
        slot.tools = client.initialize()
        check(!slot.invalid)
    }

    fun refresh(force: Boolean = false) {
        val now = System.nanoTime()
        clients.clear()
        tools.clear()
        for ((name, slot) in slots) {
            active()
            if (force && slot.attempts >= 10) slot.attempts = 0
            if (slot.invalid || slot.attempts >= 10 || slot.attempts > 0 && now < slot.retryAt) continue
            val old = slot.client
            try {
                if (old == null || old.disconnected) {
                    runCatching { old?.close() }
                    connect(slot)
                } else {
                    old.ensureActive = active
                    if (force || old.dirty || now >= slot.refreshAt) {
                        try {
                            slot.tools = old.listTools()
                        } catch (error: Exception) {
                            active()
                            if (!old.disconnected) throw error
                            runCatching { old.close() }
                            connect(slot)
                        }
                    } else {
                        clients[name] = old
                        slot.tools.forEach { tools.putIfAbsent(it.name, old to it) }
                        continue
                    }
                }
                slot.attempts = 0
                slot.refreshAt = System.nanoTime() + 30_000_000_000L
                val client = checkNotNull(slot.client)
                clients[name] = client
                slot.tools.forEach { tools.putIfAbsent(it.name, client to it) }
                slot.count = slot.tools.size
                slot.state = "connected"
            } catch (_: Exception) {
                runCatching { slot.client?.close() }
                slot.client = null
                slot.count = 0
                slot.state = "offline"
                active()
                val delay = minOf(30_000L, 500L shl slot.attempts++)
                slot.retryAt = System.nanoTime() + delay * 1_000_000L
                if (slot.attempts < 10) slot.state = "retrying"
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
        tools[name]?.let { (client, tool) ->
            check(slots[client.name]?.invalid == false && !client.disconnected) { "MCP connection is no longer available." }
            return client.call(tool, args)
        }
        val client = clients[args.getString("server")] ?: error("Unknown MCP resource server.")
        check(slots[client.name]?.invalid == false && !client.disconnected) { "MCP connection is no longer available." }
        val params = JSONObject()
        for (key in listOf("cursor", "uri")) {
            if (args.has(key)) params.put(key, args.getString(key))
        }
        return client.resourceCall(resourceMethods.getValue(name), params)
    }

    override fun close() {
        slots.values.forEach(McpConnections::release)
        slots.clear()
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
