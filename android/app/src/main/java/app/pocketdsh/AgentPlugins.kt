package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject

/** All three extension surfaces use the same immutable caller identity. */
internal data class AgentScope(
    val session: String, val workspace: String, val role: String = "main", val name: String = "lead",
    val depth: Int = 0,
) {
    fun snapshot() = JSONObject().put("session", session).put("workspace", workspace)
        .put("role", role).put("name", name).put("depth", depth)

    companion object {
        fun main(options: JSONObject) = AgentScope(
            options.optJSONObject("fileObservation")?.optString("session").orEmpty(), options.optString("id"))
    }
}

/** A registry belongs to one agent run. Native and local extensions contribute
 * instructions, runtime snapshots and callable tools through this registry. */
internal class AgentPlugins(val scope: AgentScope) {
    private data class Tool(val description: String, val schema: JSONObject,
        val approval: ((JSONObject) -> JSONObject)?, val invoke: (JSONObject) -> String)
    var hooks: AgentHooks? = null
    var workflows: AgentWorkflows? = null
    var structuredOutput: JSONObject? = null
        private set

    fun requireStructuredOutput(schema: JSONObject) {
        check(scope.role == "workflow")
        ToolSchema.checkDefinition(schema)
        prompt("structured_output", "Finish by calling structured_output exactly once with your final answer. " +
            "A plain text response cannot satisfy this task.")
        register("structured_output", "Return the final result using the exact supplied schema.", schema) { args ->
            check(structuredOutput == null)
            ToolSchema.checkValue(schema, args)
            require(args.toString().toByteArray().size <= 65_536) { "Structured output exceeds 64 KiB." }
            structuredOutput = args
            "Structured output recorded."
        }
    }

    private val tools = linkedMapOf<String, Tool>()
    private val prompts = linkedMapOf<String, String>()
    private val contexts = linkedMapOf<String, () -> String>()

    fun prompt(key: String, value: String) {
        if (value.isNotBlank()) check(prompts.putIfAbsent(key, value.trim()) == null)
    }

    fun section(key: String, value: () -> String) {
        check(contexts.putIfAbsent(key, value) == null) { "Duplicate runtime section." }
    }

    fun register(name: String, description: String, schema: JSONObject,
                 approval: ((JSONObject) -> JSONObject)? = null, handler: (JSONObject) -> String) {
        require(name.matches(Regex("[A-Za-z0-9_-]{1,64}")) && description.isNotBlank() &&
            schema.optString("type") == "object")
        require(tools.putIfAbsent(name, Tool(description, schema, approval, handler)) == null) { "Duplicate tool: $name." }
    }

    fun prompt() = prompts.values.joinToString("\n\n")
    fun sections() = contexts.mapNotNull { (id, render) ->
        render().trim().takeIf(String::isNotEmpty)?.let { id to utf8Prefix(it, 8192) }
    }

    fun declarations(openAI: Boolean) = tools.map { (name, tool) ->
        toolDeclaration(openAI, name, tool.description, tool.schema)
    }

    fun contains(name: String) = name in tools
    fun call(name: String, args: JSONObject, approve: ((JSONObject) -> Boolean)? = null): String {
        val tool = tools.getValue(name)
        tool.approval?.let { prepare ->
            check(approve?.invoke(prepare(args)) == true) { "The user declined this action. Do not retry it." }
        }
        return tool.invoke(args)
    }

    fun install(config: JSONArray?, execute: (JSONObject) -> JSONObject) {
        if (config == null) return
        require(config.length() <= 8)
        val seen = mutableSetOf<String>()
        for (plugin in config.objects().sortedBy { it.optInt("order", 0) }) {
            val roles = plugin.getJSONArray("scopes")
            if ((0 until roles.length()).none { roles.optString(it) == scope.role }) continue
            if (plugin.has("workspace") && plugin.getString("workspace") != scope.workspace) continue
            val id = plugin.getString("id")
            require(id.matches(Regex("[a-z][a-z0-9_-]{0,19}")) && seen.add(id) && plugin.getInt("version") == 1)
            val key = "plugin:$id"
            var state = JSONObject()
            val context = scope.snapshot()
            fun render(text: String) = template.replace(text) { match ->
                val token = match.groupValues[1]
                if (token == "state") state.toString() else context.optString(token)
            }
            val instructions = plugin.optString("prompt")
            val runtime = plugin.optString("runtime")
            require(instructions.length <= 8192 && runtime.length <= 4096)
            if (instructions.isNotBlank()) prompt(key, "Plugin $id:\n" + utf8Prefix(render(instructions), 16_384))
            if (runtime.isNotBlank()) section(key) { render(runtime) }
            val definitions = plugin.optJSONArray("tools") ?: continue
            require(definitions.length() <= 8)
            for (entry in definitions.objects()) {
                val local = entry.getString("name")
                val body = entry.getString("body")
                val description = entry.getString("description")
                require(local.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]{0,31}")) && body.length in 1..16_384 && description.length <= 2048)
                val schema = entry.getJSONObject("inputSchema")
                ToolSchema.checkDefinition(schema)
                register("plugin__" + id + "__" + local, description, schema) { args ->
                    ToolSchema.checkValue(schema, args)
                    val value = execute(JSONObject().put("plugin", JSONObject().put("body", body)
                        .put("args", args).put("state", state).put("context", context)))
                    val output = value.getString("output")
                    val next = value.getJSONObject("state")
                    check(output.length <= 131_072 && next.toString().length <= 8192)
                    state = next
                    output
                }
            }
        }
    }

    companion object {
        private val template = Regex("""\{\{(session|workspace|name|role|depth|state)\}\}""")
    }
}
