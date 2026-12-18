package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private typealias PromotedCommand = (() -> Unit, (String) -> Unit) -> Int

/** Only processes launched here can be controlled. Session IDs never come from tool arguments. */
internal object ShellJobs {
    init { ShellOutput.expire() }
    private val jobs = linkedMapOf<String, Job>()
    val controls = setOf("job_list", "job_output", "job_kill")
    @Volatile var onFinished: ((String) -> Unit)? = null

    const val FULL_ACCESS = "danger-full-access"

    fun authorize(policy: String, args: JSONObject, details: JSONObject, approve: (JSONObject) -> Boolean): Boolean {
        check(policy in setOf("ask", "request-write", "workspace-write", FULL_ACCESS)) { "Shell disabled." }
        if (args.has("sandbox_permissions") || args.has("justification")) {
            val reason = (args.opt("justification") as? String)?.trim()
            require(args.opt("sandbox_permissions") == FULL_ACCESS && !reason.isNullOrEmpty()) {
                "Native sh requires sandbox_permissions=danger-full-access paired with a non-empty justification."
            }
            details.put("sandbox_permissions", FULL_ACCESS).put("justification", reason)
        }
        // Legacy calls without escalation arguments still go through the one-command review.
        return policy == FULL_ACCESS || approve(details)
    }

    fun declarations(openAI: Boolean, cwd: String, policy: String = "workspace-write") = listOf(
        toolDeclaration(openAI, "android_shell",
            (if (policy == FULL_ACCESS) "Full app access. Native Android sh, no approval. Foreground retains cd and exports until moved to background. On timeout the same process becomes a job and the next command starts a fresh terminal. Current directory: " +
                JSONObject.quote(cwd) + ". Use file tools for SAF. "
            else "Isolated commands, no network. Use relative workspace paths or ~/.dsh/. 128 KiB per stage, 60s per call. cd and export persist per session. Background gets a snapshot. " +
                "Offline python3/python scripts, -c, -m and js/node scripts or -e use the current directory (up to 768 entries). Local Python modules with binary IO and zipfile. CommonJS supports fs/path and Buffer. Use fs.readFileSync(path,null) for raw bytes. Binary pipelines are supported. No network, installers or native modules. " +
                "Bash loops, functions, heredocs, substitutions and conditions automatically use a disposable script workspace. Use /work for the workspace and ~/.dsh for global files. Successful foreground scripts retain cd and exports. Up to 96 file and directory changes including mkdir, mv, rmdir and rm -r are saved on success. Run scripts requiring approval in foreground. Local Git in a repository with a .git directory: git status --short, git stash list, git branch [--show-current], git log [--oneline|--format=...] [-n 1..99] [--first-parent] [--reverse] [--follow] [--since=date] [--until=date] [--name-status] [A..B] [-- path] (default 10), git tag [-l pattern], git reflog [show] [-n 1..99] [HEAD|branch] (use HEAD@{1} or branch@{n} in show, diff, reset and rev-parse), git rev-parse [--short] [--verify] revision, git ls-files, git diff [--cached] [-M|--no-renames] [rev] [--name-only|--name-status] [-- repo/path], git show [--oneline] [rev[:repo/path]]. For writable grants: git stash push [-u] [-m message] (-u includes untracked files, local identity required), git stash apply|pop [--index] [stash@{n}] (--index restores staged changes, default newest, no conflict merging), git stash drop [stash@{n}], git tag [-a -m message] name [commit], git tag -d name, git branch name, git branch -d merged-name, git merge [--ff-only|--no-ff] name, git cherry-pick [-x] commit, git revert [--no-edit] commit, git rebase [--onto new-base] upstream (linear, up to 32 commits). On conflict: git status --short, git ls-files -u, git show :2:path or :3:path, git restore --ours|--theirs -- path, resolve and git add, then repeat the operation with --continue or --abort (--skip except merge), git reset [--soft|--mixed|--hard] [commit] (default mixed HEAD, --soft preserves index, --hard discards tracked edits, ORIG_HEAD saves previous commit only), git clean -n [-d] [-- paths] to preview untracked deletions (use -f only with explicit user intent, never removes ignored files or nested repositories), git switch [-c] name (checkout -b also supported), git init [-b branch] (default main), git config user.name|user.email [value] (repository only, use identity supplied by the user), git add . (current directory, honors ignores), git add -- files, git restore [--staged] [--worktree] [--source=commit] -- paths, git commit -m message (requires local user.name and user.email), git commit --amend (--no-edit or -m message, replaces the last commit with the staged tree, --only keeps the old tree, preserves author unless --reset-author). One write operation per call. Use explicit repository-relative file paths. Use bash/sh or ./script.sh, source, test, functions, pipes, jq, rg, awk, sed, find, xargs, paste, tee, seq, sort, cut, tr and other common text utilities on granted UTF-8 files. Text and binary files up to 2 MiB each, 8 MiB input, 4 MiB changes. Simple streaming cat/grep/head/tail/wc/sort/uniq/checksum pipelines can read up to 64 MiB. Use cat file > target or >> for byte-exact copies or appends up to 16 MiB. " +
                when (policy) {
                    "read-only" -> "Strict read-only. No writes or escalation."
                    "workspace-write" -> "Use mkdir, touch (create), cp, mv, rm (one file, including binary up to 16 MiB), >, >> or sed -i within granted folders without approval."
                    else -> "For mkdir, touch (create), cp, mv, rm (one file, including binary up to 16 MiB), >, >> or sed -i request sandbox_permissions=workspace-write with justification."
                } + (if (policy == "read-only") " " else " Prefer built-in tools before requesting sandbox_permissions=danger-full-access with justification. Never escalate syntax errors or nonzero exits automatically. Approval is once. Never retry a rejected action. ")) +
            "Use run_in_background instead of &. " +
            "Track every job id. Completion notices arrive at the next step. Do independent work instead of polling. " +
            "Collect relevant jobs before answering and cancel unnecessary ones.",
            JSONObject("""{"type":"object","additionalProperties":false,"required":["command"],"properties":{
                "sandbox_permissions":{"type":"string","enum":["workspace-write","danger-full-access"],"description":"Pair with justification."},
                "justification":{"type":"string","minLength":1,"description":"Explain why this command requires the requested permissions."},
                "command":{"type":"string"},"run_in_background":{"type":"boolean","description":"Return a job id immediately. Maximum runtime 30 minutes."}}}""").apply {
                if (policy in setOf(FULL_ACCESS, "read-only", "workspace-write")) getJSONObject("properties").put("timeoutMs", JSONObject()
                    .put("type", "number").put("description", "Foreground wait before automatic background promotion, default 120000 ms native or 15000 ms restricted, capped at 600000 ms. Execution limits still apply."))
                if (policy == "read-only" || policy == FULL_ACCESS) {
                    getJSONObject("properties").remove("sandbox_permissions")
                    getJSONObject("properties").remove("justification")
                }
            }),
    ) + controls(openAI)

