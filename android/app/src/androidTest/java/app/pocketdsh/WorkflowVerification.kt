package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A real offline WebView/QuickJS workflow with a scripted model transport.
 * Exercise nested plugin workers, structured output, limits and interruption. */
internal fun verifyWorkflow(app: Context): String {
    val root = File(app.cacheDir, "workflow-" + UUID.randomUUID()).apply { check(mkdir()) }
    val scope = AgentScope("fixture", "workspace")
    val journal = AgentJournal(root, scope)
    val plugins = AgentPlugins(scope)
    val input = """{"model":"first","messages":[{"role":"system","content":"system"},{"role":"user","content":"run"}]}"""
    val options = JSONObject("""{"openAI":true,"id":"workspace","filePolicy":"ask","fileObservation":{"session":"fixture","reply":"first"}}""")
    val config = JSONObject("""{"provider":"fixture","models":["first","second"],"limit":2}""")
    val both = CountDownLatch(2)
    val blocking = CountDownLatch(1)
    val interrupted = CountDownLatch(1)
    val concurrent = AtomicInteger()
    val peak = AtomicInteger()
    val failure = AtomicReference<Throwable>()
    val group = AgentGroup(journal, config, "first", {}, {}) { child ->
        val current = concurrent.incrementAndGet()
        peak.updateAndGet { maxOf(it, current) }
        try {
            check(child.plugins.scope.role == "workflow" && !child.plugins.contains("subagent") &&
                !child.plugins.contains("workflow") && !child.plugins.contains("send_message"))
            if (child.prompt == "wait") {
                blocking.countDown()
                try { while (true) { child.active(); Thread.sleep(50) } }
                finally { interrupted.countDown() }
            }
            if (child.prompt == "bad") error("Expected child failure")
            if (child.prompt in listOf("left", "right")) {
                both.countDown()
                check(both.await(5, TimeUnit.SECONDS))
            }
            if (child.prompt == "left") {
                val extra = JSONObject().put("body", "return 3+2").put("args", JSONObject())
                    .put("context", JSONObject()).put("state", JSONObject())
                check(ScriptWorker(app, child.active).execute(JSONObject().put("plugin", extra)).getString("output") == "5")
            }
            val required = child.prompt == "structured"
            check(child.plugins.contains("structured_output") == required)
            if (required) check(child.model == "second")
            var step = 0
            val agent = WorkspaceAgent(null, null, File(root, child.reply), AgentRuns.childOptions(options, child),
                child.active, { error("Unexpected request") }, { payload, consume ->
                    if (required) {
                        check("structured_output" in payload && step < 2)
                        if (step++ == 0) fixtureTool(consume, "structured_output", JSONObject().put("value", false))
                        else {
                            check("schema" in payload)
                            fixtureTool(consume, "structured_output", JSONObject().put("value", 42))
                        }
                    } else fixtureText(consume, child.prompt.uppercase())
                    null
                }, plugins = child.plugins)
            check(agent.run(AgentRuns.childBody(input, child, true)) {} == null)
            if (required) check(step == 2)
        } catch (error: Throwable) {
            if (child.prompt !in listOf("bad", "wait")) failure.compareAndSet(null, error)
            throw error
        } finally {
            concurrent.decrementAndGet()
        }
    }
    fun spec(name: String, script: String, background: Boolean = false) = JSONObject()
        .put("meta", JSONObject().put("name", name).put("description", "Fixture"))
        .put("args", JSONObject().put("files", JSONArray(listOf("left", "right", "bad", "next"))))
        .put("script", script).put("run_in_background", background)
    try {
        group.install(plugins)
        group.enableWorkflows(app, plugins)
        val runner = checkNotNull(plugins.workflows)
        val value = JSONObject(plugins.call("workflow", spec("batch", """
            phase("inspect");
            const rows = await pipeline(args.files, (prev, file) => agent(file), x => x && x + "!");
            const item = await agent("structured", {model:"second",schema:{
              type:"object",required:["value"],properties:{value:{type:"integer"}},additionalProperties:false
            }});
            log("finished");
            return {rows,item};
        """)))
        failure.get()?.let { throw it }
        check(peak.get() == 2 && concurrent.get() == 0 && value.getInt("agentsStarted") == 5)
        val result = value.getJSONObject("result")
        check(result.getJSONArray("rows").toString() == """["LEFT!","RIGHT!",null,"NEXT!"]""") { value.toString() }
        check(result.getJSONObject("item").getInt("value") == 42)
        check(journal.workflows().single().toString().contains("finished"))
        val malformed = spec("invalid", "return agent('invalid', {schema:{type:'object',minimum:5}})")
        check(runCatching { plugins.call("workflow", malformed) }.isFailure)
        check(journal.records().size == 5)

        val background = spec("background", "log('waiting');return agent('wait')", true)
        val descriptor = JSONObject(plugins.call("workflow", background))
        val job = descriptor.getString("jobId")
        val args = JSONObject().put("job_id", job)
        check(blocking.await(12, TimeUnit.SECONDS))
        check(job in runner.control("job_list", JSONObject()).orEmpty())
        check("waiting" in runner.control("job_output", args).orEmpty())
        check(runCatching { plugins.call("workflow", background) }.isFailure)
        check("Cancellation" in runner.control("job_kill", args).orEmpty())
        check(interrupted.await(3, TimeUnit.SECONDS))
        check("interrupted" in runner.control("job_output", args.put("wait", true)).orEmpty())
        val notices = checkNotNull(plugins.hooks).beforeStep(JSONObject(input))
        check(notices.single().kind == "workflow-notice" && notices.single().text.contains("interrupted"))
        val final = spec("finish", "return await parallel([()=>agent('answer'),()=>{throw Error()}])", true)
        val id = JSONObject(plugins.call("workflow", final)).getString("jobId")
        check("ANSWER" in runner.control("job_output", args.put("job_id", id)).orEmpty())
        check(checkNotNull(plugins.hooks).beforeStep(JSONObject(input)).single().text.contains("ANSWER"))
        check(!runner.running && journal.snapshot().getJSONArray("workflows").length() == 4)
        var steps = 0
        val events = mutableListOf<String>()
        val lead = WorkspaceAgent(null, null, File(root, "lead"), options, {}, { error("Unexpected request") },
            { payload, accept ->
                val names = JSONObject(payload).getJSONArray("tools").objects().map { it.getJSONObject("function").getString("name") }
                check(names.containsAll(listOf("job_kill", "job_list", "job_output", "workflow")))
                check("android_shell" !in names && "structured_output" !in names)
                when (steps++) {
                    0 -> fixtureTool(accept, "workflow", spec("join", "return agent('received')", true))
                    1 -> fixtureTool(accept, "job_list", JSONObject())
                    else -> {
                        check(steps <= 5)
                        fixtureText(accept, if ("RECEIVED" in payload) "joined answer" else "in progress")
                    }
                }
                null
            }, plugins = plugins)
        check(lead.run(input) { events.add(it) } == null)
        check(events.any { "workflow-notice" in it && "RECEIVED" in it } && events.any { "joined answer" in it })
        val unfinished = JSONObject().put("id", "stale").put("status", "running").put("createdAt", 0)
        journal.saveWorkflow(unfinished)
        journal.restoreWorkflows()
        check(journal.workflows().first().getString("status") == "interrupted")
        failure.get()?.let { throw it }
    } finally {
        group.close()
        root.deleteRecursively()
    }
    return "PASS: offline workflows, independent stages, shared concurrency, nested plugins, structured output, background jobs and cancellation.\n"
}
