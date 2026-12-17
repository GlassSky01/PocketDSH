package app.pocketdsh

import org.json.JSONObject

/** The browser supplies the selected public model identifiers and preset.
 * Model-authored arguments cannot replace the workspace or supply credentials. */
internal class ScheduleTools(
    private val store: ScheduleStore,
    private val scope: AgentScope,
    private val defaults: JSONObject,
    private val changed: () -> Unit,
) {
    private val timing = "string Exactly two lines, DTSTART:YYYYMMDDTHHMMSSZ or DTSTART;TZID=Area/City:YYYYMMDDTHHMMSS, " +
        "then RRULE:FREQ=DAILY;COUNT=1 for one time or MINUTELY, HOURLY, DAILY, WEEKLY, MONTHLY or YEARLY. " +
        "INTERVAL, COUNT up to 1000 or UTC UNTIL, WKST and RFC 5545 BY rules. No BY parts for MINUTELY/HOURLY. " +
        "Use a single BYSECOND. Use MONTHLY or YEARLY for BYMONTHDAY or ordinal BYDAY. Minimum 60 seconds."
    private val target = "this_session|new_once|new This conversation, one new conversation reused, or a new one per occurrence."
    private val specs = mapOf(
        "schedule_create" to parameters("title!" to "string Up to 120 characters.", "prompt!" to "string",
            "rrule!" to timing, "target!" to target),
        "schedule_list" to parameters("active" to "boolean", "limit" to "integer", "offset" to "integer"),
        "schedule_view" to parameters("id!" to "string"),
        "schedule_edit" to parameters("id!" to "string", "action!" to "update|delete", "title" to "string",
            "prompt" to "string", "rrule" to timing, "target" to target, "active" to "boolean",
            "expectedUpdatedAt" to "string Revision returned by schedule_view.")
    )

    private fun checked(method: String, args: JSONObject, preview: Boolean): JSONObject {
        ToolSchema.checkValue(specs.getValue(method), args)
        return store.perform(method, args, scope, defaults, preview)
    }

    fun call(method: String, args: JSONObject, preview: Boolean = false): JSONObject {
        val result = checked(method, args, preview)
        if (!preview && !result.has("code") && method in setOf("schedule_create", "schedule_edit")) changed()
        return result
    }

    private fun review(method: String, args: JSONObject): JSONObject {
        ToolSchema.checkValue(specs.getValue(method), args)
        val before = if (method == "schedule_edit") {
            val prior = checked("schedule_view", JSONObject().put("id", args.getString("id")), false)
            check(!prior.has("code")) { prior.toString() }
            if (!args.has("expectedUpdatedAt")) args.put("expectedUpdatedAt", prior.getString("updatedAt"))
            prior
        } else null
        val result = checked(method, args, true)
        check(!result.has("code")) { result.toString() }
        val row = if (result.optBoolean("deleted")) checkNotNull(before) else result
        val destination = row.getJSONObject("target")
        return JSONObject().put("action", args.optString("action", "create")).put("title", row.getString("title"))
            .put("prompt", row.getString("prompt")).put("status", row.getString("status"))
            .put("rrule", row.getString("rrule")).put("scheduledAtLocal", row.getString("scheduledAtLocal"))
            .put("target", destination.getString("kind")).put("id", args.opt("id"))
            .put("targetSessionId", destination.opt("sessionId").takeIf { destination.getString("kind") == "session" })
    }

    fun install(plugins: AgentPlugins) {
        check(scope.role == "main" && plugins.scope == scope)
        plugins.prompt("schedule", "Only create or change schedules at the user's explicit request. " +
            "A mobile alarm queues a message and may be delayed. Model execution waits for PocketDSH to be open. " +
            "After downtime, only the most recent missed occurrence is queued. Never promise precise background delivery.")
        val descriptions = mapOf(
            "schedule_create" to "Schedule a user instruction. The user must approve before creation.",
            "schedule_list" to "List scheduled tasks in this workspace across sessions, active first.",
            "schedule_view" to "Read a scheduled task by id, including its next occurrence and revision.",
            "schedule_edit" to "Update, pause (active=false), resume (active=true) or delete a task with approval. " +
                "Deletion retains previously queued messages. Use expectedUpdatedAt for optimistic concurrency."
        )
        for ((method, spec) in specs) {
            val write = method == "schedule_create" || method == "schedule_edit"
            val approval: ((JSONObject) -> JSONObject)? = if (write) { input -> review(method, input) } else null
            plugins.register(method, descriptions.getValue(method), spec, approval) { input -> call(method, input).toString() }
        }
    }
}
