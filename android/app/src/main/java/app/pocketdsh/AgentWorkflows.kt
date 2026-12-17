package app.pocketdsh

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Workflow scripts live in a disposable QuickJS VM. The only broker verb
 * can start bounded children and collect their completed outputs. */
internal class AgentWorkflows(
    private val app: Context,
    private val journal: AgentJournal,
    private val active: () -> Unit,
    private val startChild: (JSONObject) -> AgentGroup.Handle?,
    private val stopChild: (String) -> Unit,
    private val settled: (AgentNotice?) -> Unit,
) : AutoCloseable {
    private val current = AtomicReference<Run?>()
    private val jobs = linkedMapOf<String, Run>()
    val running get() = current.get() != null

    private val schema = parameters("script!" to "string Async JavaScript body ending with return.",
        "meta!" to "object", "args" to "object", "run_in_background" to "boolean").apply {
        val meta = parameters("name!" to "string Short kebab-case name.", "description!" to "string",
            "whenToUse" to "string", "phases" to "object[]").put("additionalProperties", true)
        meta.getJSONObject("properties").getJSONObject("phases").put("items",
            parameters("title!" to "string", "detail" to "string", "provider" to "string", "model" to "string")
                .put("additionalProperties", true))
        getJSONObject("properties").put("meta", meta)
    }

    fun install(plugins: AgentPlugins) {
        plugins.workflows = this
        plugins.prompt("workflow", "Reserve workflow for an explicit request to run a workflow or orchestrate many agents. " +
            "Use subagent directly for one or two delegations.")
        plugins.register("workflow", "Orchestrate independent child agents with an async JavaScript function body. " +
            "Return a JSON value. No host files, network, timers or Node APIs. args holds the supplied JSON input. " +
            "await agent(prompt, {label?, phase?, provider?, model?, schema?}) returns text, a validated object " +
            "if schema is set, or null on child failure. Object-root JSON Schema supports type, properties, required, " +
            "additionalProperties, items, enum, const, oneOf. Up to 64 children. " +
            "await pipeline(items, ...stages) runs stages (prev,item,index) independently per item, starting with prev=item. " +
            "await parallel(thunks) runs zero-argument functions and joins all. A stage or thunk exception yields null " +
            "for that item. Hook misuse stops the workflow. phase(title) and log(text) report progress. " +
            "run_in_background returns a job id for job_output and job_kill. One workflow at a time.", schema) { args ->
            ToolSchema.checkValue(schema, args)
            require(args.toString().length <= 262_144 && args.getString("script").length in 1..65_536)
            val meta = args.getJSONObject("meta")
            require(meta.getString("name").matches(Regex("[a-z0-9]+(-[a-z0-9]+)*")) &&
                meta.getString("name").length <= 80 && meta.getString("description").trim().length in 1..1024) {
                "Expected a short kebab-case workflow name and description."
            }
            start(args)
        }
    }

    private fun start(args: JSONObject): String {
        active()
        val run = Run(args)
        check(current.compareAndSet(null, run)) { "Another workflow is active." }
        try {
            if (run.background) synchronized(jobs) {
                while (jobs.size >= 16) jobs.remove(jobs.keys.first())
                jobs[run.jobId] = run
            }
            run.start()
        } catch (error: Throwable) {
            current.compareAndSet(run, null)
            synchronized(jobs) { jobs.remove(run.jobId) }
            throw error
        }
        if (run.background) return JSONObject().put("kind", "background").put("runId", run.id)
            .put("jobId", run.jobId).toString()
        try {
            while (!run.done.await(100, TimeUnit.MILLISECONDS)) active()
            active()
            return checkNotNull(run.value) { run.error ?: "Workflow did not complete." }
        } finally {
            if (run.done.count != 0L) run.stop()
        }
    }

    fun cancel(id: String) = current.get()?.takeIf { it.id == id }?.stop() == true

    fun control(name: String, args: JSONObject): String? {
        if (name == "job_list") return synchronized(jobs) {
            jobs.values.joinToString("\n") { it.summary() }.ifEmpty { null }
        }
        val id = args.optString("job_id")
        if (!id.startsWith("wf-")) return null
        val job = synchronized(jobs) { jobs[id] } ?: error("Unknown workflow job.")
        if (name == "job_kill") return if (job.stop()) "Cancellation requested." else "Workflow already stopped."
        require(name == "job_output")
        if (args.optBoolean("wait")) {
            val budget = args.optLong("timeout_ms", 30_000).also { require(it > 0) }.coerceAtMost(600_000)
            val deadline = SystemClock.elapsedRealtime() + budget
            while (SystemClock.elapsedRealtime() < deadline && !job.done.await(100, TimeUnit.MILLISECONDS)) active()
        }
        return job.output()
    }

    override fun close() {
        val job = current.get() ?: return
        job.stop()
        if (Thread.currentThread() !== job.worker) runCatching { job.done.await(3000, TimeUnit.MILLISECONDS) }
    }

    private data class Entry(val id: Int, val args: JSONObject, var child: AgentGroup.Handle? = null)

    private inner class Run(val args: JSONObject) {
        val id = UUID.randomUUID().toString()
        val jobId = "wf-$id"
        val background = args.optBoolean("run_in_background")
        val done = CountDownLatch(1)
        private val meta = args.getJSONObject("meta")
        private val name = meta.getString("name")
        private val logs = ArrayDeque<String>()
        private val changes = JSONArray()
        private val queue = ArrayDeque<Entry>()
        private val inFlight = linkedMapOf<Int, Entry>()
        private val deadline = SystemClock.elapsedRealtime() + 1_800_000L
        private val record = JSONObject().put("id", id).put("name", name).put("description", meta.getString("description"))
            .put("createdAt", System.currentTimeMillis()).put("background", background)
        private var sequence = 0
        private var count = 0
        private var consumed = 0
        private var lines = 0
        @Volatile private var status = "running"
        @Volatile private var stopped = false
        @Volatile var value: String? = null
            private set
        @Volatile var error: String? = null
            private set
        val worker = thread(start = false, isDaemon = true, name = "PocketDSH-workflow-$name") { execute() }

        fun start() {
            save()
            worker.start()
        }

        @Synchronized fun stop(): Boolean {
            if (status != "running" || stopped) return false
            stopped = true
            worker.interrupt()
            return true
        }

        fun summary() = "$jobId: workflow $name ($status)"

        @Synchronized fun output(): String {
            val unread = logs.takeLast(minOf(logs.size, lines - consumed))
            consumed = lines
            return (listOf(summary()) + unread + listOfNotNull(value, error)).joinToString("\n")
        }

        @Synchronized private fun log(message: String) {
            logs.addLast(utf8Prefix(message, 1024))
            lines++
            while (logs.size > 96 || logs.sumOf { it.length } > 24_576) logs.removeFirst()
        }

        private fun save() {
            record.put("status", status).put("logs", JSONArray(logs.toList())).put("agentsStarted", count)
                .put("error", error)
            journal.saveWorkflow(record)
        }

        private fun checkActive() {
            active()
            check(!stopped && !Thread.currentThread().isInterrupted) { "Workflow interrupted." }
            if (SystemClock.elapsedRealtime() > deadline) throw ToolTimeoutError(1_800_000L)
        }

        private fun entry(start: JSONObject): Entry {
            val ticket = start.getInt("id")
            require(ticket == ++sequence && ticket <= 64) { "Workflow child limit exceeded." }
            val prompt = start.getString("prompt")
            require(prompt.isNotBlank() && prompt.length <= 65_536)
            val options = start.getJSONObject("opts")
            val fields = setOf("label", "phase", "schema", "provider", "model")
            for (key in options.keys()) {
                require(key in fields) { "Unknown workflow option." }
                if (key == "schema") ToolSchema.checkDefinition(options.getJSONObject(key), strict = true)
                else require(options.get(key) is String && options.getString(key).trim().length in 1..256)
            }
            val label = options.optString("label").ifBlank { prompt.trim().lineSequence().first().take(80) }
            val title = listOfNotNull(options.optString("phase").takeIf(String::isNotBlank), label)
                .joinToString(" · ").take(256)
            val input = JSONObject().put("prompt", prompt).put("description", title)
                .put("name", "workflow-" + id.take(10) + "-" + ticket).put("runId", id)
            for (key in listOf("model", "provider", "schema")) input.put(key, options.opt(key))
            return Entry(ticket, input)
        }

        private fun submit() {
            while (queue.isNotEmpty()) {
                checkActive()
                val item = queue.first()
                val handle = startChild(item.args) ?: break
                queue.removeFirst()
                item.child = handle
                inFlight[item.id] = item
                count++
                log("#" + item.id + " " + item.args.getString("description"))
            }
        }

        private fun collect(): JSONArray {
            val replies = JSONArray()
            for (item in inFlight.values.toList()) {
                val outcome = checkNotNull(item.child).result.getNow(null) ?: continue
                inFlight.remove(item.id)
                log("#" + item.id + " " + outcome.status)
                outcome.changes.objects().take(128 - changes.length()).forEach(changes::put)
                val schema = item.args.optJSONObject("schema")
                val output: Any? = if (schema == null) outcome.text else outcome.text?.let { text ->
                    runCatching { JSONObject(text).also { ToolSchema.checkValue(schema, it) } }.getOrNull()
                }
                replies.put(JSONObject().put("id", item.id).put("value", output ?: JSONObject.NULL))
            }
            return replies
        }

        private fun broker(op: String, payload: String): JSONArray {
            checkActive()
            require(op == "workflow" && payload.length <= 524_288)
            val batch = JSONObject(payload)
            val events = batch.getJSONArray("logs")
            require(events.length() <= 256)
            for (i in 0 until events.length()) log(events.getString(i))
            val calls = batch.getJSONArray("starts").objects().map(::entry)
            queue.addAll(calls)
            if (batch.getBoolean("done")) {
                check(queue.isEmpty() && inFlight.isEmpty())
                return JSONArray()
            }
            check(queue.isNotEmpty() || inFlight.isNotEmpty()) { "Empty workflow request." }
            submit()
            save()
            while (true) {
                checkActive()
                val replies = collect()
                val before = count
                submit()
                if (before != count || replies.length() > 0) save()
                if (replies.length() > 0) return replies
                Thread.sleep(60)
            }
        }

        private fun execute() {
            try {
                checkActive()
                val source = JSONObject().put("script", args.getString("script")).put("args", args.optJSONObject("args"))
                val output = ScriptWorker(app, ::checkActive).execute(JSONObject().put("workflow", source), ::broker)
                checkActive()
                check(inFlight.isEmpty() && queue.isEmpty())
                record.put("result", utf8Prefix(output.optString("result", "null"), 16_384))
                value = if (background) output.toString() else JSONObject().put("kind", "foreground").put("runId", id)
                    .put("agentsStarted", count).put("result", output.get("result")).toString()
            } catch (failure: Throwable) {
                error = failure.message?.take(1024) ?: "Workflow failed."
            } finally {
                Thread.interrupted()
                try {
                    for (entry in inFlight.values) entry.child?.let { runCatching { stopChild(it.name) } }
                    // An interrupted child may already have completed a file
                    // operation. Preserve that change in the lead's notice.
                    val until = SystemClock.elapsedRealtime() + 2_000L
                    while (inFlight.isNotEmpty() && SystemClock.elapsedRealtime() < until) {
                        collect()
                        if (inFlight.isNotEmpty()) runCatching { Thread.sleep(30) }
                    }
                    synchronized(this) {
                        status = when {
                            stopped -> "interrupted"
                            error != null -> "failed"
                            else -> "completed"
                        }
                        if (stopped) {
                            value = null
                            error = "Workflow interrupted."
                        }
                    }
                    record.put("endedAt", System.currentTimeMillis())
                    try { save() } catch (_: Exception) {
                        value = null
                        status = "failed"
                        error = "Cannot save workflow record."
                    }
                    val detail = if (background) utf8Prefix(value ?: error.orEmpty(), 65_536) else ""
                    val notice = if (background || changes.length() > 0) AgentNotice(
                        "Workflow $name $status ($jobId).\n$detail", "workflow-notice", name, changes = changes) else null
                    settled(notice)
                } finally {
                    current.compareAndSet(this, null)
                    done.countDown()
                }
            }
        }
    }
}
