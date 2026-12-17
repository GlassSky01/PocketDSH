package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** The UI addresses an active group by both workspace and lead session. */
internal object AgentRuns {
    private val active = ConcurrentHashMap<AgentScope, AgentGroup>()

    // Opening the journal marks orphaned tasks interrupted. Reserve the scope
    // before constructing a group so a duplicate request cannot touch a live run.
    fun attach(scope: AgentScope, create: () -> AgentGroup): AgentGroup =
        checkNotNull(active.compute(scope) { key, current ->
            check(current == null) { "Agent group already active." }
            create().also { check(it.journal.scope == key) }
        })

    fun release(group: AgentGroup) {
        try { group.close() } finally { active.remove(group.journal.scope, group) }
    }

    fun clear(app: Context, session: String?) {
        active.entries.filter { session == null || it.key.session == session }.forEach { release(it.value) }
        AgentJournal.remove(app, session)
    }

    fun handle(app: Context, method: String, args: JSONObject): Any {
        val scope = AgentScope(args.getString("session"), args.optString("workspace"))
        val row = active[scope]
        if (method == "agents.snapshot") {
            val journal = row?.journal ?: AgentJournal(app, scope)
            return journal.snapshot(row != null, args.optString("name"))
        }
        val group = checkNotNull(row) { "Agent group is no longer running." }
        val name = args.getString("name")
        return when (method) {
            "agents.stopWorkflow" -> group.stopWorkflow(name)
            "agents.interrupt" -> group.interrupt("lead", name)
            "agents.send" -> JSONObject().put("id", group.steer(name, args.getString("message")))
            else -> error("Unknown agent operation.")
        }
    }

    fun childOptions(parent: JSONObject, child: AgentGroup.Child): JSONObject {
        val inherited = parent.optString("filePolicy", "workspace-write")
        val policy = when {
            child.readOnly || inherited == "read-only" -> "read-only"
            inherited == ShellJobs.FULL_ACCESS -> "ask"
            else -> inherited
        }
        val options = JSONObject().put("openAI", parent.getBoolean("openAI")).put("id", child.plugins.scope.workspace)
            .put("origin", "agent").put("filePolicy", policy)
            .put("fileObservation", JSONObject().put("session", child.plugins.scope.session).put("reply", child.reply))
        for (key in listOf("compaction", "instructionDirectory", "searchTimeoutMs", "imageInput",
            "sampleOverCapGlobResults", "plugins")) parent.opt(key)?.let { options.put(key, it) }
        parent.optJSONObject("clock")?.let { clock ->
            val fresh = JSONObject().put("turn", 1).put("firstStep", 1)
            for (key in listOf("refreshIntervalMs", "timeZone", "browserTimeZones")) fresh.put(key, clock.opt(key))
            options.put("clock", fresh)
        }
        return options
    }

    fun childBody(body: String, child: AgentGroup.Child, openAI: Boolean): String {
        val request = JSONObject(body).put("model", child.model)
        val initial = request.getJSONArray("messages")
        val messages = JSONArray()
        val hint = "You are Agent " + child.plugins.scope.name + ". Carry out the delegated task under the " +
            "current file policy. Your final answer goes to the coordinator. Include results, supporting evidence " +
            "and any unresolved issues. Only the final answer and change summary are forwarded automatically."
        val base = if (openAI) initial.optJSONObject(0)?.takeIf { it.optString("role") == "system" }
            ?.optString("content").orEmpty() else request.optString("system")
        val system = listOf(base, hint).filter(String::isNotBlank).joinToString("\n\n")
        if (openAI) messages.put(JSONObject().put("role", "system").put("content", system))
        else request.put("system", system)
        for (item in child.history.objects()) messages.put(item)
        val last = messages.optJSONObject(messages.length() - 1)
        if (last?.optString("role") == "user") {
            val content = last.optJSONArray("content")
            if (content == null) last.put("content", last.optString("content") + "\n\n" + child.prompt)
            else content.put(JSONObject().put("type", "text").put("text", child.prompt))
        } else messages.put(JSONObject().put("role", "user").put("content", child.prompt))
        if (child.effort != null) {
            request.put("thinking", JSONObject().put("type", if (child.effort == "off") "disabled" else "enabled"))
            if (child.effort == "off") {
                request.remove("reasoning_effort")
                request.remove("output_config")
            } else if (openAI) request.put("reasoning_effort", child.effort)
            else request.put("output_config", JSONObject().put("effort", child.effort))
        }
        return request.put("messages", messages).toString()
    }
}
