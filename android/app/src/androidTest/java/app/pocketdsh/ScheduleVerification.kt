package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID

/** A simulated calendar in the instrumentation cache. No Android alarms,
 * notifications, real session writes or model connections are installed. */
internal fun verifySchedules(app: Context): String {
    val root = File(app.cacheDir, "test-calendar-" + UUID.randomUUID()).apply { check(mkdir()) }
    val file = File(root, "state.json")
    var time = Instant.parse("2026-04-01T00:00:00Z").toEpochMilli()
    val alarms = mutableListOf<Long?>()
    val notifications = mutableListOf<List<String>>()
    val scope = AgentScope("local-session", "fixture")
    val settings = JSONObject("""{"modelSelection":{"providerId":"mock","modelId":"demo","apiKey":"never-save"},
        "presetId":"preset","filePolicy":"danger-full-access"}""")
    fun store() = ScheduleStore(file, { time }, { alarms.add(it) }, { notifications.add(it) })
    val plugins = AgentPlugins(scope)
    val tools = ScheduleTools(store(), scope, settings) {}
    tools.install(plugins)
    fun query(name: String, input: JSONObject, accept: Boolean = true): JSONObject {
        val response = plugins.call("schedule_$name", input) { proposal ->
            check(proposal.has("title") && proposal.has("scheduledAtLocal") && !proposal.has("modelSelection"))
            if (proposal.getString("target") == "session") check(proposal.getString("targetSessionId") == scope.session)
            else check(!proposal.has("targetSessionId"))
            accept
        }
        return JSONObject(response)
    }
    fun spec(target: String = "this_session") = JSONObject().put("title", "Fixture").put("prompt", "Local sample")
        .put("rrule", "DTSTART;TZID=Asia/Shanghai:20260401T080100\nRRULE:FREQ=MINUTELY;COUNT=15").put("target", target)
    fun pending() = store().pending(JSONArray()).getJSONArray("entries").objects()
    try {
        check(runCatching { query("create", spec(), false) }.isFailure && !file.exists() && alarms.isEmpty())
        check(runCatching { query("create", spec().put("rrule", "not valid")) }.isFailure)
        check(runCatching { tools.install(AgentPlugins(scope.copy(role = "workflow"))) }.isFailure)
        val first = query("create", spec())
        val key = first.getString("id")
        fun reference() = JSONObject().put("id", key)
        fun change() = reference().put("action", "update")
        check(first.getString("scheduledAtLocal") == "2026-04-01T08:01:00+08:00")
        check(alarms.last() == time + 60_000)
        check(!file.readText().contains("never-save"))
        val other = ScheduleTools(store(), scope.copy(workspace = "other"), settings) {}
        check(other.call("schedule_view", reference()).getString("code") == "schedule_not_found")
        check(query("list", JSONObject()).getInt("total") == 1)
        val stale = first.getString("updatedAt")
        val altered = change().put("prompt", "wrong edit")
        val race = plugins.call("schedule_edit", altered) {
            query("edit", change().put("title", "Concurrent edit"))
            true
        }
        check("schedule_conflict" in race)
        check(tools.call("schedule_edit", change().put("active", false).put("expectedUpdatedAt", stale))
            .getString("code") == "schedule_conflict")
        check(query("edit", change().put("active", false)).getString("status") == "paused")
        check(alarms.last() == null)
        time += 2 * 60_000
        check(pending().isEmpty())
        val resumed = query("edit", change().put("active", true))
        check(resumed.getString("scheduledAt") == "2026-04-01T00:03:00.000Z")
        time += 4 * 60_000
        val delivery = pending().single()
        check(delivery.getString("content") == "Local sample" && delivery.getString("session") == scope.session)
        check(delivery.getString("filePolicy") == "ask")
        check(delivery.getString("scheduledAt") == "2026-04-01T00:06:00.000Z")
        val saved = delivery.getString("id")
        check(pending().single().getString("id") == saved && notifications.size == 1)
        time += 60_000
        val replaced = pending().single()
        check(replaced.getString("id") != saved)
        store().ack(saved)
        check(pending().single().getString("id") == replaced.getString("id"))
        store().ack(replaced.getString("id"))
        store().ack(replaced.getString("id"))
        check(pending().isEmpty() && query("view", reference()).has("lastDelivery"))
        check(notifications.last().isEmpty())
        val once = query("create", spec("new_once")).getJSONObject("target").getString("sessionId")
        val each = query("create", spec("new"))
        check(!each.getJSONObject("target").has("sessionId"))
        check(query("list", JSONObject().put("offset", 1).put("limit", 1)).getInt("shown") == 1)
        time += 60_000
        check(pending().size == 3)
        time += 60_000
        val entries = pending()
        check(entries.size == 4 && entries.count { it.getString("session") == once } == 1)
        val created = entries.filter { it.getString("targetKind") == "new" }
        check(created.map { it.getString("session") }.distinct().size == 2)
        check(created.all { it.getString("presetId") == "preset" })
        check(query("edit", reference().put("action", "delete")).getBoolean("deleted"))
        check(pending().size == 4 && query("view", reference()).getString("code") == "schedule_not_found")
        time += 60 * 60_000
        store().refresh()
        check(query("list", JSONObject().put("active", true)).getInt("total") == 0)
        check(alarms.last() == null)
        store().clear(once)
        check(pending().none { it.getString("session") == once })
        store().detach("unrelated")
        check(pending().isNotEmpty())
        val later = JSONObject().put("rrule", "DTSTART:20260401T020000Z\nRRULE:FREQ=DAILY;COUNT=1")
            .put("target", "new").put("prompt", "Independent").put("title", "Test")
        other.call("schedule_create", later)
        store().detach(scope.workspace)
        check(pending().isEmpty() && query("list", JSONObject()).getInt("total") == 0)
        check(other.call("schedule_list", JSONObject()).getInt("total") == 1)
        check(notifications.last().isEmpty())
        store().clear(scope.session)
        check(other.call("schedule_list", JSONObject()).getInt("total") == 0 && alarms.last() == null)
    } finally { root.deleteRecursively() }
    return "PASS: simulated calendar, model approval, workspace and credential isolation, revision conflicts, missed triggers, destinations, durable acknowledgements and cleanup.\n"
}
