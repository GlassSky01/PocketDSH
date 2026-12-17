package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Only Kotlin-selected paths can be modified, regardless of the worker response. */
internal class ScriptSnapshot(
    private val context: Context, private val workspace: WorkspaceStorage?, private val home: WorkspaceStorage?,
    private val state: ShellState, private val args: JSONObject, private val policy: String,
    private val observe: (String, String?) -> Unit
) {
    private data class Entry(val file: ShellPath, val before: String?)

    fun execute(active: () -> Unit, approve: (JSONObject) -> Boolean, record: ChangeRecorder): WorkspaceMcp.Result {
        val command = args.get("command") as String
        require(command.isNotBlank() && command.length <= 16384 && '\u0000' !in command)
        val files = ShellFiles(workspace, home, state, policy != "read-only", active, observe, record)
        val selected = args.getJSONArray("script_files")
        require(selected.length() <= 64)
        val targets = mutableMapOf<String, Entry>()
        val input = JSONObject()
        var total = 0
        for (i in 0 until selected.length()) {
            val pattern = selected.get(i) as String
            workspacePath(pattern)
            require(!pattern.startsWith("~"))
            for (name in files.expand(patternWord(pattern))) {
                require(workspacePath(name).none { it in setOf("__proto__", "constructor", "prototype") })
                val key = "/work/$name"
                val file = files.resolve(name)
                require(targets.size < 64 && targets.keys.none { it.equals(key, true) }) { "Ambiguous or oversized snapshot." }
                val text = files.prior(file)
                targets[key] = Entry(file, text)
                if (text != null) {
                    total += text.toByteArray().size
                    require(total <= 262144) { "[limit] Snapshot exceeds 256 KiB." }
                    input.put(key, text)
                }
            }
        }
        val result = ScriptWorker(context, active).execute(JSONObject().put("command", command).put("files", input))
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
            val entry = checkNotNull(targets[name]) { "$denied Include output $name in script_files." }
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
