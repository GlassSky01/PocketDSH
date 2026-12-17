package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** In-memory transition of the schedule file. The host commits its task table
 * and its outbox together. No alarms or model requests are made by this class. */
internal class ScheduleBook(private val state: JSONObject, private val now: Long) {
    private val tasks = state.optJSONArray("tasks") ?: JSONArray().also { state.put("tasks", it) }
    private val outbox = state.optJSONArray("outbox") ?: JSONArray().also { state.put("outbox", it) }
    private val changes = setOf("title", "prompt", "rrule", "target", "active")
    var dirty = false
        private set

    private fun id() = UUID.randomUUID().toString()
    private fun lookup(key: String, workspace: String): JSONObject? = tasks.objects().find {
        it.getString("id") == key && it.getString("workspace") == workspace
    }

    private fun view(row: JSONObject): JSONObject {
        val public = JSONObject()
        for (key in listOf("id", "title", "prompt", "rrule", "target", "scheduledAt", "scheduledAtLocal",
            "status", "updatedAt", "lastDelivery")) public.put(key, row.opt(key))
        return public.put("kind", "rrule")
    }

    private fun list(workspace: String, args: JSONObject): JSONObject {
        val limit = args.optInt("limit", 100)
        val offset = args.optInt("offset", 0)
        require(limit in 1..500 && offset >= 0) { "invalid_rule: invalid page." }
        val rows = tasks.objects().filter {
            it.getString("workspace") == workspace &&
                (!args.has("active") || (it.getString("status") == "active") == args.getBoolean("active"))
        }.sortedWith(compareBy({ it.getString("status") != "active" }, { it.getLong("due") }, { it.getString("id") }))
        val items = rows.drop(offset).take(limit).map { view(it) }
        return JSONObject().put("items", JSONArray(items)).put("shown", items.size)
            .put("total", rows.size).put("offset", offset).put("limit", limit)
    }

    private fun revision(row: JSONObject) {
        val previous = row.optString("updatedAt").takeIf { it.isNotEmpty() }?.let { Instant.parse(it).toEpochMilli() }
        row.put("updatedAt", ScheduleRule.utc(maxOf(now, (previous ?: now - 1) + 1)))
    }

    private fun setTime(row: JSONObject, rule: ScheduleRule, time: Long) {
        row.put("due", time).put("scheduledAt", ScheduleRule.utc(time))
            .put("scheduledAtLocal", rule.localTime(time)).put("rrule", rule.expression)
    }

    private fun setTarget(row: JSONObject, scope: AgentScope, settings: JSONObject, choice: String) {
        require(scope.role == "main" && scope.session.isNotBlank())
        val selection = settings.getJSONObject("modelSelection")
        val model = JSONObject()
        for (key in listOf("providerId", "modelId", "reasoningEffort")) {
            if (key != "reasoningEffort" || selection.has(key)) {
                val value = selection.getString(key)
                require(value.isNotBlank() && value.length <= 512)
                model.put(key, value)
            }
        }
        val preset = settings.optString("presetId").takeIf { it.isNotBlank() }
        val target = JSONObject()
        when (choice) {
            "this_session" -> target.put("kind", "session").put("sessionId", scope.session)
            "new", "new_once" -> {
                if (choice == "new_once") target.put("sessionId", id())
                target.put("kind", choice).put("create", JSONObject().put("agentPreset", preset)
                    .put("cwd", scope.workspace.takeIf(String::isNotEmpty)))
            }
            else -> error("invalid_selector: unknown target.")
        }
        row.put("target", target).put("owner", scope.session).put("workspace", scope.workspace)
            .put("modelSelection", model).put("presetId", preset)
            .put("filePolicy", if (settings.optString("filePolicy") == "read-only") "read-only" else "ask")
    }

    private fun modify(row: JSONObject, args: JSONObject, scope: AgentScope, settings: JSONObject, fresh: Boolean) {
        val title = args.optString("title", row.optString("title")).trim()
        val prompt = args.optString("prompt", row.optString("prompt"))
        require(title.length in 1..120 && title.none { it.isISOControl() }) { "invalid_prompt: expected a title of up to 120 characters." }
        require(prompt.isNotBlank() && prompt.length <= 32_768) { "invalid_prompt: expected a nonempty instruction." }
        row.put("title", title).put("prompt", prompt)
        if (fresh || args.has("target")) setTarget(row, scope, settings, args.getString("target"))
        val previous = row.optString("status")
        val active = args.optBoolean("active", fresh || previous == "active" || previous == "ended" && args.has("rrule"))
        if (fresh || args.has("rrule") || active && previous != "active") {
            val rule = ScheduleRule(args.optString("rrule", row.optString("rrule")))
            val next = rule.next(now) ?: error("not_future: no future occurrence in this rule.")
            setTime(row, rule, next)
        }
        if (fresh || args.has("active") || args.has("rrule")) row.put("status", if (active) "active" else "paused")
        revision(row)
    }

    private fun absent(key: String) = JSONObject().put("id", key).put("code", "schedule_not_found")

