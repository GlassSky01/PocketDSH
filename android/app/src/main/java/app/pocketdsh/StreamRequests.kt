package app.pocketdsh

import android.content.Context
import android.content.Intent
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal object StreamRequests {
    private val jobs = ConcurrentHashMap<String, Job>()

    fun start(context: Context, request: JSONObject): JSONObject {
        val id = request.getString("id")
        require(id.matches(Regex("^[a-f0-9-]{36}$"))) { "Invalid request ID" }
        val uri = URI(request.getString("url"))
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.host != "appassets.androidplatform.net") {
            "Android model endpoints must use HTTPS"
        }
        val method = request.getString("method").uppercase(Locale.ROOT)
        require(method in setOf("GET", "POST", "DELETE")) { "Unsupported request method" }
        val directory = File(context.cacheDir, "model-streams").apply { mkdirs() }
        val file = File.createTempFile("stream-", ".bin", directory)
        val workspace = request.optJSONObject("workspace")?.let {
            val root = WorkspaceFiles.storage(context, it.getString("id"))
            val logs = File(context.filesDir, "workspace-runs").apply { mkdirs() }
            WorkspaceRun(root, File(logs, "$id.jsonl"), it.getBoolean("openAI"))
        }
        val job = Job(uri, method, request.getJSONObject("headers"), request.optString("body"), file, workspace)
        if (jobs.putIfAbsent(id, job) != null) {
            job.close()
            error("Request already exists")
        }
        try {
            if (request.optBoolean("foreground")) {
                context.startForegroundService(Intent(context, StreamService::class.java).putExtra("id", id))
            } else {
                Thread({ run(id) }, "PocketDSH request").start()
            }
        } catch (error: Exception) {
            release(id)
            throw error
        }
        return JSONObject()
    }

    fun run(id: String): Boolean = jobs[id]?.run() == true

    fun release(id: String): JSONObject {
        jobs.remove(id)?.close()
        return JSONObject()
    }

    fun poll(id: String, offset: Long): JSONObject =
        jobs[id]?.poll(offset) ?: error("Request has ended")

    fun fail(id: String, message: String) {
        jobs[id]?.fail(message)
    }

    private data class WorkspaceRun(val storage: WorkspaceStorage, val journal: File, val openAI: Boolean)

    private class Job(
        val uri: URI,
        val method: String,
        val headers: JSONObject,
        val body: String,
        val file: File,
        val workspace: WorkspaceRun?,
    ) {
        @Volatile private var connection: HttpURLConnection? = null
        @Volatile private var response: JSONObject? = null
        @Volatile private var received = 0L
        @Volatile private var finished = false
        @Volatile private var failure: String? = null
        @Volatile private var closed = false

        fun run(): Boolean {
            if (closed) return false
            try {
                if (workspace != null) {
                    val answer = WorkspaceAgent(workspace.storage, workspace.journal, workspace.openAI, ::ensureActive, ::exchange).run(body)
                    if (closed) return false
                    val bytes = answer.body.toByteArray(Charsets.UTF_8)
                    file.writeBytes(bytes)
                    received = bytes.size.toLong()
                    response = responseInfo(answer.status, answer.contentType)
                    return answer.status in 200..299
                }
                val current = connect(body)
                val status = current.responseCode
                require(status !in 300..399 && status != 101) { "Redirected API requests are not followed" }
                response = responseInfo(status, current.contentType.orEmpty())
                val stream = if (status >= 400) current.errorStream else current.inputStream
                stream?.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(8192)
                        while (!closed) {
                            val size = input.read(buffer)
                            if (size < 0) break
                            output.write(buffer, 0, size)
                            received += size
                        }
                    }
                }
                return !closed && status in 200..299
            } catch (_: Exception) {
                if (!closed && failure == null) failure = "Android could not complete the request."
                return false
            } finally {
                connection?.disconnect()
                connection = null
                finished = true
                if (closed) file.delete()
            }
        }

        private fun responseInfo(status: Int, contentType: String): JSONObject =
            JSONObject().put("status", status).put("contentType", contentType)

        private fun connect(payload: String): HttpURLConnection {
            ensureActive()
            val current = uri.toURL().openConnection() as HttpURLConnection
            connection = current
            ensureActive()
            current.requestMethod = method
            current.instanceFollowRedirects = false
            current.connectTimeout = 30_000
            current.readTimeout = 300_000
            for (name in headers.keys()) current.setRequestProperty(name, headers.getString(name))
            if (workspace != null) current.setRequestProperty("Accept", "application/json")
            if (method == "POST") {
                val bytes = payload.toByteArray(Charsets.UTF_8)
                current.doOutput = true
                current.setFixedLengthStreamingMode(bytes.size)
                current.outputStream.use { it.write(bytes) }
            }
            return current
        }

        private fun ensureActive() {
            check(!closed && failure == null) { "Request cancelled" }
        }

        private fun exchange(payload: String): WorkspaceAgent.AgentResponse {
            val current = connect(payload)
            try {
                val status = current.responseCode
                require(status !in 300..399 && status != 101) { "Redirected API requests are not followed" }
                val stream = if (status >= 400) current.errorStream else current.inputStream
                val body = stream?.use { input ->
                    val raw = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        check(!closed && failure == null) { "Request cancelled" }
                        val size = input.read(buffer)
                        if (size < 0) break
                        check(raw.size() + size <= 8 * 1024 * 1024) { "Model response was too large" }
                        raw.write(buffer, 0, size)
                    }
                    raw.toString(Charsets.UTF_8.name())
                }.orEmpty()
                return WorkspaceAgent.AgentResponse(status, current.contentType.orEmpty(), body)
            } finally {
                current.disconnect()
                connection = null
            }
        }

        @Synchronized
        fun poll(offset: Long): JSONObject {
            require(offset in 0..received) { "Invalid stream offset" }
            failure?.let { error(it) }
            val count = minOf(32_768L, received - offset).toInt()
            val bytes = ByteArray(count)
            if (count > 0) {
                RandomAccessFile(file, "r").use {
                    it.seek(offset)
                    it.readFully(bytes)
                }
            }
            return JSONObject().apply {
                put("response", response)
                put("chunk", Base64.encodeToString(bytes, Base64.NO_WRAP))
                put("done", finished && offset + count == received)
            }
        }

        @Synchronized
        fun close() {
            closed = true
            connection?.disconnect()
            file.delete()
        }

        fun fail(message: String) {
            failure = message
            connection?.disconnect()
            finished = true
        }
    }
}
