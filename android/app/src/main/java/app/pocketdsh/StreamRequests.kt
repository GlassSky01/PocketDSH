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

    internal fun validateModelEndpoint(uri: URI) {
        require(uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") &&
            uri.host != null && uri.userInfo == null && uri.fragment == null &&
            !uri.host.trimEnd('.').equals("appassets.androidplatform.net", ignoreCase = true)) {
            "Provide a valid HTTP or HTTPS model endpoint."
        }
    }

    fun start(context: Context, request: JSONObject): JSONObject {
        val id = request.getString("id")
        require(id.matches(Regex("^[a-f0-9-]{36}$"))) { "Invalid request ID" }
        val uri = URI(request.getString("url"))
        validateModelEndpoint(uri)
        val method = request.getString("method").uppercase(Locale.ROOT)
        require(method in setOf("GET", "POST", "DELETE")) { "Unsupported request method" }
        val workspace = request.optJSONObject("workspace")?.let {
            val bindings = WorkspaceFolderBindings(context)
            val storage = it.optString("id").takeIf(String::isNotEmpty)?.let { workspaceId ->
                require(workspaceId != GlobalHome.ID && !workspaceId.startsWith("instruction-home-"))
                bindings.get(workspaceId)?.takeIf { uri ->
                    context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
                }?.let { uri -> DocumentWorkspaceStorage(context.contentResolver, uri) }
            }
            val sharedStorage = it.optBoolean("sharedStorage") && SharedStorageFiles.isGranted()
            val home = runCatching { GlobalHome(context.applicationContext).storage() }.getOrNull()
            val logs = File(context.filesDir, "workspace-runs").apply { mkdirs() }
            val appContext = context.applicationContext
            val shell = if (it.optBoolean("shell") &&
                File("/system/bin/sh").canExecute()) {
                val session = it.getJSONObject("fileObservation").getString("session")
                val direct = storage?.searchDirectory()?.let(::File)?.takeIf { path -> path.isDirectory && path.canRead() }
                val cwd = direct ?: File(context.cacheDir, "shell/" + java.util.UUID.nameUUIDFromBytes(session.toByteArray()))
                    .apply { check(isDirectory || mkdirs() || isDirectory) }
                AndroidShell.acquire(session, cwd, appContext)
            } else null
            val assets = appContext.assets
            WorkspaceRun(storage, sharedStorage, File(logs, "$id.jsonl"), it, home, shell, context.fileTransactions) {
                assets.open("skills/pocketdsh-doc/README.md").bufferedReader().use { reader -> reader.readText() }
            }
        }
        val directory = File(context.cacheDir, "model-streams").apply { mkdirs() }
        val identity = workspace?.options?.optJSONObject("fileObservation")
        val file = if (identity != null && workspace.options.optBoolean("checkpoint")) {
            val root = File(context.noBackupFilesDir, "run-checkpoints")
            check(root.isDirectory || root.mkdirs() || root.isDirectory)
            RunCheckpoint.file(root, identity.getString("session"), identity.getString("reply"),
                workspace.options.getBoolean("openAI"), workspace.options.optString("runId")).also {
                check(it.createNewFile()) { "An earlier request still needs recovery." }
                RunCheckpoint.sync(it)
            }
        } else File.createTempFile("stream-", ".bin", directory)
        val app = context.applicationContext
        val job = Job(app, uri, method, request.getJSONObject("headers"), request.optString("body"), file, workspace,
            UserQuestions { waiting ->
                if (workspace != null) runCatching { WaitingNotification.update(app, id, waiting) }
            })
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

    fun checkpoint(context: Context, action: String, args: JSONObject): Any {
        val root = File(context.noBackupFilesDir, "run-checkpoints")
        if (action == "checkpoint.list") {
            runCatching { WaitingNotification.clearStale(context) }
            val list = RunCheckpoint.list(root)
            val active = jobs.entries.associate { (id, job) -> job.file to id }
            for (entry in list.objects()) {
                val file = RunCheckpoint.file(root, entry.getString("session"), entry.getString("reply"), entry.getBoolean("openAI"), entry.optString("runId"))
                entry.put("request", active[file])
            }
            return list
        }
        val file = RunCheckpoint.file(root, args.getString("session"), args.getString("reply"), args.getBoolean("openAI"), args.optString("runId"))
        check(jobs.values.none { it.file == file && !it.finished }) { "Request is still active." }
        if (action == "checkpoint.read") return RunCheckpoint.read(file, args.getLong("offset"))
        check(!file.exists() || file.delete())
        return JSONObject()
    }

    fun session(id: String) = jobs[id]?.workspace?.options?.optJSONObject("fileObservation")?.optString("session")

    fun waitingSession(id: String): String? {
        val job = jobs[id] ?: return null
        if (job.questions.snapshot() == null) return null
        return job.workspace?.options?.optJSONObject("fileObservation")?.optString("session")
    }

    fun decide(args: JSONObject): JSONObject {
        val job = jobs[args.getString("id")] ?: error("Request has ended")
        job.questions.decide(args.getString("token"), args.get("allow") as Boolean)
        return JSONObject()
    }

    fun answer(args: JSONObject): JSONObject {
        val job = jobs[args.getString("id")] ?: error("Request has ended")
        job.questions.answer(args.getString("token"), args.getJSONArray("answers"))
        return JSONObject()
    }

    fun poll(id: String, offset: Long, knownToken: String = ""): JSONObject =
        jobs[id]?.poll(offset, knownToken) ?: error("Request has ended")

    fun fail(id: String, message: String) {
        jobs[id]?.fail(message)
    }

    // This review is local to the person who started the conversation. It is
    // never registered as a tool or relayed to the provider.
    internal fun recoverFiles(directory: File, storage: WorkspaceStorage?, home: WorkspaceStorage?,
                              options: JSONObject, questions: UserQuestions, active: () -> Unit) {
        val interactive = options.optString("origin") == "user" &&
            !options.optJSONObject("fileObservation")?.optString("session").isNullOrBlank()
        val writable = options.optString("filePolicy", "workspace-write") in
            setOf("ask", "request-write", "workspace-write", ShellJobs.FULL_ACCESS)
        active()
        WorkspaceTransaction.recover(directory, storage, home, writable) { change ->
            active()
            interactive && questions.approve("workspace_recovery", JSONObject()
                .put("path", change.path).put("folder", change.folder)
                .put("previousBytes", change.previousBytes)).also { active() }
        }
        active()
    }

    private data class WorkspaceRun(
        val storage: WorkspaceStorage?,
        val sharedStorage: Boolean,
        val journal: File,
        val options: JSONObject,
        val home: WorkspaceStorage?,
        val shell: AndroidShell?,
        val recovery: File,
        val documentation: () -> String,
    )

    private class Job(
        val app: Context,
        val uri: URI,
        val method: String,
        val headers: JSONObject,
        val body: String,
        val file: File,
        val workspace: WorkspaceRun?,
        val questions: UserQuestions,
    ) {
        private val connections = ConcurrentHashMap<Thread, HttpURLConnection>()
        private fun disconnect(thread: Thread) {
            connections.remove(thread)?.let { runCatching { it.disconnect() } }
        }
        private fun disconnectAll() {
            connections.keys.toList().forEach(::disconnect)
        }
        @Volatile private var response: JSONObject? = null
        @Volatile private var received = 0L
        @Volatile var finished = false
            private set
        private val durable = file.parentFile?.name == "run-checkpoints"
        private var lastSyncAt = 0L
        private var syncedBytes = 0L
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
                disconnectAll()
                finished = true
                if (closed && !durable) file.delete()
            }
        }

        private fun responseInfo(status: Int, contentType: String): JSONObject =
            JSONObject().put("status", status).put("contentType", contentType)

        private fun connect(payload: String, accept: String? = null, web: WebCall? = null): HttpURLConnection {
            ensureActive()
            val current = uri.toURL().openConnection() as HttpURLConnection
            if (web == null) connections[Thread.currentThread()] = current else web.attach(current)
            ensureActive()
            current.requestMethod = method
            current.instanceFollowRedirects = false
            current.connectTimeout = 30_000
            current.readTimeout = web?.timeoutMs?.toInt() ?: 300_000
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
            check(!closed && failure == null && !Thread.currentThread().isInterrupted) { "Request cancelled" }
        }

        private fun runWorkspace(run: WorkspaceRun): Boolean {
            try {
                recoverFiles(run.recovery, run.storage, run.home, run.options, questions, ::ensureActive)
            } catch (failure: Exception) {
                throw WorkspaceStreamError("Interrupted file changes need recovery. " + failure.message.orEmpty())
            }
            val shared = if (run.sharedStorage) SharedStorageFiles(::ensureActive) else null
            val plugins = AgentPlugins(AgentScope.main(run.options))
            plugins.install(run.options.optJSONArray("plugins")) { ScriptWorker(app, ::ensureActive).execute(it) }
            val library = run.options.optJSONArray("sessionIndex")?.let {
                SessionTools(it, SessionLibrary(app), PendingTurns(app), plugins.scope, ::ensureActive)
            }
            val agent = WorkspaceAgent(run.storage, shared, run.journal, run.options, ::ensureActive, ::exchange,
                ::streamTurn, run.home, questions, run.documentation, run.shell, run.recovery, plugins)
            val observers = listOfNotNull(run.storage, run.home).filterIsInstance<DocumentWorkspaceStorage>()
                .mapNotNull { runCatching { it.watchChanges(agent::invalidateSkills) }.getOrNull() }
            var group: AgentGroup? = null
            val error = try {
                val collaboration = run.options.optJSONObject("collaboration")
                if (collaboration?.optString("mode") in setOf("agents", "team") &&
                    run.options.optString("origin", "user") == "user") {
                    group = AgentRuns.attach(plugins.scope) {
                        AgentGroup(AgentJournal(app, plugins.scope), checkNotNull(collaboration),
                            JSONObject(body).getString("model"), ::ensureActive, ::disconnect) { child ->
                            runChild(run, child)
                        }
                    }
                    group.install(plugins)
                    group.enableWorkflows(app, plugins)
                }
                val direct = run.options.optString("origin", "user") == "user"
                if (direct) run.options.optJSONObject("schedules")?.let {
                    ScheduleTools(ScheduleReceiver.store(app), plugins.scope, it, ScheduleReceiver::notifyChanges).install(plugins)
                }
                library?.install(plugins, direct)
                agent.run(body, ::emitFrame)
            } finally {
                group?.let(AgentRuns::release)
                library?.close()
                observers.forEach { runCatching { it.close() } }
            } ?: return !closed
            if (response == null) {
                append(error.body)
                response = responseInfo(error.status, error.contentType)
            } else {
                val details = runCatching { JSONObject(error.body).getJSONObject("error").getString("message") }.getOrNull()
                throw WorkspaceStreamError(details ?: "Model request failed (HTTP ${error.status}).")
            }
            return false
        }

        private fun runChild(run: WorkspaceRun, child: AgentGroup.Child) {
            child.active()
            val scope = child.plugins.scope
            val options = AgentRuns.childOptions(run.options, child)
            val input = AgentRuns.childBody(body, child, options.getBoolean("openAI"))
            val storage = run.storage
            val shared = if (run.sharedStorage) SharedStorageFiles(child.active) else null
            child.plugins.install(options.optJSONArray("plugins")) { ScriptWorker(app, child.active).execute(it) }
            val shell = run.shell?.let {
                val directory = File(app.cacheDir, "shell/" + scope.session)
                check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
                AndroidShell.acquire(scope.session, directory, app)
            }
            val log = File(run.journal.parentFile, child.reply + ".jsonl")
            try {
                val agent = WorkspaceAgent(storage, shared, log, options, child.active, ::exchange,
                    { request, consume ->
                        child.active()
                        streamTurn(request, { frame -> child.active(); consume(frame) }, true)
                    }, run.home, questions, run.documentation, shell, run.recovery, child.plugins, run.options.historyOwner())
                val response = questions.asAgent(scope.name) { agent.run(input) {} }
                if (response != null) error("Child model returned HTTP " + response.status)
            } finally {
                disconnect(Thread.currentThread())
                if (shell != null) AndroidShell.reset(scope.session)
            }
        }

        private fun emitFrame(data: String) {
            append("data: $data\n\n")
            if (durable) {
                val now = android.os.SystemClock.elapsedRealtime()
                // Streaming text has no tool boundary. Bound the amount pending
                // between syncs without forcing storage on every small delta.
                if (data.startsWith("{\"type\":\"pocketdsh_") || data == "[DONE]" ||
                    data.startsWith("{\"type\":\"message_stop\"") || now - lastSyncAt >= 1000 ||
                    received - syncedBytes >= 32768) {
                    RunCheckpoint.sync(file)
                    syncedBytes = received
                    lastSyncAt = now
                }
            }
            if (response == null) response = responseInfo(200, "text/event-stream")
        }

        private fun append(text: String) {
            ensureActive()
            val bytes = text.toByteArray(Charsets.UTF_8)
            file.appendBytes(bytes)
            received += bytes.size
        }

        private fun streamTurn(payload: String, onFrame: (String) -> Boolean): WorkspaceAgent.AgentResponse? =
            streamTurn(payload, onFrame, false)

        private fun streamTurn(payload: String, onFrame: (String) -> Boolean, child: Boolean): WorkspaceAgent.AgentResponse? {
            if (durable && !child) RunCheckpoint.sync(file)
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
                connections.remove(Thread.currentThread(), current)
            }
        }

        private fun exchange(web: WebCall): WorkspaceAgent.AgentResponse {
            val current = connect(web.body, "application/json", web)
            val status = current.responseCode
            require(status !in 300..399 && status != 101) { "Redirected API requests are not followed" }
            return readResponse(current, status)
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
        fun poll(offset: Long, knownToken: String): JSONObject {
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
                val batch = questions.snapshot()
                if (batch != null && batch.getString("token") == knownToken) {
                    put("waiting", true)
                } else {
                    put("question", batch)
                }
                put("chunk", Base64.encodeToString(bytes, Base64.NO_WRAP))
                put("done", finished && offset + count == received)
            }
        }

        @Synchronized
        fun close() {
            closed = true
            questions.close()
            disconnectAll()
            if (!durable) file.delete()
        }

        fun fail(message: String) {
            failure = message
            questions.close()
            disconnectAll()
            finished = true
        }
    }
}
