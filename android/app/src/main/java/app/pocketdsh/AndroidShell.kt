package app.pocketdsh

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
                 record: (String, WorkspaceChanges.Version, WorkspaceChanges.Version) -> Unit): WorkspaceMcp.Result {
        val command = args.get("command") as String
        val background = args.has("run_in_background") && args.get("run_in_background") as Boolean
        require(policy in setOf("ask", "read-only", "request-write", "workspace-write", ShellJobs.FULL_ACCESS))
        val mode = args.opt("sandbox_permissions")
        check(policy != "read-only" || mode == null) { "Strict read-only mode prohibits escalation." }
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
            if (policy == ShellJobs.FULL_ACCESS) return run(command, active, background = background, reply = reply) { true }
            // Do not carry elevated environment variables or a changed cwd into the next approval.
            return AndroidShell(session, start, executable).use { once ->
                once.run(command, ::verify, background = background, reply = reply) {
                    ShellJobs.authorize(policy, args, it, approve)
                }
            }
        }
        val plan = try { WorkspaceShell(command, workspace, home) } catch (e: IllegalArgumentException) {
            if (policy == "read-only") error("Unsupported command in strict read-only mode.")
            throw e
        }
        var writable = policy == "workspace-write"
        if (plan.writes && !writable) {
            check(policy in setOf("ask", "request-write")) { "Strict read-only mode prohibits writes." }
            check(mode == "workspace-write" || policy == "ask") { "Request workspace-write with justification." }
            check(approve(JSONObject(args.toString()).put("sandbox_permissions", "workspace-write").put("directory", "."))) {
                "The user rejected this command. Do not retry it another way."
            }
            verify()
            writable = true
        }
        val app = checkNotNull(context)
        val filter = { argv: List<String>, text: String -> isolatedFilter(app, argv, text) }
        if (background) return synchronized(Companion) {
            verify()
            WorkspaceMcp.Result(ShellJobs.startSandbox(session, command, reply) { running ->
                plan.execute(writable, running, filter) { _, _, _ -> }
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
            approve: (JSONObject) -> Boolean): WorkspaceMcp.Result {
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
                return workers.run(active, timeout, { close() }) { checkActive ->
                    val marker = "pdsh_" + UUID.randomUUID().toString().replace("-", "")
                    val quoted = command.replace("'", "'\\''")
                    // Keep stdin for the protocol, not commands waiting for interactive input.
                    val script = "eval '$quoted' </dev/null\ncommand printf '\\n$marker:%s:%s\\n' \"\$?\" \"\$(command pwd -P)\"\n"
                    child.outputStream.write(script.toByteArray())
                    child.outputStream.flush()
                    val output = ByteArrayOutputStream()
                    val input = child.inputStream.buffered()
                    val line = ByteArrayOutputStream()
                    var truncated = false
                    var status: Int
                    while (true) {
                        if (line.size() % 8192 == 0) checkActive()
                        val ch = input.read()
                        check(ch >= 0) { "Shell exited before reporting its status. Verify any side effects before retrying." }
                        if (ch != 10) {
                            if (line.size() < 1_048_576) line.write(ch) else truncated = true
                            continue
                        }
                        val text = line.toString("UTF-8")
                        if (text.startsWith("$marker:")) {
                            val fields = text.split(':', limit = 3)
                            status = fields[1].toInt()
                            cwd = fields[2]
                            break
                        }
                        val room = 1_048_576 - output.size()
                        if (room > line.size()) {
                            line.writeTo(output)
                            output.write(10)
                        } else {
                            if (room > 0) output.write(line.toByteArray(), 0, room)
                            truncated = true
                        }
                        line.reset()
                    }
                    val body = output.toString("UTF-8").removeSuffix("\n")
                    WorkspaceMcp.Result("Exit code: $status\nWorking directory: $cwd\n$body" +
                        if (truncated) "\n[Output truncated at 1 MiB]" else "", status != 0)
                }
            } catch (error: Exception) {
                close()
                throw error
            }
        } finally {
            lastUse = System.nanoTime()
            busy = false
        }
    }

    override fun close() {
        closed = true
        process?.destroyForcibly()
    }

    companion object {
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
