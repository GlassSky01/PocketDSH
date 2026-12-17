package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One noninteractive sh per conversation. The process has the app UID, not a SAF sandbox. */
internal class AndroidShell(
    val session: String,
    private val start: File,
    private val executable: String = "/system/bin/sh",
    private val context: android.content.Context? = null,
) : AutoCloseable {
    private var sandbox: ShellState? = null
    @Volatile private var process: Process? = null
    @Volatile private var closed = false
    @Volatile var lastUse = System.nanoTime()
        private set
    @Volatile var busy = false
        private set
    var cwd: String = start.absolutePath
        private set

    @Synchronized
    fun dispatch(args: JSONObject, policy: String, workspace: WorkspaceStorage?, home: WorkspaceStorage?,
                 reply: String, active: () -> Unit, approve: (JSONObject) -> Boolean,
                 observe: (String, String?) -> Unit = { _, _ -> },
                 backgroundChange: ((String, WorkspaceChanges.Version, WorkspaceChanges.Version) -> JSONObject)? = null,
                 record: ChangeRecorder): WorkspaceMcp.Result {
        val command = args.get("command") as String
        val background = args.has("run_in_background") && args.get("run_in_background") as Boolean
        require(policy in setOf("ask", "read-only", "request-write", "workspace-write", ShellJobs.FULL_ACCESS))
        val mode = args.opt("sandbox_permissions")
        check(policy != "read-only" || mode == null) { "$denied Strict read-only mode prohibits escalation." }
        if (mode != null || args.has("justification")) {
            require(mode in listOf("workspace-write", ShellJobs.FULL_ACCESS) &&
                (args.opt("justification") as? String)?.isNotBlank() == true) {
                "Pair sandbox_permissions with a non-empty justification."
            }
        }
        fun verify() {
            active()
            check(!closed) { "Shell reset." }
        }
        verify()
        if (policy == ShellJobs.FULL_ACCESS || mode == ShellJobs.FULL_ACCESS) {
            if (policy == ShellJobs.FULL_ACCESS) {
                val wait = if (args.has("timeoutMs")) {
                    val ms = (args.get("timeoutMs") as? Number)?.toDouble()
                    require(ms != null && ms.isFinite() && ms > 0) { "timeoutMs must be positive." }
                    ms.toLong().coerceIn(1, 600_000)
                } else 120_000L
                return run(command, active, wait, background, reply, promote = !background) { true }
            }
            // Do not carry elevated environment variables or a changed cwd into the next approval.
            return AndroidShell(session, start, executable).use { once ->
                once.run(command, ::verify, background = background, reply = reply) {
                    ShellJobs.authorize(policy, args, it, approve)
                }
            }
        }
        val foreground = sandbox ?: ShellState(if (workspace == null) "~/.dsh" else ".").also { sandbox = it }
        val state = if (background) foreground.snapshot() else foreground
        // Choose once before any command executes. Never retry a partially executed pipeline.
        val plan = try {
            WorkspaceShell(command, workspace, home, state, observe)
        } catch (e: IllegalArgumentException) {
            if (e.message != unsupported || !scriptSyntax.containsMatchIn(command)) throw e
            null
        }
        if (plan == null) {
            val script = ScriptSnapshot(checkNotNull(context), workspace, home, state.snapshot(), args, policy, observe)
            if (background) return synchronized(Companion) {
                verify()
                val changes = JSONArray()
                WorkspaceMcp.Result(ShellJobs.startSandbox(session, command, reply, changes) { running ->
                    script.execute(running, { error("Background write needs approval. Run in foreground.") }) { path, before, after ->
                        if (backgroundChange != null) changes.put(backgroundChange(path, before, after))
                    }
                }, false)
            }
            busy = true
            return try {
                script.execute(::verify, approve, record)
            } finally {
                lastUse = System.nanoTime()
                busy = false
            }
        }
        var writable = policy == "workspace-write"
        if (plan.writes && !writable) {
            check(policy in setOf("ask", "request-write")) { "$denied Strict read-only mode prohibits writes." }
            check(mode == "workspace-write" || policy == "ask") { "$denied Request workspace-write with justification." }
            check(approve(JSONObject(args.toString()).put("sandbox_permissions", "workspace-write").put("directory", state.cwd)
                .put("variables", JSONObject(state.env.filterKeys { command.contains("$" + it) || command.contains("\${" + it + "}") })))) {
                "The user rejected this command. Do not retry it another way."
            }
            verify()
            writable = true
        }
        val app = checkNotNull(context)
        val filter = { argv: List<String>, text: String ->
            filterWorkers.run(if (background) ({}) else (::verify), 20_000) { isolatedFilter(app, argv, text) }
        }
        if (background) return synchronized(Companion) {
            verify()
            val changes = JSONArray()
            WorkspaceMcp.Result(ShellJobs.startSandbox(session, command, reply, changes) { running ->
                plan.execute(writable, running, filter) { path, before, after ->
                    if (backgroundChange != null) changes.put(backgroundChange(path, before, after))
                }
            }, false)
        }
        busy = true
        return try {
            plan.execute(writable, ::verify, filter, record)
        } finally {
            lastUse = System.nanoTime()
            busy = false
        }
    }

    @Synchronized
    fun run(command: String, active: () -> Unit, timeout: Long = 300_000, background: Boolean = false, reply: String = "",
            promote: Boolean = false, approve: (JSONObject) -> Boolean): WorkspaceMcp.Result {
        require(command.isNotBlank() && '\u0000' !in command && command.length <= 65_536) {
            "Provide a non-empty shell command of at most 65536 characters."
        }
        check(!closed) { "Shell has been reset." }
        busy = true
        try {
            active()
            val details = JSONObject().put("directory", cwd).put("command", command)
            if (background) details.put("run_in_background", true)
            check(approve(details)) {
                "The user rejected this command. Do not retry it another way."
            }
            active()
            check(!closed) { "Shell has been disabled or reset." }
            if (background) return synchronized(Companion) {
                check(!closed) { "Shell has been reset." }
                val directory = if (cwd == start.absolutePath) start else File(cwd)
                WorkspaceMcp.Result(ShellJobs.start(session, executable, directory, command, reply), false)
            }
            val child = process ?: ProcessBuilder(executable, "-s").directory(start).redirectErrorStream(true)
                .apply { environment().remove("ENV"); environment().remove("BASH_ENV") }
                .start().also { process = it }
            if (closed) { child.destroyForcibly(); error("Shell has been disabled or reset.") }
            try {
                val output = NativeOutput()
                if (promote) return waitOrPromote(child, command, reply, timeout, output, active)
                val completed = workers.run(active, timeout, { close() }) { checkActive ->
                    executeNative(child, command, output, checkActive)
                }
                cwd = completed.directory
                return shellResult(completed.status, completed.text)
            } catch (error: Exception) {
                close()
                throw error
            }
        } finally {
            lastUse = System.nanoTime()
            busy = false
        }
    }

    // Switch the destination atomically, including bytes received while the job was registering.
    private class NativeOutput {
        private val buffer = ByteArrayOutputStream()
        private var truncated = false
        private var sink: ((String) -> Unit)? = null

        @Synchronized fun append(text: String) {
            sink?.let { it(text); return }
            if (truncated) return
            val bytes = text.toByteArray()
            val room = 1_048_576 - buffer.size()
            buffer.write(bytes, 0, minOf(room, bytes.size))
            truncated = bytes.size > room
        }

        @Synchronized fun text() = buffer.toString("UTF-8") + if (truncated) "\n[Output truncated at 1 MiB]" else ""

        @Synchronized fun attach(early: String, emit: (String) -> Unit) {
            sink = emit
            emit(text().removePrefix(early))
            buffer.reset()
        }
    }

    private data class NativeResult(val status: Int, val directory: String, val text: String)

    private fun executeNative(child: Process, command: String, output: NativeOutput,
                              checkActive: () -> Unit): NativeResult {
        val marker = "pdsh_" + UUID.randomUUID().toString().replace("-", "")
        val quoted = command.replace("'", "'\\''")
        // Keep stdin for the protocol, not commands waiting for interactive input.
        val script = "eval '$quoted' </dev/null\ncommand printf '\\n$marker:%s:%s\\n' \"\$?\" \"\$(command pwd -P)\"\n"
        child.outputStream.write(script.toByteArray())
        child.outputStream.flush()
        val input = child.inputStream.reader(Charsets.UTF_8)
        val chunk = CharArray(8192)
        val prefix = "\n$marker:"
        val pending = StringBuilder()
        while (true) {
            checkActive()
            val n = input.read(chunk)
            check(n >= 0) { "Shell exited before reporting its status. Verify any side effects before retrying." }
            pending.append(chunk, 0, n)
            val at = pending.indexOf(prefix)
            if (at >= 0) {
                val end = pending.indexOf("\n", at + prefix.length)
                if (end < 0) {
                    check(pending.length <= 65536) { "Invalid shell status." }
                    continue
                }
                output.append(pending.substring(0, at))
                val fields = pending.substring(at + prefix.length, end).split(':', limit = 2)
                return NativeResult(fields[0].toInt(), fields[1], output.text())
            }
            // Only hold back a possible partial protocol marker or UTF-16 pair.
            val newline = pending.lastIndexOf("\n")
            val safe = when {
                newline >= 0 && pending.length - newline < prefix.length &&
                    prefix.startsWith(pending.substring(newline)) -> newline
                pending.last().isHighSurrogate() -> pending.length - 1
                else -> pending.length
            }
            if (safe > 0) {
                output.append(pending.substring(0, safe))
                pending.delete(0, safe)
            }
        }
    }

    // The reader owns the marker protocol. Transfer that same reader and process, never replay the command.
    private fun waitOrPromote(child: Process, command: String, reply: String, wait: Long,
                              output: NativeOutput, active: () -> Unit): WorkspaceMcp.Result {
        val reader = nativeReaders.submit<NativeResult> {
            executeNative(child, command, output) { check(!Thread.currentThread().isInterrupted) }
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wait)
        try {
            while (true) {
                active()
                check(!closed) { "Shell reset." }
                val left = deadline - System.nanoTime()
                if (left <= 0 && !reader.isDone) break
                val result = try {
                    reader.get(left.coerceIn(0L, 100_000_000L), TimeUnit.NANOSECONDS)
                } catch (_: java.util.concurrent.TimeoutException) { continue }
                cwd = result.directory
                return shellResult(result.status, result.text)
            }
            return synchronized(Companion) {
                active()
                check(!closed) { "Shell reset." }
                val early = output.text().take(8192).dropLastWhile { it.isHighSurrogate() }
                val job = ShellJobs.startPromoted(session, command, reply, early) { running, emit ->
                    try {
                        output.attach(early, emit)
                        var result: NativeResult
                        while (true) {
                            running()
                            try {
                                result = reader.get(100, TimeUnit.MILLISECONDS)
                                break
                            } catch (_: java.util.concurrent.TimeoutException) { continue }
                        }
                        result.status
                    } finally {
                        reader.cancel(true)
                        child.destroyForcibly()
                    }
                }
                process = null
                cwd = start.absolutePath
                val id = job.substringAfterLast(' ')
                WorkspaceMcp.Result((if (early.isEmpty() || early.endsWith("\n")) early else early + "\n") +
                    "[still running after ${wait}ms; moved to background job $id]")
            }
        } catch (e: Exception) {
            reader.cancel(true)
            throw (e as? java.util.concurrent.ExecutionException)?.cause ?: e
        }
    }

    override fun close() {
        closed = true
        process?.destroyForcibly()
    }

    companion object {
        private val scriptSyntax = Regex("""(?m)(?:^|[;|&])\s*(?:(?:for|while|until|if|case|function|printf|read|test|true|false|exit|break|continue)\b|[a-zA-Z_]\w*(?:=|\s*\(\))|\[)|[\n`<]|\$\(|\$\{[^}]*[:#%/^]|\(\(""")
        private val filterWorkers = ToolDeadline("filter", "All isolated filter workers are busy.")
        private val nativeReaders = Executors.newFixedThreadPool(12) { task ->
            Thread(task, "PocketDSH-native-reader").apply { isDaemon = true }
        }
        private val workers = ToolDeadline("shell", "All shell workers are busy.")
        private val sessions = mutableMapOf<String, AndroidShell>()
        private val timer = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "PocketDSH-shell-idle").apply { isDaemon = true }
        }.apply {
            scheduleWithFixedDelay({ expire() }, 1, 1, TimeUnit.MINUTES)
        }

        @Synchronized
        private fun expire() {
            val now = System.nanoTime()
            sessions.entries.removeAll { (_, shell) ->
                val expired = !shell.busy && now - shell.lastUse > 300_000_000_000L
                if (expired) shell.close()
                expired
            }
        }

        @Synchronized
        fun reset(session: String? = null) {
            ShellJobs.reset(session)
            if (session == null) {
                sessions.values.forEach { it.close() }
                sessions.clear()
            } else sessions.remove(session)?.close()
        }

        @Synchronized
        fun acquire(session: String, cwd: File, context: android.content.Context? = null): AndroidShell {
            require(session.isNotBlank() && cwd.isDirectory)
            val current = sessions[session]
            if (current != null && !current.closed && current.start == cwd && current.process?.isAlive != false) return current
            current?.close()
            if (sessions.size >= 8 && current == null) {
                val idle = sessions.values.filterNot { it.busy }.minByOrNull { it.lastUse }
                if (idle != null) sessions.remove(idle.session)?.close()
            }
            return AndroidShell(session, cwd, context = context).also { sessions[session] = it }
        }
    }
}
