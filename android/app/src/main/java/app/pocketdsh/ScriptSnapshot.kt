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
    private data class Entry(val file: ShellPath, val before: String?, val folder: Boolean = false, val children: List<String>? = null)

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
        var gitBytes = 0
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
                "gitRead" -> {
                    require(relative.isNotEmpty())
                    val file = files.resolve(name)
                    val data = java.io.ByteArrayOutputStream()
                    file.root.open(file.path).use { stream ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            active()
                            val count = stream.read(buffer)
                            if (count < 0) break
                            gitBytes += count
                            require(data.size() + count <= 1048576 && gitBytes <= 4194304) {
                                "[limit] Git input exceeds 1 MiB per file or 4 MiB total."
                            }
                            data.write(buffer, 0, count)
                        }
                    }
                    android.util.Base64.encodeToString(data.toByteArray(), android.util.Base64.NO_WRAP)
                }
                "read", "directory" -> {
                    require(relative.isNotEmpty() && targets.size < 256)
                    require(targets.keys.none { it != key && it.equals(key, true) }) { "Ambiguous paths." }
                    val entry = targets.getOrPut(key) {
                        val file = files.resolve(name)
                        if (op == "directory") {
                            val children = if (file.root.exists(file.path)) files.list(name) else null
                            return@getOrPut Entry(file, if (children == null) null else "", true, children)
                        }
                        val text = files.prior(file)
                        total += text?.toByteArray()?.size ?: 0
                        require(total <= 262144) { "[limit] Snapshot exceeds 256 KiB." }
                        Entry(file, text)
                    }
                    require(entry.folder == (op == "directory"))
                    entry.before ?: JSONObject.NULL
                }
                else -> error("$denied Unknown file request.")
            }
            if (op != "gitRead") traffic += response.toString().toByteArray().size
            require(traffic <= 1048576) { "[limit] Script file messages exceed 1 MiB." }
            response
        }
        active()
        val output = result.getString("stdout") + result.getString("stderr").let {
            if (it.isEmpty()) "" else "\n[stderr]\n$it"
        }
        val exit = result.getInt("exitCode")
        if (exit != 0) return shellResult(exit, output)
        val next = result.optJSONObject("state")?.let { snapshot ->
            val path = snapshot.getString("cwd")
            val nextDir = when {
                path == "/work" -> "."
                path.startsWith("/work/") -> path.removePrefix("/work/")
                path == "/home/user/.dsh" || path.startsWith("/home/user/.dsh/") -> "~" + path.removePrefix("/home/user")
                else -> error("$denied Cannot persist a directory outside granted roots.")
            }
            val resolved = files.resolve(nextDir)
            require(resolved.label == nextDir)
            val env = snapshot.getJSONObject("env")
            require(env.length() <= 32) { "[limit] Too many exported variables." }
            ShellState(nextDir, env.keys().asSequence().associateWith { name ->
                val value = env.get(name) as String
                require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")) && name != "PWD" &&
                    name.length + value.length < 2048 && '\u0000' !in value) { "Invalid exported variable." }
                value
            }.toMutableMap())
        }
        val edits = result.getJSONArray("changes")
        require(edits.length() <= 32) { "[limit] At most 32 changed files." }
        val changes = mutableMapOf<Entry, String?>()
        for (i in 0 until edits.length()) {
            val edit = edits.getJSONObject(i)
            val name = edit.getString("path")
            val entry = checkNotNull(targets[name]) { "$denied Unobserved output $name." }
            val after = if (entry.folder) {
                if (edit.get("directory") as Boolean) "" else null
            } else edit.get("text").let { if (it === JSONObject.NULL) null else it as String }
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
                    summary.put(action + " " + entry.file.label + if (entry.folder) "/" else "")
                }
                val request = JSONObject().put("command", command).put("directory", state.cwd)
                    .put("sandbox_permissions", "workspace-write").put("changes", summary)
                    .put("justification", args.opt("justification"))
                check(approve(request)) { "The user rejected this script. Do not retry." }
            }
            synchronized(WorkspaceFiles) {
                active()
                targets.values.forEach { entry ->
                    val file = entry.file
                    if (entry.folder) {
                        val now = if (file.root.exists(file.path)) file.root.listFolder(file.path).sorted() else null
                        check(now == entry.children) { "Directory changed during script: " + file.label }
                    } else check(files.prior(file) == entry.before) { "File changed during script: " + file.label }
                }
                val folders = changes.keys.filter { it.folder }.sortedBy { it.file.path.length }
                for (entry in folders) if (changes[entry] != null) {
                    active()
                    val file = entry.file
                    check(file.root.createFolder(file.path) == file.path) { "Provider renamed folder: " + file.label }
                    record(file.label + "/", WorkspaceChanges.Version.Missing, WorkspaceChanges.Version.Text(""))
                }
                for ((entry, after) in changes.entries.sortedBy { it.value == null }) {
                    if (entry.folder) continue
                    if (after == null) files.remove(entry.file, checkNotNull(entry.before))
                    else files.save(entry.file, entry.before, after)
                }
                for (entry in folders.asReversed()) if (changes[entry] == null) {
                    active()
                    val file = entry.file
                    file.root.deleteFolder(file.path, false)
                    record(file.label + "/", WorkspaceChanges.Version.Text(""), WorkspaceChanges.Version.Missing)
                }
            }
        }
        if (next != null) {
            active()
            val directory = files.resolve(next.cwd)
            if (next.cwd != state.cwd) directory.root.listFolder(directory.path)
            state.cwd = next.cwd
            state.env.clear()
            state.env.putAll(next.env)
        }
        return shellResult(0, output)
    }
}