    fun controls(openAI: Boolean) = listOf(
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
                job.discard()
                true
            }
        }
    }

    @Synchronized fun startSandbox(owner: String, command: String, reply: String, changes: JSONArray = JSONArray(),
                                   work: (() -> Unit) -> WorkspaceMcp.Result): String =
        register(owner, command, reply, work, null, changes)

    @Synchronized fun startPromoted(owner: String, command: String, reply: String, early: String,
                                     waitForExit: PromotedCommand): String {
        check(jobs.values.count { it.live } < 4) {
            "Background jobs full. Foreground shell stopped after timeout. Verify side effects before retrying."
        }
        return register(owner, command, reply, null, null, early = early, promoted = waitForExit)
    }

    @Synchronized fun start(owner: String, executable: String, directory: File, command: String, reply: String): String {
        check(jobs.values.count { it.live } < 4) { "Four jobs already running. Collect or stop one first." }
        val child = ShellProcess.start(listOf(executable, "-c", command), directory)
        return register(owner, command, reply, null, child)
    }

    private fun register(owner: String, command: String, reply: String,
                         work: ((() -> Unit) -> WorkspaceMcp.Result)?, child: ShellProcess?, changes: JSONArray = JSONArray(),
                         early: String = "", promoted: PromotedCommand? = null): String {
        check(jobs.values.count { it.live } < 4) { "Four jobs already running. Collect or stop one first." }
        if (jobs.size >= 32) jobs.remove(jobs.values.first { !it.live }.id)?.discard()
        val job = Job(owner, command, child, reply, work, changes)
        jobs[job.id] = job
        try {
            child?.outputStream?.close()
            job.launch(early, promoted)
        } catch (error: Throwable) {
            jobs.remove(job.id)
            child?.close()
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

    @Synchronized fun collectChanges(session: String, id: String): JSONArray? =
        jobs[id]?.takeIf { it.owner == session }?.takeChanges()

    @Synchronized fun claim(session: String, id: String): Boolean =
        jobs[id]?.takeIf { it.owner == session }?.claim() == true

    data class Notice(val text: String, val changes: JSONArray?)
    fun finished(session: String, replies: Set<String>? = null) = owned(session)
        .filter { replies == null || it.reply in replies }.mapNotNull { job ->
            var changes: JSONArray? = null
            job.notice { changes = it }?.let { Notice(it, changes) }
        }
    fun notices(session: String, replies: Set<String>? = null) = finished(session, replies).map { it.text }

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

    private class Job(val owner: String, val command: String, val child: ShellProcess?, val reply: String,
                      var work: ((() -> Unit) -> WorkspaceMcp.Result)?, private var changes: JSONArray) {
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
        @Volatile private var status = "running"
        private var detail = ""
        private var pending = false
        private val stdout = ShellOutput()
        private val stderr = ShellOutput()
        private var dropped = false

        private fun pump(input: InputStream, target: ShellOutput) = thread(isDaemon = true, name = "job-stream") {
            try {
                input.bufferedReader().use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        if (!append(String(buffer, 0, n), target)) return@thread
                    }
                }
            } catch (_: java.io.IOException) {
                synchronized(this@Job) { dropped = true }
            }
        }

        @Synchronized private fun append(text: String, target: ShellOutput?): Boolean {
            if (status != "running") return false
            if (text.isEmpty()) return true
            // Panel history is independent of the model's consuming cursor.
            retained.append(text)
            revision++
            if (retained.length > 65536) {
                retained.delete(0, retained.length - 61440)
                if (retained.first().isLowSurrogate()) retained.deleteCharAt(0)
                gap = true
            }
            target?.append(text)
            return true
        }

        fun launch(early: String, promoted: PromotedCommand?) = thread(isDaemon = true, name = "job-$id") {
            var result = "failed"
            var reason = "process error"
            try {
                if (child == null) {
                    val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(30)
                    val running = {
                        check(status == "running" && System.nanoTime() < deadline) { "Background job stopped." }
                    }
                    if (promoted != null) {
                        append(early, null)
                        try {
                            val code = promoted(running) { append(it, stdout) }
                            if (code == 0) result = "completed"
                            reason = "exit code $code"
                        } catch (e: Exception) {
                            append(e.cause?.message ?: e.message ?: "Background job failed.", stdout)
                        }
                        return@thread
                    }
                    val answer = try {
                        checkNotNull(work).invoke(running)
                    } catch (e: Exception) { WorkspaceMcp.Result(e.message ?: "Background job failed.", true) }
                    append(answer.content, stdout)
                    if (!answer.isError) result = "completed"
                    reason = if (answer.isError) "command failed" else "exit code 0"
                    return@thread
                }
                val out = pump(child.inputStream, stdout)
                val err = pump(child.errorStream, stderr)
                if (child.waitFor(30, TimeUnit.MINUTES)) {
                    val code = child.exitValue()
                    if (code == 0) result = "completed"
                    reason = "exit code $code"
                } else {
                    child.close()
                    reason = "runtime limit exceeded"
                }
                out.join(1000)
                err.join(1000)
                if (out.isAlive || err.isAlive) synchronized(this@Job) { dropped = true }
            } finally {
                if (child?.isAlive == true) child.close()
                synchronized(this@Job) {
                    if (status == "stopping") status = "killed" else {
                        status = result
                        detail = reason
                        pending = true
                    }
                    work = null
                    finishedAt = System.currentTimeMillis()
                    done.countDown()
                }
                onFinished?.invoke(owner)
            }
        }

        private fun line() = "[status: $status" + (if (detail.isBlank()) "" else ", $detail") + "]"
        @Synchronized fun summary() = "$id [android_shell] $status — $label"
        @Synchronized fun stop(reason: String?): String {
            if (!live) return "job $id had already finished " + line()
            status = "stopping"
            detail = reason.orEmpty().take(160).replace('\n', ' ').replace('\r', ' ')
            child?.close()
            return "requested cancellation of job $id"
        }

        private fun body() = buildString {
            append(stdout.text())
            if (!stderr.empty) {
                if (isNotEmpty() && last() != '\n') append('\n')
                append("[stderr]\n").append(stderr.text())
            }
            if (dropped || stdout.dropped || stderr.dropped) append("\n[some output was dropped from memory; full output: (unavailable)]")
        }.removeSuffix("\n")

        private fun consume() {
            pending = false
            stdout.close()
            stderr.close()
            dropped = false
        }

        @Synchronized fun discard() = consume()

        @Synchronized fun read(): String {
            val text = body().ifEmpty { "(no new output)" }
            consume()
            return text + "\n" + line()
        }

        @Synchronized fun takeChanges(): JSONArray? {
            if (live || changes.length() == 0) return null
            return changes.also { changes = JSONArray() }
        }

        @Synchronized fun notice(onChanges: (JSONArray) -> Unit): String? {
            if (!pending) return null
            takeChanges()?.let(onChanges)
            pending = false
            val head = "background job $id (android_shell: $label) finished " + line()
            if (!dropped && !stdout.dropped && !stderr.dropped && stdout.length + stderr.length <= 2048) {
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
