package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject

/** One shared board per lead conversation. Mutations validate the entire graph
 * and persist the candidate before publishing a new revision to any reader. */
internal class TeamBoard(
    saved: JSONArray = JSONArray(),
    private val member: (String) -> Boolean,
    private val save: (JSONArray) -> Unit,
) {
    private data class Task(
        val id: String, val subject: String, val description: String, val blockedBy: List<String>,
        val scopes: List<String>, val revision: Int = 1, val status: String = "pending", val owner: String? = null
    ) {
        fun json() = JSONObject().put("id", id).put("revision", revision).put("subject", subject)
            .put("description", description).put("status", status).put("owner", owner)
            .put("blockedBy", JSONArray(blockedBy)).put("writeScopes", JSONArray(scopes))
    }

    private val tasks = linkedMapOf<String, Task>()

    init {
        for (item in saved.objects()) {
            val id = item.getString("id")
            check(id == "task-" + (tasks.size + 1))
            tasks[id] = Task(id, item.getString("subject"), item.getString("description"),
                item.strings("blockedBy"), item.strings("writeScopes"), item.getInt("revision"),
                item.getString("status"), item.optString("owner").takeIf(String::isNotEmpty))
        }
        validate(tasks)
    }

    private fun JSONObject.strings(key: String): List<String> {
        val values = optJSONArray(key) ?: return emptyList()
        require(values.length() <= 256)
        return List(values.length()) { values.get(it) as String }
    }

    private fun JSONObject.scopes() = strings("write_scopes").map { value ->
        val path = value.trim().replace('\\', '/')
        require(path.length in 1..1024 && !path.startsWith('/') && !path.matches(Regex("^[a-zA-Z]:.*")) &&
            path.none(Char::isISOControl)) { "Expected a workspace-relative write scope." }
        path.split('/').filterNot { it == "." || it.isEmpty() }
            .also { require(it.isNotEmpty() && ".." !in it) { "Invalid workspace-relative write scope." } }
            .joinToString("/")
    }.distinct()

    private fun JSONObject.text(key: String, limit: Int) = getString(key).trim().also {
        require(it.length in 1..limit) { "Expected nonblank $key of length 1..$limit." }
    }

    private fun validate(board: Map<String, Task>) {
        val visited = mutableSetOf<String>()
        val path = mutableSetOf<String>()
        fun visit(id: String) {
            if (id in visited) return
            require(path.add(id)) { "TEAM_TASK_DEPENDENCY_CYCLE: $id" }
            val task = board[id]
            require(task != null && task.status != "deleted") { "TEAM_TASK_NOT_FOUND: $id" }
            require(task.blockedBy.size == task.blockedBy.toSet().size) { "TEAM_INVALID_ARGUMENT: duplicate blocker" }
            task.blockedBy.forEach(::visit)
            path.remove(id)
            visited.add(id)
        }
        board.values.filterNot { it.status == "deleted" }.forEach { visit(it.id) }
    }

    private fun unblocked(task: Task) = task.blockedBy.all { tasks[it]?.status == "completed" }

    private fun view(task: Task): JSONObject {
        val warnings = JSONArray()
        if (task.status == "pending" || task.status == "in_progress") {
            for (other in tasks.values) {
                if (other.id == task.id || other.status != "in_progress") continue
                if (task.scopes.any { path -> other.scopes.any { scope ->
                    path == scope || path.startsWith("$scope/") || scope.startsWith("$path/")
                } }) warnings.put("write scopes overlap with " + other.id)
            }
        }
        return task.json().put("ready", task.status == "pending" && unblocked(task)).put("writeScopeWarnings", warnings)
    }

    @Synchronized fun snapshot(): JSONArray = JSONArray(tasks.values.filterNot { it.status == "deleted" }.map(::view))

    @Synchronized private fun list(args: JSONObject): JSONObject {
        require(!args.has("owner") || !args.has("unowned")) { "Choose owner or unowned." }
        val offset = args.optInt("cursor", 0).also { require(it >= 0) }
        val limit = args.optInt("limit", 50).also { require(it in 1..100) }
        val filtered = tasks.values.asSequence().filter { task ->
            task.status != "deleted" && (!args.has("status") || args.getString("status") == task.status) &&
                (!args.has("owner") || args.getString("owner") == task.owner) &&
                (!args.has("unowned") || args.getBoolean("unowned") == (task.owner == null)) &&
                (!args.has("ready") || args.getBoolean("ready") == (task.status == "pending" && unblocked(task)))
        }.drop(offset).take(limit + 1).toList()
        val page = JSONObject().put("tasks", JSONArray(filtered.take(limit).map(::view)))
        if (filtered.size > limit) page.put("nextCursor", offset + limit)
        return page
    }

    private fun commit(next: Task): JSONObject {
        val candidate = LinkedHashMap(tasks)
        candidate[next.id] = next
        validate(candidate)
        save(JSONArray(candidate.values.map { it.json() }))
        tasks[next.id] = next
        return view(next)
    }

    @Synchronized private fun create(args: JSONObject): JSONObject {
        check(tasks.values.count { it.status != "deleted" } < 256) { "TEAM_TASK_LIMIT" }
        return commit(Task("task-" + (tasks.size + 1), args.text("subject", 200),
            args.text("description", 16384), args.strings("blocked_by"), args.scopes()))
    }

    private fun find(id: String) = tasks[id] ?: error("TEAM_TASK_NOT_FOUND: $id")

    @Synchronized private fun update(actor: AgentScope, args: JSONObject): JSONObject {
        val task = find(args.getString("task_id"))
        check(task.revision == args.getInt("expected_revision")) {
            "TEAM_TASK_STALE_REVISION: " + task.id + " is revision " + task.revision
        }
        check(task.status != "deleted") { "TEAM_TASK_DELETED" }
        val action = args.getString("action")
        val lead = actor.depth == 0
        if (action != "claim" && action != "reassign") {
            check(lead || actor.name == task.owner) { "TEAM_TASK_UNAUTHORIZED: requires owner or lead." }
        }
        fun status(vararg choices: String) {
            check(task.status in choices) { "TEAM_TASK_INVALID_TRANSITION: $action on " + task.status }
        }
        fun assign(owner: String?): Task {
            if (owner == null) return task.copy(status = "pending", owner = null)
            check(unblocked(task)) { "TEAM_TASK_BLOCKED: unfinished dependencies." }
            check(member(owner)) { "Unknown teammate." }
            return task.copy(status = "in_progress", owner = owner)
        }
        val next = when (action) {
            "claim" -> {
                check(task.owner == null || task.owner == actor.name) { "TEAM_TASK_ALREADY_CLAIMED" }
                status("pending")
                assign(actor.name)
            }
            "release" -> { status("in_progress"); assign(null) }
            "complete" -> { status("in_progress"); task.copy(status = "completed") }
            "reopen" -> { status("completed"); assign(null) }
            "edit" -> {
                require(listOf("subject", "description", "write_scopes").any(args::has))
                task.copy(subject = if (args.has("subject")) args.text("subject", 200) else task.subject,
                    description = if (args.has("description")) args.text("description", 16384) else task.description,
                    scopes = if (args.has("write_scopes")) args.scopes() else task.scopes)
            }
            "set_dependencies" -> {
                require(args.has("blocked_by"))
                task.copy(blockedBy = args.strings("blocked_by"))
            }
            "reassign" -> {
                check(lead) { "TEAM_LEAD_REQUIRED" }
                status("pending", "in_progress")
                assign(if (args.has("owner")) args.getString("owner") else null)
            }
            "delete" -> {
                check(tasks.values.none { it.status != "deleted" && task.id in it.blockedBy }) { "TEAM_TASK_HAS_DEPENDENTS" }
                task.copy(status = "deleted")
            }
            else -> error("TEAM_INVALID_ARGUMENT")
        }
        return commit(next.copy(revision = task.revision + 1))
    }

    fun install(plugins: AgentPlugins) {
        val actor = plugins.scope
        plugins.prompt("team", "The lead and its teammates share a task board. List, get, then claim a ready task " +
            "using its current revision before working. Mark it complete after verification. Write scopes are " +
            "advisory: coordinate overlaps before editing. Assignment alone does not start an agent.")
        fun tool(name: String, description: String, schema: JSONObject, call: (JSONObject) -> JSONObject) {
            plugins.register("team_task_$name", description, schema) { args ->
                ToolSchema.checkValue(schema, args)
                call(args).toString()
            }
        }
        val id = "task_id!" to "string"
        val blocked = "blocked_by" to "string[] Prerequisite task ids."
        val scopes = "write_scopes" to "string[] Advisory workspace-relative file/directory prefixes."
        tool("create", "Create an unowned pending task with acceptance criteria.",
            parameters("subject!" to "string", "description!" to "string", blocked, scopes), ::create)
        tool("list", "List current tasks, revisions, owners, readiness and write scope warnings.",
            parameters("status" to "pending|in_progress|completed", "owner" to "string", "unowned" to "boolean",
                "ready" to "boolean", "cursor" to "integer", "limit" to "integer"), ::list)
        tool("get", "Get a task by id, including a deleted task.", parameters(id)) {
            synchronized(this) { view(find(it.getString("task_id"))) }
        }
        tool("update", "Update one task using its latest revision. Only lead may reassign. Omit owner to unassign.",
            parameters(id, "expected_revision!" to "integer",
                "action!" to "claim|release|edit|set_dependencies|complete|reopen|reassign|delete",
                "subject" to "string", "description" to "string", blocked, scopes, "owner" to "string")) { update(actor, it) }
    }
}
