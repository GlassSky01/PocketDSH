package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Only processes launched here can be controlled. Session IDs never come from tool arguments. */
internal object ShellJobs {
    private val jobs = linkedMapOf<String, Job>()
    val controls = setOf("job_list", "job_output", "job_kill")
    @Volatile var onFinished: (() -> Unit)? = null

    fun declarations(openAI: Boolean, cwd: String) = listOf(
        toolDeclaration(openAI, "android_shell",
            "Run an approved noninteractive Android /system/bin/sh command. Foreground retains cd and exports until reset or idle expiry, timeout 300s. " +
            "Current directory: " + JSONObject.quote(cwd) + ". Use file tools for SAF and ~/.dsh. " +
            "Use run_in_background instead of & for a separate shell in the current directory without foreground exports. " +
            "Track every job id. Completion notices arrive at the next step. Do independent work instead of polling. " +
            "Collect relevant jobs before answering and cancel unnecessary ones.",
            JSONObject("""{"type":"object","additionalProperties":false,"required":["command"],"properties":{
                "command":{"type":"string"},"run_in_background":{"type":"boolean","description":"Return a job id immediately. Maximum runtime 30 minutes."}}}""")),
        toolDeclaration(openAI, "job_list", "List running and finished background jobs in this conversation.",
            JSONObject("""{"type":"object","properties":{},"additionalProperties":false}""")),
        toolDeclaration(openAI, "job_output", "Read new output since the last read. Wait only if blocked. A wait timeout leaves the job running.",
            JSONObject("""{"type":"object","additionalProperties":false,"required":["job_id"],"properties":{
                "job_id":{"type":"string"},"wait":{"type":"boolean","default":false},
                "timeout_ms":{"type":"number","description":"Wait in milliseconds, default 30000, capped at 600000."}}}""")),
        toolDeclaration(openAI, "job_kill", "Request cancellation of a running background job in this conversation.",
            JSONObject("""{"type":"object","additionalProperties":false,"required":["job_id"],"properties":{
                "job_id":{"type":"string"},"reason":{"type":"string"}}}""")),
    )

    @Synchronized fun running() = jobs.values.any { it.live }

    @Synchronized fun reset(session: String?) {
        jobs.entries.removeAll { (_, job) ->
            if (session != null && job.owner != session) false else {
                job.stop(null)
                true
            }
        }
    }

    @Synchronized fun start(owner: String, executable: String, directory: File, command: String, reply: String): String {
        check(jobs.values.count { it.live } < 4) { "Four jobs already running. Collect or stop one first." }
        if (jobs.size >= 32) jobs.remove(jobs.values.first { !it.live }.id)
        val child = ProcessBuilder(executable, "-c", command).directory(directory)
            .apply { environment().remove("ENV"); environment().remove("BASH_ENV") }.start()
        val job = Job(owner, command, child, reply)
        jobs[job.id] = job
        try {
            child.outputStream.close()
            job.launch()
        } catch (error: Throwable) {
            jobs.remove(job.id)
            child.destroyForcibly()
            throw error
        }
        return "Started background job " + job.id
    }

    @Synchronized private fun owned(session: String) = jobs.values.filter { it.owner == session }
    @Synchronized fun snapshot() = JSONArray().also { rows ->
        jobs.values.forEach { rows.put(it.row()) }
    }

    @Synchronized fun inspect(session: String, id: String): JSONObject =
        jobs[id]?.takeIf { it.owner == session }?.inspect() ?: error("Unknown background job.")

    @Synchronized fun claim(session: String, id: String): Boolean =
        jobs[id]?.takeIf { it.owner == session }?.claim() == true

    fun notices(session: String, replies: Set<String>? = null) = owned(session)
        .filter { replies == null || it.reply in replies }.mapNotNull { it.notice() }

    fun call(session: String, name: String, args: JSONObject, active: () -> Unit): String {
        active()
        val mine = owned(session)
        if (name == "job_list") return mine.joinToString("\n") { it.summary() }.ifEmpty { "(no background jobs)" }
        val id = args.get("job_id") as String
        val job = mine.find { it.id == id } ?: error("Unknown background job.")
        if (name == "job_kill") return job.stop(if (args.has("reason")) args.get("reason") as String else null)
        require(name == "job_output")
        val ms = if (args.has("timeout_ms")) (args.get("timeout_ms") as Number).toDouble() else 30_000.0
        require(ms.isFinite() && ms > 0) { "timeout_ms must be positive." }
        if (args.has("wait") && args.get("wait") as Boolean) {
            val end = System.nanoTime() + (ms.coerceAtMost(600_000.0) * 1e6).toLong()
            while (job.live) {
                active()
                val left = end - System.nanoTime()
                if (left <= 0 || job.done.await(minOf(left, 100_000_000L), TimeUnit.NANOSECONDS)) break
            }
        }
        active()
        return job.read()
    }

