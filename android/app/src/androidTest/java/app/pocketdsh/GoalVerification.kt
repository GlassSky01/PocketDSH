package app.pocketdsh

import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID

internal fun verifyGoalsAndCheckpoints(cache: File) {
    val dir = File(cache, UUID.randomUUID().toString()).apply { check(mkdir()) }
    try {
        val file = RunCheckpoint.file(dir, "session", "reply", true)
        val bytes = "测试".repeat(20000).toByteArray()
        file.writeBytes(bytes)
        RunCheckpoint.sync(file)
        check(RunCheckpoint.list(dir).getJSONObject(0).getString("reply") == "reply")
        val next = RunCheckpoint.file(dir, "session", "reply", true, "continue-1")
        next.writeText("prefix")
        check(RunCheckpoint.list(dir).objects().single { it.has("runId") }.getString("runId") == "continue-1")
        check(next.delete() && file.isFile)
        check(runCatching { RunCheckpoint.file(dir, "session", "reply", false, "unsafe/path") }.isFailure)
        val first = RunCheckpoint.read(file, 0)
        check(!first.getBoolean("done"))
        val last = RunCheckpoint.read(file, 65536)
        check(last.getBoolean("done"))
        val decoder = Base64.getDecoder()
        check((decoder.decode(first.getString("chunk")) + decoder.decode(last.getString("chunk"))).contentEquals(bytes))
        check(runCatching { RunCheckpoint.file(dir, "../bad", "reply", true) }.isFailure)
    } finally {
        dir.deleteRecursively()
    }
    val state = SessionGoal(JSONObject())
    val create = JSONObject().put("objective", "Test").put("max_goal_rounds", 4)
    check(runCatching { state.call("create_goal", create) { false } }.isFailure)
    val goal = JSONObject(state.call("create_goal", create) { true }).getJSONObject("goal")
    val args = JSONObject().put("goal_id", goal.getString("id")).put("revision", 1).put("action", "pause")
    check(runCatching { state.call("update_goal", args) { true } }.isFailure)
    state.call("get_goal", JSONObject()) { false }
    check("paused" in state.call("update_goal", args) { false })
    check(runCatching { state.call("update_goal", args) { true } }.isFailure)
    state.call("get_goal", JSONObject()) { false }
    check(runCatching { state.call("update_goal", args.put("revision", 2).put("action", "resume")) { true } }.isFailure)
    for (round in 1..3) {
        val automatic = SessionGoal(JSONObject().put("origin", "goal").put("goal", goal.put("roundsStarted", round).put("activation", "armed")))
        automatic.call("get_goal", JSONObject()) { false }
        check(runCatching { automatic.call("create_goal", create) { true } }.isFailure)
        val result = runCatching { automatic.call("update_goal",
            args.put("revision", 1).put("action", "blocked").put("blocked_reason", "Waiting")) { false } }
        check(result.isSuccess == (round == 3))
    }
}
