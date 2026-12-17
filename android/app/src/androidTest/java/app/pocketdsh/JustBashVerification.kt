package app.pocketdsh

import android.app.Instrumentation
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal class JustBashVerification(private val test: Instrumentation) : AutoCloseable {
    private val session = UUID.randomUUID().toString()
    private val context = test.targetContext
    private fun run(input: JSONObject) = ScriptWorker(context) {}.execute(input)

    private fun execute(storage: WorkspaceStorage, path: String, cmd: String, policy: String,
                        active: () -> Unit = {}, approve: () -> Boolean = { error("Unexpected approval") }): String {
        val directory = path.substringBeforeLast('/', ".")
        val name = path.substringAfterLast('/')
        val args = JSONObject().put("script_files", JSONArray().put(name))
            .put("command", cmd.replace("note.md", name))
        val result = ScriptSnapshot(context, storage, null, ShellState(directory), args, policy, { _, _ -> })
            .execute(active, { approve() }) { _, _, _ -> }
        check(!result.isError) { result.content }
        return result.content
    }

    fun verifyStorage(storage: WorkspaceStorage, path: String) {
        val original = WorkspaceFiles.readText(storage, path)
        val cmd = "for f in *; do echo verified >> \"\$f\"; done"
        check(execute(storage, path, "cat note.md", "read-only") == original)
        check(runCatching { execute(storage, path, cmd, "read-only") }.exceptionOrNull()?.message?.contains("Read-only") == true)
        check(runCatching { execute(storage, path, cmd, "ask") { false } }.exceptionOrNull()?.message?.contains("rejected") == true)
        check(WorkspaceFiles.readText(storage, path) == original)
        execute(storage, path, cmd, "ask") { true }
        check(WorkspaceFiles.readText(storage, path) == original + "verified\n")
        WorkspaceFiles.writeText(storage, path, original)
    }

    private fun verifyDispatch(dir: File, storage: WorkspaceStorage) {
        val terminal = AndroidShell.acquire(session, dir, context)
        val names = JSONArray().put("*.md").put("report.txt")
        val args = JSONObject().put("script_files", names)
            .put("command", "for f in *.md; do cat \"\$f\"; done > report.txt")
        val changes = mutableListOf<String>()
        var reviews = 0
        fun dispatch(policy: String) = terminal.dispatch(args, policy, storage, null, "probe", {}, { request ->
            reviews++
            check(request.getJSONArray("changes").getString(0) == "+ report.txt")
            true
        }) { path, _, _ -> changes.add(path) }
        val second = File(dir, "second.md").apply { writeText("second\n") }
        val report = File(dir, "report.txt")
        try {
            check(!dispatch("ask").isError)
            check(reviews == 1 && changes == listOf("report.txt"))
            check(report.readText() == "Metadata 笔记\nsecond\n")
            args.put("command", "echo wrong > second.md; echo outside > undeclared")
            check(runCatching { dispatch("workspace-write") }.exceptionOrNull()?.message?.contains("script_files") == true)
            check(second.readText() == "second\n" && !File(dir, "undeclared").exists())
            args.put("command", "echo updated > report.txt").put("run_in_background", true)
            val job = dispatch("workspace-write").content.substringAfterLast(' ')
            val output = ShellJobs.call(session, "job_output", JSONObject().put("job_id", job).put("wait", true)) {}
            check(report.readText() == "updated\n" && "completed" in output) { output }
            check(reviews == 1)
        } finally {
            second.delete()
            report.delete()
        }
    }

    fun verify(): String {
        val start = SystemClock.elapsedRealtime()
        val cases = JSONArray(test.context.assets.open("cases.json").bufferedReader().use { it.readText() })
        for (i in 0 until cases.length()) {
            val row = cases.getJSONArray(i)
            val result = run(JSONObject().put("command", row.getString(1))
                .put("files", JSONObject().put("/work/a.md", "Metadata\n")))
            check(result.getInt("exitCode") == 0 && result.getString("stdout") == row.getString(2)) { row.getString(0) + result }
        }
        val passed = cases.length()
        val elapsed = SystemClock.elapsedRealtime() - start
        val dir = File(test.targetContext.cacheDir, session).apply { check(mkdir()) }
        val storage = LocalHomeStorage(dir)
        val note = File(dir, "note.md").apply { writeText("Metadata 笔记\n") }
        try {
            verifyStorage(storage, note.name)
            verifyDispatch(dir, storage)
            val original = note.readText()
            // Even a path known to exist on the device must be absent in the worker.
            val hidden = File(dir, "hidden.txt").apply { writeText("private fixture") }
            try {
                val isolated = execute(storage, note.name,
                    "if [ -e '${hidden.absolutePath}' ]; then echo exposed; else echo isolated; fi", "read-only")
                check(isolated.trim() == "isolated")
            } finally { hidden.delete() }
            check(runCatching {
                execute(storage, note.name, "echo temporary > note.md; exit 3", "workspace-write")
            }.exceptionOrNull()?.message?.contains("exit code: 3") == true)
            check(note.readText() == original)
            var cancelled = false
            check(runCatching {
                execute(storage, note.name, "echo cancelled > note.md", "ask",
                    active = { check(!cancelled) { "Cancelled" } }) { cancelled = true; true }
            }.exceptionOrNull()?.message == "Cancelled")
            check(note.readText() == original)
            check(runCatching {
                execute(storage, note.name, "echo updated > note.md", "ask") {
                    note.writeText("concurrent")
                    true
                }
            }.exceptionOrNull()?.message?.contains("File changed") == true)
            check(note.readText() == "concurrent")
            val job = ShellJobs.startSandbox(session, "script fixture", "probe") { active ->
                WorkspaceMcp.Result(execute(storage, note.name, "echo job > note.md; cat note.md", "workspace-write", active))
            }.substringAfterLast(' ')
            val output = ShellJobs.call(session, "job_output", JSONObject().put("job_id", job).put("wait", true)) {}
            check(note.readText() == "job\n" && "completed" in output) { output }
            return "PASS: $passed cases including worker startup in $elapsed ms. Snapshot review, isolation, cancellation, conflict and job passed.\n"
        } finally {
            ShellJobs.reset(session)
            note.delete()
            dir.delete()
        }
    }

    override fun close() = AndroidShell.reset(session)
}