    private class Job(val owner: String, val command: String, val child: Process, val reply: String) {
        val label = command.trim().lineSequence().first().take(160)
        private val startedAt = System.currentTimeMillis()
        private var finishedAt: Long? = null
        private val retained = StringBuilder()
        private var gap = false
        private var revision = 0L
        private var claimed = false

        @Synchronized fun row() = JSONObject().put("session", owner).put("reply", reply)
            .put("id", id).put("label", label).put("status", status).put("detail", detail)
            .put("startedAt", startedAt).put("finishedAt", finishedAt)
            .put("revision", revision).put("pending", pending && !claimed)

        @Synchronized fun inspect() = JSONObject().put("command", command).put("output", retained.toString())
            .put("gap", gap).put("revision", revision)

        // Reserve one automatic turn. Only model delivery or job_output consumes the notice.
        @Synchronized fun claim(): Boolean {
            if (!pending || claimed) return false
            claimed = true
            return true
        }

        val id = UUID.randomUUID().toString()
        val done = CountDownLatch(1)
        val live get() = done.count > 0
        private var status = "running"
        private var detail = ""
        private var pending = false
        private val stdout = StringBuilder()
        private val stderr = StringBuilder()
        private var dropped = false

        private fun pump(input: InputStream, target: StringBuilder) = thread(isDaemon = true, name = "job-stream") {
            try {
                input.bufferedReader().use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        synchronized(this@Job) {
                            if (!live) return@thread
                            // The panel observes a separate tail and never advances the model cursor.
                            retained.append(buffer, 0, n)
                            revision++
                            if (retained.length > 65536) {
                                retained.delete(0, retained.length - 61440)
                                if (retained.first().isLowSurrogate()) retained.deleteCharAt(0)
                                gap = true
                            }
                            target.append(buffer, 0, n)
                            if (target.length > 131072) {
                                target.delete(0, target.length - 114688)
                                dropped = true
                            }
                        }
                    }
                }
            } catch (_: java.io.IOException) {
                synchronized(this@Job) { dropped = true }
            }
        }

        fun launch() = thread(isDaemon = true, name = "job-$id") {
            var result = "failed"
            var reason = "process error"
            try {
                val out = pump(child.inputStream, stdout)
                val err = pump(child.errorStream, stderr)
                if (child.waitFor(30, TimeUnit.MINUTES)) {
                    val code = child.exitValue()
                    if (code == 0) result = "completed"
                    reason = "exit code $code"
                } else {
                    child.destroyForcibly()
                    reason = "runtime limit exceeded"
                }
                out.join(1000)
                err.join(1000)
                if (out.isAlive || err.isAlive) synchronized(this@Job) { dropped = true }
            } finally {
                if (child.isAlive) child.destroyForcibly()
                synchronized(this@Job) {
                    if (status == "stopping") status = "killed" else {
                        status = result
                        detail = reason
                        pending = true
                    }
                    finishedAt = System.currentTimeMillis()
                    done.countDown()
                }
                onFinished?.invoke()
            }
        }

        private fun line() = "[status: $status" + (if (detail.isBlank()) "" else ", $detail") + "]"
        @Synchronized fun summary() = "$id [android_shell] $status — $label"
        @Synchronized fun stop(reason: String?): String {
            if (!live) return "job $id had already finished " + line()
            status = "stopping"
            detail = reason.orEmpty().take(160).replace('\n', ' ').replace('\r', ' ')
            child.destroyForcibly()
            return "requested cancellation of job $id"
        }

        private fun body() = buildString {
            append(stdout)
            if (stderr.isNotEmpty()) {
                if (isNotEmpty() && last() != '\n') append('\n')
                append("[stderr]\n").append(stderr)
            }
            if (dropped) append("\n[some output was dropped from memory; full output: (unavailable)]")
        }.removeSuffix("\n")

        private fun consume() {
            pending = false
            stdout.clear()
            stderr.clear()
            dropped = false
        }

        @Synchronized fun read(): String {
            val text = body().ifEmpty { "(no new output)" }
            consume()
            return text + "\n" + line()
        }

        @Synchronized fun notice(): String? {
            if (!pending) return null
            pending = false
            val head = "background job $id (android_shell: $label) finished " + line()
            if (!dropped && stdout.length + stderr.length <= 2048) {
                val output = body()
                val notice = head + if (output.isEmpty()) ". No new output." else ". Output:\n$output"
                if (notice.toByteArray().size <= 2048) {
                    consume()
                    return notice
                }
            }
            return "$head. Read its output with job_output."
        }
    }
}
