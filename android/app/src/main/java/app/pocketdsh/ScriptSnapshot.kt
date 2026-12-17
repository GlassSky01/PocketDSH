package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal const val SCRIPT_FILE_LIMIT = 2_097_152

/** File requests and returned changes are both checked against the active Android grants. */
internal class ScriptSnapshot(
    private val context: Context, private val workspace: WorkspaceStorage?, private val home: WorkspaceStorage?,
    private val state: ShellState, private val args: JSONObject, private val policy: String,
    private val observe: (String, String?) -> Unit
) {
    private data class Entry(val file: ShellPath, val before: ByteArray?, val folder: Boolean = false, val children: List<String>? = null)

    private fun fileValue(bytes: ByteArray): Any {
        if (0.toByte() !in bytes) {
            try {
                return bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) {
                // Invalid UTF-8 is ordinary binary data.
            }
        }
        return JSONObject().put("bytes", BinaryFiles.encode(bytes))
    }

    fun execute(active: () -> Unit, approve: (JSONObject) -> Boolean,
                historyOwner: WorkspaceHistory.Owner? = null, record: ChangeRecorder): WorkspaceMcp.Result {
        val command = args.get("command") as String
        require(command.isNotBlank() && command.length <= 16384 && '\u0000' !in command)
        val recovery = context.fileTransactions
        WorkspaceTransaction.recover(recovery, workspace, home, policy != "read-only")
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
        val git = GitSnapshot(files, active)
        files.beginReadPhase()
        var operations = 0
        fun resolve(op: String, key: String): Any {
            active()
            require(++operations <= 32_768) { "[limit] Too many file operations." }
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
                        else files.list(name, 50_000)
                    require(entries.sumOf { it.length } <= 131072) { "[limit] Directory listing too large." }
                    JSONArray(entries)
                }
                "gitRead", "gitHash", "gitPacked", "gitWatch", "gitStage", "gitTag", "gitBranch", "gitMerge", "gitAmend",
                "gitSoftReset", "gitMixedReset", "gitHardReset", "gitStash", "gitCheckout",
                "gitClean", "gitCleanDir", "gitRestore", "gitReplay" -> {
                    require(relative.isNotEmpty())
                    git.request(op, key, name)
                }
                "read", "readOptional", "directory" -> {
                    require(relative.isNotEmpty() && (key in targets || targets.size < 1024))
                    require(targets.keys.none { it != key && it.equals(key, true) }) { "Ambiguous paths." }
                    val entry = targets.getOrPut(key) {
                        val file = files.resolve(name)
                        if (op == "directory") {
                            val children = if (files.reader(file.root).exists(file.path)) files.list(name) else null
                            return@getOrPut Entry(file, if (children == null) null else ByteArray(0), true, children)
                        }
                        val bytes = try {
                            files.scriptBytes(file)
                        } catch (e: FileTooLarge) {
                            if (op == "readOptional") return false
                            throw e
                        }
                        total += bytes?.size ?: 0
                        require(total <= 8_388_608) { "[limit] Snapshot exceeds 8 MiB." }
                        Entry(file, bytes)
                    }
                    require(entry.folder == (op == "directory"))
                    entry.before?.let(::fileValue) ?: JSONObject.NULL
                }
                else -> error("$denied Unknown file request.")
            }
            if (op != "gitRead" && op != "gitPacked") traffic += response.toString().toByteArray().size
            require(traffic <= 12_582_912) { "[limit] Script file messages exceed 12 MiB." }
            return response
        }
        val result = ScriptWorker(context, active).execute(input) { op, key ->
            if (op == "gitHashBatch" || op == "listBatch" || op == "readBatch" || op == "readOptionalBatch") {
                require(key.length <= 524_288)
                val paths = JSONArray(key)
                val limit = when (op) { "listBatch" -> 16; "readBatch", "readOptionalBatch" -> 8; else -> 64 }
                require(paths.length() in 1..limit)
                JSONArray().apply {
                    for (i in 0 until paths.length()) put(resolve(op.removeSuffix("Batch"), paths.getString(i)))
                }
            } else resolve(op, key)
        }
        files.endReadPhase()
        active()
        val output = result.getString("stdout") + result.getString("stderr").let {
            if (it.isEmpty()) "" else "\n[stderr]\n$it"
        }
        val exit = result.getInt("exitCode")
        val gitConflict = result.optBoolean("gitConflict")
        if (exit != 0 && !gitConflict) return shellResult(exit, output)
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
        require(edits.length() <= 96) { "[limit] At most 96 changed files." }
        val changes = mutableMapOf<Entry, ByteArray?>()
        var savedBytes = 0
        for (i in 0 until edits.length()) {
            val edit = edits.getJSONObject(i)
            val name = edit.getString("path")
            val entry = checkNotNull(targets[name]) { "$denied Unobserved output $name." }
            require(edit.length() == 2) { "Invalid script change." }
            val after = when {
                entry.folder -> if (edit.get("directory") as Boolean) ByteArray(0) else null
                edit.has("bytes") -> BinaryFiles.decode(edit.get("bytes") as String, SCRIPT_FILE_LIMIT)
                else -> edit.get("text").let {
                    if (it === JSONObject.NULL) null else WorkspaceFiles.textBytes(it as String, SCRIPT_FILE_LIMIT)
                }
            }
            require(entry !in changes && !after.contentEquals(entry.before))
            savedBytes += after?.size ?: 0
            require(savedBytes <= 4_194_304) { "[limit] Script changes exceed 4 MiB." }
            changes[entry] = after
        }
        result.optJSONArray("git")?.takeIf { it.length() > 0 }?.let {
            check(changes.isEmpty()) { "Run Git writes separately from other edits." }
            git.prepare(it)
        }
        check(gitConflict == git.conflict) { "Invalid Git conflict state." }
        if (changes.isNotEmpty() || git.hasChanges) {
            check(policy != "read-only" && changes.keys.all { it.file.root.canWriteWorkspace() }) { "$denied Read-only scope." }
            if (policy != "workspace-write") {
                check(policy == "ask" || args.optString("sandbox_permissions") == "workspace-write") { "$denied Request workspace-write with justification." }
                val summary = JSONArray()
                git.describe(summary)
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
                files.beginReadPhase()
                git.verify()
                targets.values.forEach { entry ->
                    val file = entry.file
                    if (entry.folder) {
                        val source = files.reader(file.root)
                        val now = if (source.exists(file.path)) source.listFolder(file.path).sorted() else null
                        check(now == entry.children) { "Directory changed during script: " + file.label }
                    } else check(files.scriptBytes(file).contentEquals(entry.before)) { "File changed during script: " + file.label }
                }
                files.endReadPhase()
                val batch = WorkspaceTransaction(recovery, active).retain(
                    historyOwner?.copy(omitGit = git.hasChanges || changes.any { (entry, after) ->
                        entry.folder && entry.file.path.substringAfterLast('/').equals(".git", true) && after != null
                    }))
                if (git.hasChanges) git.publish(batch, observe, record)
                if (changes.isNotEmpty()) {
                    val folders = changes.keys.filter { it.folder }.sortedBy { it.file.path.length }
                    val ordered = folders.filter { changes[it] != null } +
                        changes.keys.filterNot { it.folder }.sortedBy { changes[it] == null } +
                        folders.asReversed().filter { changes[it] == null }
                    for (entry in ordered) {
                        batch.put(entry.file, entry.before, changes[entry], entry.folder)
                    }
                    batch.commit()
                    for (entry in ordered) {
                        val after = WorkspaceChanges.version(changes[entry])
                        if (!entry.folder) observe(entry.file.label, (after as? WorkspaceChanges.Version.Text)?.content)
                        record(entry.file.label + if (entry.folder) "/" else "", WorkspaceChanges.version(entry.before), after)
                    }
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
        return shellResult(exit, output)
    }
}
