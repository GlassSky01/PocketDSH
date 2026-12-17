package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A group lives as long as the native root request. Each child has its own
 * stream, tool registry, cancellation signal and local text history. */
internal class AgentGroup(
    val journal: AgentJournal,
    private val config: JSONObject,
    private val model: String,
    private val checkRoot: () -> Unit,
    private val disconnect: (Thread) -> Unit,
    private val runChild: (Child) -> Unit,
) : AutoCloseable {
    data class Child(
        val plugins: AgentPlugins, val history: JSONArray, val prompt: String, val model: String,
        val readOnly: Boolean, val reply: String, val active: () -> Unit, val effort: String?
    )
    data class Outcome(val text: String?, val status: String, val changes: JSONArray)
    data class Handle(val name: String, val session: String, val result: CompletableFuture<Outcome>)

    private class Member(val scope: AgentScope, val record: JSONObject, val parent: String) {
        val inbox = ArrayDeque<AgentNotice>()
        var execution: Execution? = null
        var current: JSONObject? = null
        val name get() = scope.name
        val reusable get() = scope.role != "workflow"
    }
    private class Execution(val turn: JSONObject) {
        val result = CompletableFuture<Outcome>()
        val changes = JSONArray()
        @Volatile var thread: Thread? = null
        @Volatile var stopped = false
        var finishing = false
        var steps = 0
        var answer: String? = null
        var lastSentToParent = false
    }

    private val lock = Object()
    private val lead = Member(journal.scope, JSONObject(), "")
    private val members = linkedMapOf("lead" to lead)
    private val limit = config.optInt("limit", 3).coerceIn(1, 8)
    private val depth = config.optInt("depth", 1).coerceIn(1, 3)
    private val team = config.optString("mode") == "team"
    private val provider = config.optString("provider", "current")
    private val models = buildSet {
        add(model)
        val allowed = config.optJSONArray("models") ?: JSONArray()
        for (i in 0 until allowed.length()) add(allowed.getString(i))
    }
    @Volatile private var closed = false
    private var activations = 0
    private var finishing = false
    private var workflows: AgentWorkflows? = null
    private val board = if (!team) null else TeamBoard(journal.tasks(),
        { name -> synchronized(lock) { members[name]?.reusable == true } },
        { tasks -> synchronized(lock) { active(); journal.saveTasks(tasks) } })

    init {
        journal.restoreWorkflows()
        for (record in journal.members(restore = true)) {
            if (record.optString("role") == "workflow") continue
            val name = record.getString("name")
            val scope = AgentScope(record.getString("id"), lead.scope.workspace, record.getString("role"), name,
                record.getInt("depth"))
            members[name] = Member(scope, record, record.getString("parent"))
        }
    }

    private fun active(execution: Execution? = null) {
        checkRoot()
        check(!closed && execution?.stopped != true && !Thread.currentThread().isInterrupted) { "Agent interrupted." }
    }

    private fun running() = members.values.count { it.execution != null }
    private fun directMember(name: String) = members[name]?.takeIf { it.reusable } ?: error("Unknown agent: $name")

    fun install(plugins: AgentPlugins) {
        check(plugins.scope == lead.scope)
        install(lead, null, plugins)
    }

    fun enableWorkflows(app: android.content.Context, plugins: AgentPlugins) {
        check(plugins.scope == lead.scope && workflows == null)
        val controller = AgentWorkflows(app.applicationContext, journal, { active() },
            startChild = { spec ->
                synchronized(lock) {
                    active()
                    if (running() >= limit) null else {
                        if (spec.has("provider") || spec.has("model")) {
                            if (!spec.has("provider")) spec.put("provider", provider)
                            if (!spec.has("model")) spec.put("model", model)
                        }
                        spawn(lead, spec, fork = false, workflow = true)
                    }
                }
            },
            stopChild = { name -> interrupt("lead", name) },
            settled = { notice ->
                synchronized(lock) {
                    if (!closed && notice != null && lead.inbox.size < 256) enqueue(lead, notice)
                    lock.notifyAll()
                }
            })
        workflows = controller
        controller.install(plugins)
    }

    fun stopWorkflow(id: String): Boolean = workflows?.cancel(id) == true

    private fun install(actor: Member, execution: Execution?, plugins: AgentPlugins) {
        val caller = actor.scope
        plugins.hooks = hooks(actor, execution)
        plugins.section("subagent:identity") {
            val parent = if (actor === lead) "" else " Parent: " + actor.parent + "."
            "Your agent name is " + actor.name + ".$parent Maximum simultaneous child agents: $limit."
        }
        if (!actor.reusable) return
        board?.install(plugins)
        plugins.prompt("subagent", "Delegate independent work only when it helps with the user's request. " +
            "Child agents share workspace files. Coordinate edits and review results. Start independent tasks together. " +
            "Agent messages and direct child results arrive automatically before the next step. " +
            "Use wait_agent when waiting is the only remaining work. Do not invent missing results.")
        fun tool(name: String, description: String, schema: JSONObject, call: (JSONObject) -> String) {
            plugins.register(name, description, schema) { args ->
                active(execution)
                ToolSchema.checkValue(schema, args)
                call(args)
            }
        }
        if (caller.depth < depth) {
            val options = parameters("description!" to "string Short description for the user.",
                "name" to "string Unique short lowercase name, e.g. reviewer.",
                "prompt!" to "string Complete task and acceptance criteria.",
                "agent_preset" to "worker|read-only", "provider" to "string", "model" to "string",
                "reasoning_effort" to "string")
            for ((name, fork) in listOf("subagent" to false, "subagent_fork" to true)) {
                val context = if (fork) "Inherit the current conversation." else "Give it a standalone prompt."
                tool(name, "Start an independent child and return its name immediately. $context " +
                    "The child may use built-in workspace tools under inherited permissions.", options) { args ->
                    val child = spawn(actor, args, fork)
                    "started subagent " + child.name
                }
            }
            tool("list_subagent_models", "Inspect available provider, model and reasoning options for delegation.",
                parameters("provider" to "string", "model" to "string")) { args ->
                when {
                    !args.has("provider") -> {
                        require(!args.has("model"))
                        JSONObject().put("providers", JSONArray().put(provider))
                    }
                    else -> {
                        require(args.getString("provider") == provider)
                        if (args.has("model")) {
                            require(args.getString("model") in models)
                            JSONObject().put("model", args.getString("model")).put("reasoning_efforts", config.optJSONArray("efforts") ?: JSONArray())
                        } else JSONObject().put("provider", provider).put("models", JSONArray(models.toList()))
                    }
                }.toString()
            }
        }
        tool("list_agents", "List lead, continuable descendants, status and shared capacity.", parameters()) { listing().toString() }
        tool("send_message", "Steer a running agent or resume an inactive agent. Target another agent from list_agents.",
            parameters("agent!" to "string", "message!" to "string")) { args ->
            val id = send(actor, args.getString("agent"), args.getString("message"))
            if (execution != null && args.getString("agent") == actor.parent) execution.lastSentToParent = true
            JSONObject().put("messageId", id).toString()
        }
        tool("wait_agent", "Wait for a new message or child result. timeout_ms is 10000..3600000.",
            parameters("timeout_ms" to "integer")) { args ->
            val timeout = args.optLong("timeout_ms", 30_000).also { require(it in 10_000..3_600_000) }
            JSONObject().put("timedOut", !await(actor, execution, timeout)).toString()
        }
        if (caller.depth < depth) tool("interrupt_agent", "Interrupt a running descendant. It can be resumed with send_message.",
            parameters("agent!" to "string")) { args ->
            JSONObject().put("accepted", interrupt(actor.name, args.getString("agent"))).toString()
        }
    }

    private fun listing() = synchronized(lock) {
        val people = JSONArray()
        for (member in members.values) if (member.reusable) {
            val working = member === lead || member.execution != null
            people.put(JSONObject().put("name", member.name).put("status", if (working) "running" else "inactive")
                .put("description", member.record.optString("description", "root agent")))
        }
        JSONObject().put("agents", people).put("running", running()).put("limit", limit)
    }

    private fun enqueue(member: Member, notice: AgentNotice) {
        check(member.inbox.size < 256) { "Agent mailbox full." }
        member.inbox.add(notice)
        lock.notifyAll()
    }

    private fun await(actor: Member, execution: Execution?, ms: Long): Boolean = synchronized(lock) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (actor.inbox.isEmpty() && System.nanoTime() < end) {
            active(execution)
            lock.wait(150)
        }
        actor.inbox.isNotEmpty()
    }

    private fun hooks(actor: Member, execution: Execution?) = object : AgentHooks {
        override fun beforeStep(request: JSONObject): List<AgentNotice> = synchronized(lock) {
            active(execution)
            if (execution != null) check(++execution.steps <= 80) { "Child step limit reached." }
            actor.current = request
            actor.inbox.toList().also {
                actor.inbox.clear()
                if (execution != null && it.isNotEmpty()) {
                    val notices = execution.turn.getJSONArray("notices")
                    it.forEach { item ->
                        if (notices.length() < 64) notices.put(utf8Prefix(item.text, 8192))
                        item.changes?.objects()?.take(128 - execution.changes.length())?.forEach(execution.changes::put)
                    }
                }
            }
        }

        override fun continueAfter(answer: String?, usage: JSONObject): Boolean = synchronized(lock) {
            active(execution)
            // A lead which ends its model turn early must still integrate pending
            // results. Wait off-network until there is something new to report.
            while (actor.inbox.isEmpty() && ((actor === lead && workflows?.running == true) ||
                    members.values.any { member ->
                        member.execution != null && (actor === lead || member.parent == actor.name)
                    })) {
                active(execution)
                lock.wait(150)
            }
            if (actor.inbox.isNotEmpty()) return@synchronized true
            if (execution != null) {
                execution.finishing = true
                execution.answer = answer
                execution.turn.put("usage", JSONObject(usage.toString()))
            } else finishing = true
            false
        }

        override fun observe(result: JSONObject) {
            if (execution == null) return
            synchronized(lock) {
                active(execution)
                val changes = result.optJSONArray("workspaceChanges")?.objects()
                    ?: listOfNotNull(result.optJSONObject("workspaceChange"))
                changes.take((128 - execution.changes.length()).coerceAtLeast(0)).forEach(execution.changes::put)
                val calls = execution.turn.getJSONArray("tools")
                if (calls.length() < 64) {
                    calls.put(JSONObject().put("name", result.getString("name"))
                        .put("input", utf8Prefix(result.optString("input"), 1024))
                        .put("output", utf8Prefix(result.optString("output"), 2048))
                        .put("isError", result.optBoolean("isError")))
                }
                if (result.optString("name") != "send_message") execution.lastSentToParent = false
                journal.save(actor.record)
            }
        }
    }

    private fun route(args: JSONObject): String {
        if (!args.has("provider") && !args.has("model")) {
            require(!args.has("reasoning_effort")) { "Reasoning effort requires provider and model." }
            return model
        }
        require(args.optString("provider") == provider && args.optString("model") in models) { "Choose an authorized provider and model." }
        if (args.has("reasoning_effort")) {
            val efforts = config.optJSONArray("efforts") ?: JSONArray()
            require((0 until efforts.length()).any { efforts.optString(it) == args.optString("reasoning_effort") })
        }
        return args.getString("model")
    }

    private fun spawn(actor: Member, args: JSONObject, fork: Boolean, workflow: Boolean = false): Handle = synchronized(lock) {
        active(actor.execution)
        val prompt = args.getString("prompt").also { require(it.isNotBlank() && it.length <= 65_536) }
        val description = args.getString("description").trim().also { require(it.length in 1..256) }
        val parent = if (actor === lead) "" else actor.name + "/"
        val simple = args.optString("name", "").ifEmpty {
            val prefix = if (workflow) "workflow-" else "agent-"
            generateSequence(1) { it + 1 }.map { prefix + it }.first { parent + it !in members }
        }
        require(simple != "lead" && simple.matches(Regex("[a-z][a-z0-9-]{0,31}"))) { "Invalid agent name." }
        val name = parent + simple
        check(name !in members) { "Agent already exists. Use send_message to continue it." }
        val nextDepth = actor.scope.depth + 1
        check(nextDepth <= depth && members.size <= 256) { "Agent tree limit reached." }
        val scope = AgentScope(UUID.randomUUID().toString(), lead.scope.workspace,
            if (workflow) "workflow" else if (team) "team" else "subagent", name, nextDepth)
        val record = JSONObject().put("id", scope.session).put("name", name).put("role", scope.role)
            .put("depth", scope.depth).put("createdAt", System.currentTimeMillis()).put("parent", actor.name)
            .put("description", description).put("provider", provider).put("model", route(args)).put("effort", args.opt("reasoning_effort"))
            .put("readOnly", actor.record.optBoolean("readOnly") || args.optString("agent_preset") == "read-only")
            .put("turns", JSONArray())
        if (workflow) record.put("runId", args.getString("runId")).put("schema", args.optJSONObject("schema"))
        val member = Member(scope, record, actor.name)
        val history = if (fork) forkHistory(checkNotNull(actor.current)) else JSONArray()
        val handle = start(member, prompt, history)
        members[name] = member
        handle
    }

    private fun forkHistory(request: JSONObject): JSONArray {
        val messages = request.getJSONArray("messages").objects().filterNot { it.optString("role") == "system" }
        // A fork inherits complete call/result pairs, never the still-open delegation call.
        val copied = JSONArray(messages)
        require(copied.toString().length <= 4_194_304) { "Fork history exceeds 4 Mi characters. Use subagent." }
        return JSONArray(copied.toString())
    }

    private fun send(actor: Member?, target: String, text: String): String = synchronized(lock) {
        active(actor?.execution)
        require(actor?.name != target && text.isNotBlank() && text.length <= 16_384) { "Expected a message to another agent." }
        check(!finishing) { "Agent group is finishing." }
        val member = directMember(target)
        if (actor?.record?.optBoolean("readOnly") == true && member !== lead) {
            require(member.record.optBoolean("readOnly")) { "A read-only worker can only message the lead or read-only workers." }
        }
        while (member.execution?.finishing == true) {
            active(actor?.execution)
            lock.wait(100)
        }
        val sender = actor?.name ?: "user"
        val message = AgentNotice("Agent $sender sent a message: $text", "agent-message", sender)
        if (member === lead || member.execution != null) enqueue(member, message)
        else {
            member.record.put("turns", journal.turns(member.name))
            try {
                start(member, message.text, previous(member))
            } catch (failure: Exception) {
                member.record.remove("turns")
                throw failure
            }
        }
        message.id
    }

    fun steer(name: String, message: String) = send(null, name, message)

    private fun previous(member: Member): JSONArray {
        val history = JSONArray()
        for (turn in member.record.getJSONArray("turns").objects().takeLast(12)) {
            val answer = turn.optString("answer")
            if (answer.isBlank()) continue
            history.put(JSONObject().put("role", "user").put("content", turn.getString("prompt")))
            history.put(JSONObject().put("role", "assistant").put("content", answer))
        }
        return history
    }

    private fun start(member: Member, prompt: String, history: JSONArray): Handle {
        check(member.execution == null && running() < limit) { "Subagent capacity reached. Wait for a result." }
        check(activations < 128) { "Agent activation limit reached." }
        val record = member.record
        check(record.optString("provider") == provider) { "Switch back to the agent's original provider or start a new agent." }
        check(record.getString("model") in models) { "The saved model is no longer available." }
        val now = System.currentTimeMillis()
        val turn = JSONObject().put("id", UUID.randomUUID().toString()).put("prompt", prompt)
            .put("tools", JSONArray()).put("notices", JSONArray()).put("createdAt", now).put("status", "running")
        val turns = record.getJSONArray("turns")
        turns.put(turn)
        while (turns.length() > 40) turns.remove(0)
        record.put("status", "running").put("updatedAt", now)
        journal.save(record)
        val execution = Execution(turn)
        member.execution = execution
        activations++
        execution.thread = thread(start = false, isDaemon = true, name = "PocketDSH-agent-" + member.name) {
            execute(member, execution, history, prompt)
        }.also { it.start() }
        return Handle(member.name, member.scope.session, execution.result)
    }

    private fun execute(member: Member, execution: Execution, history: JSONArray, prompt: String) {
        var failure: String? = null
        try {
            active(execution)
            val plugins = AgentPlugins(member.scope)
            install(member, execution, plugins)
            member.record.optJSONObject("schema")?.let(plugins::requireStructuredOutput)
            runChild(Child(plugins, history, prompt, member.record.getString("model"),
                member.record.optBoolean("readOnly"), execution.turn.getString("id"), { active(execution) },
                member.record.optString("effort").takeIf(String::isNotBlank)))
        } catch (error: Exception) {
            failure = error.message?.take(512) ?: "Subagent failed."
        } finally {
            Thread.interrupted()
            synchronized(lock) {
                val answer = execution.answer?.let { utf8Prefix(it, 65_536) }
                var status = when {
                    closed || execution.stopped -> "interrupted"
                    failure != null || answer.isNullOrEmpty() -> "failed"
                    else -> "completed"
                }
                val now = System.currentTimeMillis()
                val record = member.record
                execution.turn.put("status", status).put("answer", answer).put("error", failure).put("endedAt", now)
                record.put("status", status).put("updatedAt", now)
                try {
                    if (!closed) journal.save(record)
                } catch (_: Exception) {
                    status = "failed"
                    failure = "Agent transcript could not be saved."
                }
                record.remove("turns")
                member.current = null
                member.execution = null
                if (!member.reusable) members.remove(member.name)
                val result = Outcome(answer.takeIf { status == "completed" }, status, execution.changes)
                execution.result.complete(result)
                val recipient = members[member.parent] ?: lead
                val owner = if (recipient !== lead && recipient.execution == null) lead else recipient
                if (!closed && member.reusable) {
                    val detail = if (status != "completed") failure ?: status else
                        if (execution.lastSentToParent) "" else utf8Prefix(answer.orEmpty(), 24_576)
                    val notice = AgentNotice("Subagent " + member.name + " $status.\n" + detail,
                        "subagent-settled", member.name, changes = execution.changes)
                    if (owner.inbox.size < 256) enqueue(owner, notice)
                }
                lock.notifyAll()
            }
        }
    }

    fun interrupt(caller: String, name: String): Boolean {
        val target = synchronized(lock) {
            require(name != "lead" && (caller == "lead" || name.startsWith("$caller/"))) { "Expected a descendant." }
            val execution = members[name]?.execution ?: return false
            execution.stopped = true
            lock.notifyAll()
            execution.thread
        }
        target?.interrupt()
        target?.let(disconnect)
        return true
    }

    override fun close() {
        val workers = synchronized(lock) {
            closed = true
            lead.current = null
            lock.notifyAll()
            members.values.mapNotNull { it.execution?.thread }
        }
        workers.forEach { it.interrupt(); disconnect(it) }
        workflows?.close()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        for (worker in workers) {
            val ms = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (ms > 0 && worker != Thread.currentThread()) runCatching { worker.join(ms) }
        }
    }
}
