package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal fun verifyTeamBoard(): String {
    var saved = JSONArray()
    var fail = false
    val board = TeamBoard(member = { it in setOf("lead", "a", "b") }) {
        if (fail) error("disk full")
        saved = JSONArray(it.toString())
    }
    val lead = AgentPlugins(AgentScope("lead", "w"))
    val first = AgentPlugins(AgentScope("a", "w", "team", "a", 1))
    val second = AgentPlugins(AgentScope("b", "w", "team", "b", 1))
    for (p in listOf(lead, first, second)) {
        board.install(p)
        check(p.declarations(false).size == 4 && p.declarations(true).size == 4)
    }
    fun call(p: AgentPlugins, action: String, args: String) = JSONObject(p.call("team_task_$action", JSONObject(args)))
    fun update(p: AgentPlugins, id: Int, revision: Int, action: String, extra: String = "") =
        call(p, "update", """{"task_id":"task-$id","expected_revision":$revision,"action":"$action"$extra}""")
    fun fails(expected: String, action: () -> Any) {
        val reason = runCatching(action).exceptionOrNull()?.message.orEmpty()
        check(expected in reason) { "Expected $expected, got $reason" }
    }
    val one = call(lead, "create", """{"subject":"First","description":"Plan","write_scopes":["src/","src"]}""")
    check(one.getJSONArray("writeScopes").length() == 1 && one.getBoolean("ready"))
    val two = call(first, "create", """{"subject":"Second","description":"Write","blocked_by":["task-1"]}""")
    check(!two.getBoolean("ready"))
    fails("CYCLE") { update(lead, 1, 1, "set_dependencies", ""","blocked_by":["task-2"]""") }
    fails("DEPENDENTS") { update(lead, 1, 1, "delete") }
    fails("BLOCKED") { update(first, 2, 1, "claim") }
    fails("LEAD_REQUIRED") { update(first, 1, 1, "reassign", ",\"owner\":\"b\"") }
    val claimed = update(first, 1, 1, "claim")
    check(claimed.getString("owner") == "a" && claimed.getInt("revision") == 2)
    fails("STALE_REVISION") { update(lead, 1, 1, "release") }
    fails("UNAUTHORIZED") { update(second, 1, 2, "complete") }
    val overlap = call(lead, "create", """{"subject":"Third","description":"Test","write_scopes":["src/a"]}""")
    check(overlap.getJSONArray("writeScopeWarnings").length() == 1)
    fails("scope") { update(lead, 3, 1, "edit", ""","write_scopes":["../src"]""") }
    update(first, 1, 2, "complete")
    check(call(second, "list", """{"ready":true,"limit":1}""").getInt("nextCursor") == 1)
    val gate = CountDownLatch(1)
    val success = AtomicInteger()
    val racers = listOf(first, second).map { actor ->
        thread {
            check(gate.await(3, TimeUnit.SECONDS))
            if (runCatching { update(actor, 2, 1, "claim") }.isSuccess) success.incrementAndGet()
        }
    }
    gate.countDown()
    racers.forEach { it.join(3000) }
    check(success.get() == 1)
    update(lead, 2, 2, "release")
    update(lead, 2, 3, "reassign", ",\"owner\":\"b\"")
    update(second, 2, 4, "complete")
    update(second, 2, 5, "reopen")
    update(lead, 3, 1, "delete")
    check(call(first, "get", """{"task_id":"task-3"}""").getString("status") == "deleted")
    fail = true
    fails("disk full") { update(lead, 2, 6, "edit", ",\"subject\":\"Lost\"") }
    val restored = TeamBoard(saved, { true }) {}
    check(restored.snapshot().toString() == board.snapshot().toString())
    check(restored.snapshot().length() == 2 && "Lost" !in restored.snapshot().toString())
    return "PASS: shared task dependencies, concurrent claims, owner permissions, scope overlaps and durable revisions.\n"
}
