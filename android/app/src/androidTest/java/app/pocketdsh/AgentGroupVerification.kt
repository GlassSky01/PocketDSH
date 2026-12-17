package app.pocketdsh

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLStreamHandler
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Two children use independent model streams and queue questions. Stop one
 * during user input, complete the other, then reopen the group and resume. */
internal fun verifyAgentGroup(app: Context): String {
    val session = UUID.randomUUID().toString()
    val scope = AgentScope(session, "")
    val panel = JSONObject().put("session", session)
    val journal = AgentJournal(app, scope)
    val started = CountDownLatch(2)
    val error = AtomicReference<Throwable>()
    val rootStep = AtomicInteger()
    var resuming = false
    fun answer(text: String): String {
        val frames = mutableListOf<String>()
        fixtureText({ frames.add("data: $it\n\n"); false }, text)
        return frames.joinToString("")
    }
    fun calls(vararg tools: Pair<String, JSONObject>): String {
        val data = JSONArray(tools.mapIndexed { index, (name, args) ->
            JSONObject().put("id", UUID.randomUUID().toString()).put("index", index).put("type", "function")
                .put("function", JSONObject().put("name", name).put("arguments", args.toString()))
        })
        val choices = JSONArray().put(JSONObject().put("delta", JSONObject().put("tool_calls", data)).put("finish_reason", "tool_calls"))
        return "data: " + JSONObject().put("choices", choices) + "\n\ndata: [DONE]\n\n"
    }
    fun model(request: JSONObject): String {
        val history = request.getJSONArray("messages").objects()
        val system = history.first().getString("content")
        val names = request.getJSONArray("tools").objects().map { it.getJSONObject("function").getString("name") }
        val text = history.drop(1).toString()
        check("team_task_update" in names && "list_agents" in names && "session_send_message" !in names)
        if ("You are Agent" in system) {
            val name = if ("You are Agent alice." in system) "alice" else "bob"
            check("subagent" !in names)
            check(request.getString("model") == if (name == "alice") "second" else "first")
            if (resuming) {
                check(name == "alice" && "value for alice" in text && "follow-up" in text)
                return answer("resumed answer")
            }
            if ("Prior context" in text) check(name == "bob") else check(name == "alice")
            if (history.none { it.optString("role") == "tool" }) {
                started.countDown()
                check(started.await(10, TimeUnit.SECONDS)) { "Workers did not overlap." }
                val questions = JSONArray().put(JSONObject().put("id", "q").put("question", "Question for $name"))
                return calls("ask_user_question" to JSONObject().put("questions", questions))
            }
            check(name == "alice" && "approved reply" in text)
            if ("task-1" !in text) return calls("team_task_create" to JSONObject().put("subject", "Fixture").put("description", "Check work"))
            return answer("value for alice")
        }
        check("subagent" in names && "subagent_fork" in names)
        val n = rootStep.incrementAndGet()
        check(n < 12)
        if (resuming) {
            if (n == 1) return calls("send_message" to JSONObject().put("agent", "alice").put("message", "follow-up"))
            return if ("resumed answer" in text) answer("resumed lead") else calls("wait_agent" to JSONObject())
        }
        if (n == 1) {
            val a = JSONObject("""{"name":"alice","description":"Fresh","prompt":"inspect a","provider":"fixture","model":"second","agent_preset":"read-only"}""")
            val b = JSONObject("""{"name":"bob","description":"Forked","prompt":"inspect b"}""")
            return calls("subagent" to a, "subagent_fork" to b)
        }
        if ("value for alice" in text && "bob interrupted" in text) return answer("integrated answer")
        // End early on purpose. Native runtime must wait, deliver new input and resume.
        return answer("working")
    }
    URL.setURLStreamHandlerFactory { scheme ->
        if (scheme != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL) = object : HttpURLConnection(url) {
                private val output = ByteArrayOutputStream()
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getOutputStream() = output
                override fun getInputStream() = try {
                    check(url.host == "agents.test")
                    model(JSONObject(output.toString("UTF-8"))).byteInputStream()
                } catch (failure: Throwable) {
                    error.compareAndSet(null, failure)
                    throw failure
                }
            }
        }
    }
    fun run(): String {
        val requestId = UUID.randomUUID().toString()
        val body = """{"model":"first","messages":[{"role":"system","content":"Host"},{"role":"user","content":"Prior context"}]}"""
        val config = JSONObject("""{"mode":"team","provider":"fixture","models":["first","second"],"limit":2}""")
        val options = JSONObject().put("openAI", true).put("filePolicy", "ask").put("collaboration", config)
            .put("fileObservation", JSONObject().put("session", session).put("reply", requestId))
        StreamRequests.start(app, JSONObject().put("workspace", options).put("id", requestId)
            .put("method", "POST").put("url", "https://agents.test/chat")
            .put("body", body).put("headers", JSONObject().put("X-Fixture", "never-save")))
        val out = ByteArrayOutputStream()
        val handled = mutableSetOf<String>()
        var token = ""
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(40)
            while (System.nanoTime() < until) {
                error.get()?.let { throw it }
                val packet = StreamRequests.poll(requestId, out.size().toLong(), token)
                out.write(Base64.decode(packet.getString("chunk"), Base64.DEFAULT))
                val question = packet.optJSONObject("question")
                if (question != null) {
                    token = question.getString("token")
                    val agent = question.getString("agent")
                    check(handled.add(agent))
                    if (agent == "bob") {
                        var attempted = false
                        val duplicate = runCatching {
                            AgentRuns.attach(journal.scope) {
                                attempted = true
                                error("Must not open a second journal while a group is active")
                            }
                        }
                        check(!attempted && duplicate.isFailure)
                        check(AgentRuns.handle(app, "agents.interrupt", panel.put("name", "bob")) == true)
                    } else {
                        check(agent == "alice")
                        val answer = JSONObject().put("id", "q").put("custom", "approved reply").put("selected", JSONArray())
                        StreamRequests.answer(JSONObject().put("id", requestId).put("token", token).put("answers", JSONArray().put(answer)))
                    }
                }
                if (packet.getBoolean("done")) {
                    error.get()?.let { throw it }
                    if (!resuming) check(handled == setOf("alice", "bob")) { "Missing questions $handled " + out.toString("UTF-8").takeLast(500) }
                    return out.toString("UTF-8")
                }
                Thread.sleep(30)
            }
            error("Group timeout: " + out.toString("UTF-8").takeLast(1000))
        } finally {
            StreamRequests.release(requestId)
            File(File(app.filesDir, "workspace-runs"), "$requestId.jsonl").delete()
        }
    }
    try {
        val first = run()
        check("integrated answer" in first && "subagent-settled" in first) { first.takeLast(1000) }
        val records = journal.records()
        check(records.single { it.getString("name") == "bob" }.optString("status") == "interrupted")
        check("never-save" !in records.toString())
        check(journal.tasks().length() == 1)
        check(journal.snapshot(false, "alice").getJSONArray("agents").length() == 2)
        rootStep.set(0)
        resuming = true
        val second = run()
        check("resumed lead" in second) { second.takeLast(1000) }
        check(journal.records().single { it.getString("name") == "alice" }.getJSONArray("turns").length() == 2)
        check(AgentJournal(app, AgentScope(session, "different")).records().isEmpty())
        val other = JSONObject("""{"provider":"other","models":["first","second"]}""")
        AgentGroup(journal, other, "first", {}, {}) { error("Unexpected request to another provider") }.use { group ->
            val failure = runCatching { group.steer("alice", "Do not forward history") }.exceptionOrNull()
            check(failure?.message?.contains("provider") == true)
        }
    } finally {
        AgentRuns.clear(app, session)
    }
    return "PASS: parallel native subagents, model selection, context fork, question queue, targeted interruption, join and continuation.\n"
}
