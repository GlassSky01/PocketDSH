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
        val workspace = request.optJSONObject("workspace")?.let {
            val bindings = WorkspaceFolderBindings(context)
            val storage = it.optString("id").takeIf(String::isNotEmpty)?.let { workspaceId ->
                bindings.get(workspaceId)?.takeIf { uri ->
                    context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
                }?.let { uri -> DocumentWorkspaceStorage(context.contentResolver, uri) }
            }
            val sharedStorage = it.optBoolean("sharedStorage") && SharedStorageFiles.isGranted()
            val homes = listOf(WorkspaceInstructions.DSH_HOME to "~/.dsh", WorkspaceInstructions.AGENTS_HOME to "~/.agents")
                .map { (id, label) ->
                    val uri = bindings.get(id)
                    val home = if (uri == null) null else runCatching { WorkspaceFiles.storage(context, id) }.getOrNull()
                    WorkspaceInstructions.Home(label, uri?.toString().orEmpty(), home)
                }
            if (storage == null && !sharedStorage && it.optString("globalInstructions").isBlank() &&
                (it.optJSONArray("mcpServers")?.length() ?: 0) == 0 &&
                (it.optJSONArray("outputRefs")?.length() ?: 0) == 0 &&
                homes.none { home -> home.identity.isNotEmpty() } && !it.has("instructions") &&
                !it.has("clock") && !it.has("runtimeContext")) null else {
                val logs = File(context.filesDir, "workspace-runs").apply { mkdirs() }
                WorkspaceRun(storage, sharedStorage, File(logs, "$id.jsonl"), it, homes)
            }
        }
        val directory = File(context.cacheDir, "model-streams").apply { mkdirs() }
        val file = File.createTempFile("stream-", ".bin", directory)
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

    private data class WorkspaceRun(
        val storage: WorkspaceStorage?,
        val sharedStorage: Boolean,
        val journal: File,
        val options: JSONObject,
        val homes: List<WorkspaceInstructions.Home>,
    )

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
                    return runWorkspace(workspace)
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
            } catch (error: Exception) {
                if (!closed && failure == null) {
                    val message = (error as? WorkspaceStreamError)?.message ?: "Android could not complete the request."
                    if (workspace != null && response != null) {
                        runCatching { emitFrame(JSONObject().put("error", JSONObject().put("message", message)).toString()) }
                            .onFailure { if (!closed) failure = message }
                    } else {
                        failure = message
                    }
                }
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

        private fun connect(payload: String, accept: String? = null): HttpURLConnection {
            ensureActive()
            val current = uri.toURL().openConnection() as HttpURLConnection
            connection = current
            ensureActive()
            current.requestMethod = method
            current.instanceFollowRedirects = false
            current.connectTimeout = 30_000
            current.readTimeout = 300_000
            for (name in headers.keys()) current.setRequestProperty(name, headers.getString(name))
            accept?.let { current.setRequestProperty("Accept", it) }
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

        private fun runWorkspace(run: WorkspaceRun): Boolean {
            val shared = if (run.sharedStorage) SharedStorageFiles(::ensureActive) else null
            val agent = WorkspaceAgent(run.storage, shared, run.journal, run.options, ::ensureActive, ::exchange, ::streamTurn, run.homes)
            val error = agent.run(body, ::emitFrame) ?: return !closed
            if (response == null) {
                append(error.body)
                response = responseInfo(error.status, error.contentType)
            } else {
                val details = runCatching { JSONObject(error.body).getJSONObject("error").getString("message") }.getOrNull()
                throw WorkspaceStreamError(details ?: "Model request failed (HTTP ${error.status}).")
            }
            return false
        }

        private fun emitFrame(data: String) {
            append("data: $data\n\n")
            if (response == null) response = responseInfo(200, "text/event-stream")
        }

        private fun append(text: String) {
            ensureActive()
            val bytes = text.toByteArray(Charsets.UTF_8)
            file.appendBytes(bytes)
            received += bytes.size
        }

        private fun streamTurn(payload: String, onFrame: (String) -> Boolean): WorkspaceAgent.AgentResponse? {
            val current = connect(payload, "text/event-stream")
            try {
                val status = current.responseCode
                require(status !in 300..399 && status != 101) { "Redirected API requests are not followed" }
                if (status !in 200..299) return readResponse(current, status)
                if (!current.contentType.orEmpty().contains("text/event-stream", ignoreCase = true)) {
                    throw WorkspaceStreamError("Expected a text/event-stream response.")
                }
                current.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val data = StringBuilder()
                    var characters = 0L
                    while (true) {
                        ensureActive()
                        val line = reader.readLine() ?: break
                        characters += line.length + 1L
                        check(characters <= 8 * 1024 * 1024) { "Model stream was too large" }
                        if (line.isEmpty() && data.isNotEmpty()) {
                            if (onFrame(data.toString())) break
                            data.clear()
                        } else if (line == "data" || line.startsWith("data:")) {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(line.substringAfter(':', "").removePrefix(" "))
                        }
                    }
                }
                return null
            } finally {
                current.disconnect()
                connection = null
            }
        }

        private fun exchange(payload: String): WorkspaceAgent.AgentResponse {
            val current = connect(payload, "application/json")
            try {
                val status = current.responseCode
                require(status !in 300..399 && status != 101) { "Redirected API requests are not followed" }
                return readResponse(current, status)
            } finally {
                current.disconnect()
                connection = null
            }
        }

        private fun readResponse(current: HttpURLConnection, status: Int): WorkspaceAgent.AgentResponse {
            val stream = if (status >= 400) current.errorStream else current.inputStream
            val body = stream?.use { input ->
                val raw = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    ensureActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    check(raw.size() + size <= 8 * 1024 * 1024) { "Model response was too large" }
                    raw.write(buffer, 0, size)
                }
                raw.toString(Charsets.UTF_8.name())
            }.orEmpty()
            return WorkspaceAgent.AgentResponse(status, current.contentType.orEmpty(), body)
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
