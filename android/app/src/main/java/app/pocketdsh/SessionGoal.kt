package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Session state enters with the request and is committed via the durable tool result. */
internal class SessionGoal(options: JSONObject) {
    private var current = options.optJSONObject("goal")?.let { JSONObject(it.toString()) }
    private val direct = options.optString("origin", "user") == "user"
    private val round = options.optString("origin") == "goal"
    private var observed: Pair<String, Long>? = null

    fun declarations(openAI: Boolean): List<JSONObject> {
        fun declare(name: String, description: String, fields: String, required: List<String>) =
            toolDeclaration(openAI, name, description, JSONObject().put("type", "object")
                .put("additionalProperties", false).put("properties", JSONObject(fields)).put("required", JSONArray(required)))
        return listOf(
            declare("get_goal", "Read the current session goal, including the id and revision required by update_goal.", "{}", emptyList()),
            declare("create_goal", "Create a persistent goal only for a long-running objective requested directly by the user. Do not use for single-turn work. Automatic continuation requires user approval.",
                """{"objective":{"type":"string"},"max_goal_rounds":{"type":"integer","minimum":1}}""", listOf("objective")),
            declare("update_goal", "Read get_goal first. Edit, pause and resume require a direct human request. During automatic rounds only complete or blocked are allowed. A block requires a persistent obstacle for at least three rounds.",
                """{"goal_id":{"type":"string"},"revision":{"type":"integer"},"action":{"type":"string","enum":["edit","pause","resume","complete","blocked"]},"objective":{"type":"string"},"max_goal_rounds":{"type":"integer","minimum":1},"blocked_reason":{"type":"string"}}""",
                listOf("goal_id", "revision", "action"))
        )
    }

    private fun number(args: JSONObject, key: String): Long {
        val n = args.opt(key) as? Number ?: error("$key must be a positive safe integer")
        require(n.toLong() in 1..9007199254740991L && n.toDouble() == n.toLong().toDouble()) { "Invalid $key" }
        return n.toLong()
    }

    private fun text(args: JSONObject, key: String): String =
        (args.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: error("Missing $key")

    fun call(name: String, args: JSONObject, confirm: (JSONObject) -> Boolean): String {
        val goal = current
        if (name == "get_goal") {
            observed = goal?.let { it.getString("id") to it.getLong("revision") }
            if (goal == null) return """{"goal":null}"""
        } else if (name == "create_goal") {
            require(direct) { "A direct human request is required." }
            require(goal == null || goal.optString("phase") == "complete") { "A goal already exists. Call get_goal." }
            val cap = if (args.has("max_goal_rounds")) number(args, "max_goal_rounds") else 256L
            val next = JSONObject().put("id", UUID.randomUUID().toString()).put("revision", 1)
                .put("objective", text(args, "objective")).put("phase", "active")
                .put("roundsStarted", 0).put("maxGoalRounds", cap).put("activation", "armed")
            check(confirm(next)) { "The user declined automatic goal rounds. Do not retry." }
            current = next
        } else {
            check(name == "update_goal" && goal != null) { "No current goal." }
            val ref = text(args, "goal_id") to number(args, "revision")
            require(observed == ref && ref.first == goal.getString("id") && ref.second == goal.getLong("revision")) {
                "Stale or unread goal. Call get_goal before updating."
            }
            val action = text(args, "action")
            val phase = goal.getString("phase")
            require(phase != "complete") { "Goal already complete." }
            require(direct || round && action in setOf("complete", "blocked")) { "A direct human request is required." }
            require(action == "edit" || !args.has("objective") && !args.has("max_goal_rounds"))
            require(action == "blocked" || !args.has("blocked_reason"))
            val next = JSONObject(goal.toString()).put("revision", ref.second + 1)
            when (action) {
                "edit" -> {
                    require(args.has("objective") || args.has("max_goal_rounds"))
                    if (args.has("objective")) next.put("objective", text(args, "objective"))
                    if (args.has("max_goal_rounds")) next.put("maxGoalRounds", number(args, "max_goal_rounds"))
                }
                "pause" -> {
                    require(phase == "active")
                    next.put("phase", "paused").put("activation", "disarmed")
                }
                "resume" -> {
                    check(phase != "paused") { "A paused goal must be resumed by the user." }
                    next.remove("blockedReason")
                    next.put("phase", "active").put("activation", "armed")
                }
                "complete" -> {
                    next.remove("blockedReason")
                    next.put("phase", "complete").put("activation", "disarmed")
                }
                "blocked" -> {
                    require(!round || goal.getLong("roundsStarted") >= 3) { "Blocked requires at least three goal rounds." }
                    next.put("phase", "blocked").put("activation", "disarmed").put("blockedReason",
                        JSONObject().put("code", "model").put("message", text(args, "blocked_reason")))
                }
                else -> error("Invalid goal action")
            }
            if (action in setOf("resume", "edit")) check(confirm(next)) { "Goal change rejected." }
            current = next
            observed = null
        }
        val view = JSONObject(checkNotNull(current).toString())
        val activation = view.remove("activation")
        return JSONObject().put("goal", view).put("activation", activation).toString()
    }
}
