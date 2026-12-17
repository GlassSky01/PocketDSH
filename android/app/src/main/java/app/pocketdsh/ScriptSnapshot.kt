package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** File requests and returned changes are both checked against the active Android grants. */
internal class ScriptSnapshot(
    private val context: Context, private val workspace: WorkspaceStorage?, private val home: WorkspaceStorage?,
    private val state: ShellState, private val args: JSONObject, private val policy: String,
    private val observe: (String, String?) -> Unit
) {
    private data class Entry(val file: ShellPath, val before: String?)

    fun execute(active: () -> Unit, approve: (JSONObject) -> Boolean, record: ChangeRecorder): WorkspaceMcp.Result {
        val command = args.get("command") as String
        require(command.isNotBlank() && command.length <= 16384 && '\u0000' !in command)
        val files = ShellFiles(workspace, home, ShellState(), policy != "read-only", active, observe, record)
        val targets = mutableMapOf<String, Entry>()
        val cwd = when {
            state.cwd == "." -> "/work"
            state.cwd.startsWith("~/.dsh") -> "/home/user" + state.cwd.drop(1)
            else -> "/work/" + state.cwd
        }
        val input = JSONObject().put("command", command).put("cwd", cwd).put("env", JSONObject(state.env))
        var total = 0
        var traffic = 0L
        val result = ScriptWorker(context, active).execute(input) { op, key ->
            active()
            val root = when {
                key == "/work" || key.startsWith("/work/") -> "/work"
                key == "/home/user/.dsh" || key.startsWith("/home/user/.dsh/") -> "/home/user/.dsh"
                else -> error("$denied Outside mapped directories.")
            }
            val relative = key.removePrefix(root).removePrefix("/")
            if (key != root) {
                require(key == "$root/$relative")
                workspacePath(relative)
                require(!relative.startsWith("~") && key.length <= 4096)
            }
            val name = if (root == "/work") relative.ifEmpty { "." } else "~/.dsh/$relative"
            val response: Any = when (op) {
                "list" -> {
                    val entries = if (root == "/work" && workspace == null && relative.isEmpty()) emptyList()
                        else files.list(name)
                    require(entries.sumOf { it.length } <= 131072) { "[limit] Directory listing too large." }
                    JSONArray(entries)
                }
                "read" -> {
                    require(relative.isNotEmpty() && targets.size < 256)
                    require(targets.keys.none { it != key && it.equals(key, true) }) { "Ambiguous paths." }
                    val entry = targets.getOrPut(key) {
                        val file = files.resolve(name)
                        val text = files.prior(file)
                        total += text?.toByteArray()?.size ?: 0
                        require(total <= 262144) { "[limit] Snapshot exceeds 256 KiB." }
                        Entry(file, text)
                    }
                    entry.before ?: JSONObject.NULL
                }
                else -> error("$denied Unknown file request.")
            }
            traffic += response.toString().toByteArray().size
            require(traffic <= 1048576) { "[limit] Script file messages exceed 1 MiB." }
            response
        }
        active()
        val output = result.getString("stdout") + result.getString("stderr").let {
            if (it.isEmpty()) "" else "\n[stderr]\n$it"
        }
        val exit = result.getInt("exitCode")
        if (exit != 0) return shellResult(exit, output)
        val edits = result.getJSONArray("changes")
        require(edits.length() <= 32) { "[limit] At most 32 changed files." }
        val changes = mutableMapOf<Entry, String?>()
        for (i in 0 until edits.length()) {
            val edit = edits.getJSONObject(i)
            val name = edit.getString("path")
            val entry = checkNotNull(targets[name]) { "$denied Unobserved output $name." }
            val after = edit.get("text").let { if (it === JSONObject.NULL) null else it as String }
            require(entry !in changes && after != entry.before)
            require(after == null || ('\u0000' !in after && after.toByteArray().size <= FILTER_LIMIT))
            changes[entry] = after
        }
        if (changes.isNotEmpty()) {
            check(policy != "read-only" && changes.keys.all { it.file.root.canWriteWorkspace() }) { "$denied Read-only scope." }
            if (policy != "workspace-write") {
                check(policy == "ask" || args.optString("sandbox_permissions") == "workspace-write") { "$denied Request workspace-write with justification." }
                val summary = JSONArray()
                changes.forEach { (entry, after) ->
                    val action = if (after == null) "-" else if (entry.before == null) "+" else "~"
                    summary.put(action + " " + entry.file.label)
                }
                val request = JSONObject().put("command", command).put("directory", state.cwd)
                    .put("sandbox_permissions", "workspace-write").put("changes", summary)
                    .put("justification", args.opt("justification"))
                check(approve(request)) { "The user rejected this script. Do not retry." }
            }
            synchronized(WorkspaceFiles) {
                active()
                targets.values.forEach { (file, before) ->
                    check(files.prior(file) == before) { "File changed during script: " + file.label }
                }
                for ((entry, after) in changes.entries.sortedBy { it.value == null }) {
                    if (after == null) files.remove(entry.file, checkNotNull(entry.before))
                    else files.save(entry.file, entry.before, after)
                }
            }
        }
        return shellResult(0, output)
    }
}