    fun perform(method: String, args: JSONObject, scope: AgentScope, settings: JSONObject = JSONObject()): JSONObject {
        require(scope.role == "main")
        val workspace = scope.workspace
        when (method) {
            "schedule_list" -> return list(workspace, args)
            "schedule_create" -> {
                require(tasks.length() < 128) { "Schedule capacity reached. Delete unused tasks first." }
                val row = JSONObject().put("id", id())
                modify(row, args, scope, settings, true)
                tasks.put(row)
                dirty = true
                return view(row)
            }
            "schedule_edit", "schedule_view" -> {
                val key = args.getString("id")
                val row = lookup(key, workspace) ?: return absent(key)
                if (method == "schedule_view") return view(row)
                if (args.has("expectedUpdatedAt") && args.getString("expectedUpdatedAt") != row.getString("updatedAt")) {
                    return JSONObject().put("code", "schedule_conflict").put("id", key)
                }
                val index = (0 until tasks.length()).first { tasks.getJSONObject(it) === row }
                val patch = changes.any { args.has(it) }
                return when (args.getString("action")) {
                    "delete" -> {
                        require(!patch) { "invalid_selector: delete cannot include an update." }
                        tasks.remove(index)
                        dirty = true
                        JSONObject().put("id", key).put("deleted", true)
                    }
                    "update" -> {
                        require(patch) { "invalid_selector: no fields to update." }
                        val updated = JSONObject(row.toString())
                        modify(updated, args, scope, settings, false)
                        tasks.put(index, updated)
                        dirty = true
                        view(updated)
                    }
                    else -> error("invalid_selector: unknown action.")
                }
            }
            else -> error("Unknown schedule operation.")
        }
    }

    /** Keep one unconsumed delivery for a shared target. An alarm that wakes up
     * late can advance years of an open-ended rule in a single transition. */
    fun collect(): List<String> {
        val ready = mutableListOf<String>()
        for (row in tasks.objects().sortedBy { it.getLong("due") }) {
            if (row.getString("status") != "active" || row.getLong("due") > now) continue
            val target = row.getJSONObject("target")
            val key = row.getString("id")
            val destination = target.optString("sessionId").ifEmpty { id() }
            val previous = (0 until outbox.length()).firstOrNull {
                val queued = outbox.getJSONObject(it)
                queued.getString("source") == key && queued.getString("session") == destination
            }
            if (previous == null && outbox.length() >= 64) continue
            val rule = ScheduleRule(row.getString("rrule"))
            val window = rule.resolve(row.getLong("due"), now)
            val delivery = JSONObject().put("id", id()).put("origin", "schedule").put("source", key)
                .put("owner", row.getString("owner")).put("session", destination)
                .put("workspace", row.getString("workspace")).put("content", row.getString("prompt"))
                .put("createdAt", now).put("scheduledAt", ScheduleRule.utc(window.latest))
                .put("title", row.getString("title")).put("targetKind", target.getString("kind"))
                .put("filePolicy", row.getString("filePolicy")).put("presetId", row.opt("presetId"))
                .put("modelSelection", row.getJSONObject("modelSelection"))
            outbox.put(previous ?: outbox.length(), delivery)
            if (window.next == null) row.put("status", "ended")
            setTime(row, rule, window.next ?: window.latest)
            revision(row)
            dirty = true
            ready.add(destination)
        }
        return ready
    }

    fun nextWake(): Long? = tasks.objects().filter { it.optString("status") == "active" }
        .minOfOrNull { it.getLong("due") }?.let { if (it <= now) now + 60_000 else it }

    fun pending() = outbox.objects().sortedBy { it.getLong("createdAt") }

    fun ack(id: String, delivered: Boolean = true) {
        val index = (0 until outbox.length()).firstOrNull { outbox.getJSONObject(it).getString("id") == id } ?: return
        val entry = outbox.remove(index) as JSONObject
        dirty = true
        if (!delivered) return
        val row = lookup(entry.getString("source"), entry.getString("workspace")) ?: return
        row.put("lastDelivery", JSONObject().put("scheduledAt", entry.getString("scheduledAt"))
            .put("deliveredAt", ScheduleRule.utc(now)).put("targetSessionId", entry.getString("session")))
        revision(row)
    }

    fun clear(session: String? = null, workspace: String? = null) {
        for (i in tasks.length() - 1 downTo 0) {
            val row = tasks.getJSONObject(i)
            if (workspace != null && workspace != row.getString("workspace")) continue
            if (session == null || session == row.optString("owner") ||
                session == row.getJSONObject("target").optString("sessionId")) {
                tasks.remove(i)
                dirty = true
            }
        }
        for (i in outbox.length() - 1 downTo 0) {
            val delivery = outbox.getJSONObject(i)
            if (workspace != null && workspace != delivery.getString("workspace")) continue
            if (session == null || session == delivery.optString("owner") || session == delivery.getString("session")) {
                outbox.remove(i)
                dirty = true
            }
        }
    }
}
