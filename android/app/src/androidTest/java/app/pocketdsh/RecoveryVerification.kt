package app.pocketdsh

import android.app.Instrumentation
import android.app.NotificationManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLStreamHandler
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Run seed and restore in separate instrumentation processes. Uses no model key. */
internal class RecoveryVerification(private val test: Instrumentation) {
    private val context = test.targetContext
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val prefix = "test-recovery-"
    private val sessions = listOf("approval", "question").map { prefix + it }
    private val ids = sessions.map { UUID.randomUUID().toString() }
    private val directory = File(context.noBackupFilesDir, "run-checkpoints")

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(command)).use {
            it.bufferedReader().readText()
        }
    }

    private fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 30_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) { "Timeout: $label" }
            SystemClock.sleep(60)
        }
    }

    private fun checkpoints() = (StreamRequests.checkpoint(context, "checkpoint.list", JSONObject()) as JSONArray)
        .objects().filter { it.getString("session") in sessions }

    private class Fixture(url: URL) : HttpURLConnection(url) {
        private val body = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getOutputStream() = body
        override fun getResponseCode() = 200
        override fun getContentType() = "text/event-stream"
        override fun getInputStream(): ByteArrayInputStream {
            val messages = JSONObject(body.toString("UTF-8")).getJSONArray("messages")
            fun event(data: JSONObject) = "data: " + JSONObject().put("choices", JSONArray().put(data)) + "\n\n"
            fun delta(data: JSONObject) = event(JSONObject().put("delta", data))
            fun finish(reason: String) = event(JSONObject().put("finish_reason", reason)) + "data: [DONE]\n\n"
            if (messages.objects().any { it.optString("role") == "tool" }) {
                return ByteArrayInputStream((delta(JSONObject().put("content", "test completed")) + finish("stop")).toByteArray())
            }
            val approval = url.path.endsWith("approval")
            val name = if (approval) "create_goal" else "ask_user_question"
            val args = if (approval) JSONObject().put("objective", "fixture approval") else
                JSONObject().put("questions", JSONArray().put(JSONObject().put("id", "q").put("question", "fixture question")))
            val function = JSONObject().put("name", name).put("arguments", args.toString())
            val tool = JSONObject().put("index", 0).put("function", function).put("id", "fixture-id").put("type", "function")
            return ByteArrayInputStream((delta(JSONObject().put("content", "测试中文")) +
                delta(JSONObject().put("tool_calls", JSONArray().put(tool))) + finish("tool_calls")).toByteArray())
        }
    }

    private fun start() {
        check(notifications.areNotificationsEnabled()) { "Grant POST_NOTIFICATIONS to the test app." }
        URL.setURLStreamHandlerFactory { protocol ->
            if (protocol != "https") null else object : URLStreamHandler() {
                override fun openConnection(url: URL) = Fixture(url)
            }
        }
        // Only remove stale data for this instrumentation fixture.
        checkpoints().forEach { StreamRequests.checkpoint(context, "checkpoint.ack", it) }
        for ((index, session) in sessions.withIndex()) {
            val options = JSONObject().put("openAI", true).put("filePolicy", "ask").put("checkpoint", true)
                .put("runId", "test-attempt")
                .put("fileObservation", JSONObject().put("session", session).put("reply", "reply"))
            val message = JSONObject().put("role", "user").put("content", "Ask for fixture input")
            val input = JSONObject().put("messages", JSONArray().put(message)).put("model", "local-fixture")
            StreamRequests.start(context, JSONObject().put("id", ids[index]).put("workspace", options)
                .put("url", "https://recovery.pocketdsh.test/$session").put("foreground", true)
                .put("method", "POST").put("headers", JSONObject().put("X-Test", "never-save-this-header"))
                .put("body", input.toString()))
        }
        await("two pending operations") {
            ids.all { StreamRequests.poll(it, 0).has("question") } &&
                notifications.activeNotifications.count { it.id == 103 && it.tag in ids } == 2
        }
        check(checkpoints().map { it.getString("request") }.toSet() == ids.toSet())
        for ((index, id) in ids.withIndex()) {
            val entry = checkpoints().single { it.getString("request") == id }
            val question = StreamRequests.poll(id, 0).getJSONObject("question")
            check(question.has("approval") == (index == 0))
            check(StreamRequests.waitingSession(id) == sessions[index])
            check(StreamRequests.poll(id, 0, question.getString("token")).getBoolean("waiting"))
            check(runCatching { StreamRequests.checkpoint(context, "checkpoint.ack", entry) }.isFailure)
            check(runCatching { StreamRequests.decide(JSONObject().put("id", id).put("token", "old").put("allow", true)) }.isFailure)
            val log = RunCheckpoint.file(directory, sessions[index], "reply", true, "test-attempt").readText()
            check("pocketdsh_tool" in log && "never-save-this-header" !in log && question.getString("token") !in log)
        }
    }

    fun run(mode: String): String {
        if (mode == "restore") {
            TransactionRecoveryFixture(context).restore()
            val logs = checkpoints()
            check(logs.size == 2)
            for (entry in logs) {
                check(!entry.has("request") && entry.getString("runId") == "test-attempt")
                val page = StreamRequests.checkpoint(context, "checkpoint.read", entry.put("offset", 0)) as JSONObject
                val bytes = Base64.getDecoder().decode(page.getString("chunk"))
                val log = bytes.toString(Charsets.UTF_8)
                check("pocketdsh_tool" in log && "pocketdsh_result" !in log && "never-save-this-header" !in log)
                check("create_goal" in log || "ask_user_question" in log)
                StreamRequests.checkpoint(context, "checkpoint.ack", entry)
            }
            check(checkpoints().isEmpty())
            check(notifications.activeNotifications.none { it.id == 103 })
            return "PASS: file rollback preserved external changes and both interrupted checkpoints survived without live decisions.\n"
        }
        start()
        if (mode == "seed") {
            TransactionRecoveryFixture(context).begin()
            return "PASS: suspended multi-file write, approval and question persisted with private notifications.\n"
        }
        check(mode == "notifications")
        val release = CountDownLatch(1)
        try {
            shell("input keyevent 223")
            await("screen off") { !power.isInteractive }
            val job = ShellJobs.startSandbox(sessions[0], "fixture", "reply") { active ->
                while (!release.await(50, TimeUnit.MILLISECONDS)) active()
                WorkspaceMcp.Result("background result")
            }.substringAfterLast(' ')
            val decisions = ids.map { StreamRequests.poll(it, 0).getJSONObject("question").getString("token") }
            StreamRequests.decide(JSONObject().put("id", ids[0]).put("allow", false).put("token", decisions[0]))
            StreamRequests.answer(JSONObject().put("id", ids[1]).put("token", decisions[1])
                .put("answers", JSONArray().put(JSONObject().put("id", "q").put("selected", JSONArray()))))
            await("locked model completion") { ids.all { StreamRequests.poll(it, 0).getBoolean("done") } }
            await("input notifications cleared") {
                val active = notifications.activeNotifications
                active.none { it.id == 103 } && active.any { it.id == 102 } && active.any { it.id == 101 }
            }
            check(ids.all { StreamRequests.waitingSession(it) == null })
            release.countDown()
            await("background completion") { notifications.activeNotifications.any { it.id == 104 } }
            check(!power.isInteractive)
            check(ShellJobs.inspect(sessions[0], job).getString("output") == "background result")
            check(ShellJobs.claim(sessions[0], job) && !ShellJobs.claim(sessions[0], job))
            return "PASS: locked approval, answer, background completion, notification and exactly-once wake claim.\n"
        } finally {
            release.countDown()
            shell("input keyevent 224")
            shell("wm dismiss-keyguard")
            ids.forEach { StreamRequests.release(it); File(context.filesDir, "workspace-runs/$it.jsonl").delete() }
            ShellJobs.reset(sessions[0])
            checkpoints().forEach { StreamRequests.checkpoint(context, "checkpoint.ack", it) }
        }
    }
}
