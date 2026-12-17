package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal class TextTools(private val workspace: WorkspaceStorage?, private val home: WorkspaceStorage?,
                         private val recovery: java.io.File, private val searchTimeoutMs: Long = 30_000, observation: JSONObject? = null,
                         private val historyOwner: WorkspaceHistory.Owner? = null,
                         private val active: () -> Unit) {
    private val observed = FileObservations.open(observation, workspace, home)

    fun observe(label: String, text: String?) {
        observed[label] = text?.let(::digest)
    }

    fun forget(label: String) {
        synchronized(observed) {
            observed.keys.removeAll { it == label || it.startsWith("$label/") }
        }
    }
    private val specs = mapOf(
        "read" to ("file_path offset? limit?" to "Read numbered UTF-8 lines. offset is 1-based, limit defaults to 2000 and cannot exceed it."),
        "read_binary" to ("file_path offset? limit?" to "Read bytes as standard Base64 with full-file SHA-256 and size. Use limit 0 for metadata only. Byte offset starts at 0. Follow nextOffset until null. Default 1024, max 4096 bytes per call, files up to 16 MiB. Prefer local shell scripts for processing files."),
        "write_binary" to ("file_path data offset?" to "Write standard padded Base64, up to 64 KiB decoded per call and 16 MiB per file. Read existing files first with read_binary (limit 0 is sufficient). Omit offset to replace the entire file. A zero-based byte offset overwrites in place, keeps the remaining bytes and may append at EOF. Creates missing parent folders."),
        "write" to ("file_path content" to "Create or replace a UTF-8 file, creating missing parent folders. Read existing files first unless already observed in this branch. Prefer edit for targeted changes."),
        "edit" to ("file_path old_string new_string replace_all?" to "Reuse a prior read in this branch if unchanged, otherwise read first. Replace unique literal text, or set replace_all to replace all matches."),
        "glob" to ("pattern path?" to "Find files by glob, e.g. **/*.kt. Optional path is a directory."),
        "grep" to ("pattern path? include?" to "Find numbered lines by regular expression. Use ripgrep-compatible syntax. path is a file or directory; include is a glob."),
        "apply_patch" to ("input" to "Read existing files first. Wrap in *** Begin Patch and *** End Patch. Use *** Add File: path with + lines, *** Delete File: path, or *** Update File: path with optional *** Move to: path and at least one hunk, including for moves; @@ marks hunks (space context, - removed, + added). Prior reads in this branch carry over. Preflighted and journaled. Failed operations are rolled back. If recovery is incomplete, stop and verify affected files.")
    )
    fun handles(name: String) = name in specs
    fun declarations(openAI: Boolean, allowWrites: Boolean = true) = specs.mapNotNull { (name, spec) ->
        if (name in setOf("edit", "write", "write_binary", "apply_patch") &&
            (!allowWrites || workspace?.canWriteWorkspace() != true && home?.canWriteWorkspace() != true)) return@mapNotNull null
        val required = JSONArray()
        val properties = JSONObject()
        for (field in spec.first.split(' ')) {
            val key = field.removeSuffix("?")
            if (key == field) required.put(key)
            val type = when (key) {
                "offset", "limit" -> "integer"
                "replace_all" -> "boolean"
                else -> "string"
            }
            properties.put(key, JSONObject().put("type", type))
        }
        toolDeclaration(openAI, name, spec.second + " Use workspace-relative paths or ~/.dsh/ for global files.",
            JSONObject().put("type", "object").put("properties", properties).put("required", required)
                .put("additionalProperties", false))
    }

    private data class Target(val root: WorkspaceStorage, val path: String, val label: String)
    private fun target(raw: String, directory: Boolean = false): Target {
        val key = if (directory) "path" else "name"
        val args = JSONObject().put(key, raw)
        val route = FileRoute.resolve(workspace, home, if (directory) "list_workspace_folder" else "read", args)
        val path = args.getString(key)
        return Target(route.root, path, route.display(path))
    }

    private fun read(file: Target, args: JSONObject): String {
        fun number(key: String, default: Int): Int {
            if (!args.has(key)) return default
            val n = args.get(key) as? Number ?: error("INVALID_ARGUMENT: $key must be a positive integer.")
            require(n.toInt() > 0 && n.toDouble() == n.toInt().toDouble()) { "INVALID_ARGUMENT: invalid $key." }
            return n.toInt()
        }
        val offset = number("offset", 1)
        val limit = number("limit", 2000)
        require(limit <= 2000) { "INVALID_ARGUMENT: limit must be less than or equal to 2000" }
        if (!file.root.exists(file.path)) {
            observed[file.label] = null
            error("FS_NOT_FOUND: " + file.label)
        }
        val hash = MessageDigest.getInstance("SHA-256")
        val result = file.root.open(file.path).use {
            readWindow(it, hash, file.label, offset, limit, active)
        }
        observed[file.label] = hash.digest()
        return result
    }

    private fun byteNumber(args: JSONObject, key: String): Int? {
        if (!args.has(key)) return null
        val value = args.get(key) as Number
        val number = value.toInt()
        require(number >= 0 && number.toDouble() == value.toDouble()) { "INVALID_ARGUMENT: invalid $key." }
        return number
    }

    private fun readBinary(file: Target, args: JSONObject): String {
        val offset = byteNumber(args, "offset") ?: 0
        val limit = byteNumber(args, "limit") ?: 1024
        if (!file.root.exists(file.path)) {
            observed[file.label] = null
            error("FS_NOT_FOUND: " + file.label)
        }
        val window = file.root.open(file.path).use { BinaryFiles.read(it, offset, limit, active) }
        observed[file.label] = window.hash
        return JSONObject().put("file_path", file.label).put("size", window.size)
            .put("sha256", window.hash.gitHex()).put("offset", offset).put("length", window.bytes.size)
            .put("nextOffset", window.nextOffset ?: JSONObject.NULL)
            .put("encoding", "base64").put("data", BinaryFiles.encode(window.bytes)).toString()
    }

    private fun writeBinary(file: Target, args: JSONObject, batch: WorkspaceTransaction, record: ChangeRecorder): String {
        val label = file.label
        check(file.root.canWriteWorkspace()) { "FS_READ_ONLY: $label" }
        val offset = byteNumber(args, "offset")
        val data = BinaryFiles.decode(args.getString("data"))
        val before = if (file.root.exists(file.path)) {
            check(label in observed) { "FS_NOT_READ: use read_binary with limit 0 on $label before changing it." }
            val hash = observed[label] ?: error("FS_CHANGED: $label appeared. Read it first.")
            file.root.readBounded(file.path, BinaryFiles.FILE_LIMIT, active).also {
                check(hash.contentEquals(WorkspaceTransaction.digest(it))) { "FS_CHANGED: read $label again." }
            }
        } else {
            check(observed[label] == null) { "FS_CHANGED: $label disappeared." }
            null
        }
        val after = BinaryFiles.patch(before, data, offset)
        val hash = WorkspaceTransaction.digest(after)
        if (!after.contentEquals(before)) {
            val path = ShellPath(file.root, file.path, label)
            batch.parents(path)
            batch.put(path, before, after)
            batch.commit()
            record(label, WorkspaceChanges.version(before), WorkspaceChanges.version(after))
        }
        observed[label] = hash
        return JSONObject().put("file_path", label).put("size", after.size).put("sha256", hash.gitHex())
            .put("offset", offset ?: 0).put("written", data.size).toString()
    }

    private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    private fun current(file: Target): String? {
        val label = file.label
        check(file.root.canWriteWorkspace()) { "FS_READ_ONLY: $label" }
        if (!file.root.exists(file.path)) {
            check(observed[label] == null) { "FS_CHANGED: $label disappeared." }
            return null
        }
        check(label in observed) { "FS_NOT_READ: read $label before changing it." }
        val hash = observed[label] ?: error("FS_CHANGED: $label appeared. Read it first.")
        val text = file.root.open(file.path).use { WorkspaceFiles.readText(it, MAX_BYTES) }
        check(hash.contentEquals(digest(text))) { "FS_CHANGED: read $label again." }
        return text
    }

    fun call(name: String, args: JSONObject, touch: (String) -> Unit,
             record: (String, WorkspaceChanges.Version, WorkspaceChanges.Version) -> Unit): String {
        active()
        val fields = specs.getValue(name).first.split(' ')
        require(args.keys().asSequence().all { key -> fields.any { it.removeSuffix("?") == key } }) {
            "INVALID_ARGUMENT: unexpected argument for $name."
        }
        for (field in fields) {
            val key = field.removeSuffix("?")
            if (key != field && !args.has(key)) continue
            val value = args.opt(key)
            require(when (key) {
                "offset", "limit" -> value is Number
                "replace_all" -> value is Boolean
                else -> value is String
            }) { "INVALID_ARGUMENT: missing or invalid $key." }
        }
        if (name == "glob" || name == "grep") {
            validateSearch(name, args)
            val base = target(args.optString("path", if (workspace == null) "~/.dsh" else "."), true)
            return searchFiles(base.root, base.path, base.label.startsWith("~/.dsh/"), name, args, active, searchTimeoutMs)
        }
        if (name == "read" || name == "read_binary") {
            val file = target(args.getString("file_path"))
            val result = if (name == "read") read(file, args) else readBinary(file, args)
            touch(file.label)
            return result
        }
        return synchronized(WorkspaceFiles) {
            fun validate(change: TextChange) {
                require((change.after?.toByteArray()?.size ?: 0) <= MAX_BYTES) { "FS_TOO_LARGE: " + change.path }
                val file = target(change.path)
                if (change.before == null) {
                    val parent = file.path.substringBeforeLast('/', "")
                    if (parent.isNotEmpty() && file.root.exists(parent)) file.root.listFolder(parent)
                }
            }
            fun commit(changes: List<TextChange>, batch: WorkspaceTransaction) {
                for (change in changes) {
                    active()
                    val file = target(change.path)
                    check(current(file) == change.before) { "FS_CHANGED: " + file.label }
                    val path = ShellPath(file.root, file.path, file.label)
                    if (change.after != null) batch.parents(path)
                    batch.put(path, change.before?.toByteArray(), change.after?.toByteArray())
                }
                batch.commit()
                for (change in changes) {
                    observe(change.path, change.after)
                    touch(change.path)
                    record(change.path, change.before.version(), change.after.version())
                }
            }
            val batch = WorkspaceTransaction(recovery, active).retain(historyOwner)
            if (name == "write_binary") {
                val file = target(args.getString("file_path"))
                return@synchronized writeBinary(file, args, batch, record).also { touch(file.label) }
            }
            if (name == "apply_patch") {
                var root: WorkspaceStorage? = null
                val plan = planPatch(args.getString("input"), resolve = { raw ->
                    val file = target(raw)
                    require(root == null || file.root === root) { "PATCH_CONFLICT: use separate patches per root." }
                    root = file.root
                    file.label
                }, validate = ::validate) { current(target(it)) }
                return@synchronized executePatch(plan, batch, ::commit)
            }
            val path = args.getString("file_path")
            val before = current(target(path))
            val after = if (name == "write") args.getString("content") else {
                val old = args.getString("old_string")
                val new = args.getString("new_string")
                require(old.isNotEmpty() && old != new) { "INVALID_ARGUMENT: provide distinct text and a non-empty old_string." }
                checkNotNull(before) { "FS_NOT_FOUND: $path" }
                val content = before.removePrefix("\uFEFF").replace("\r\n", "\n")
                val needle = old.replace("\r\n", "\n")
                val replacement = new.replace("\r\n", "\n")
                var matches = 0
                var index = content.indexOf(needle)
                while (index >= 0) {
                    matches++
                    index = content.indexOf(needle, index + needle.length)
                }
                check(matches != 0) { "FS_EDIT_NOT_FOUND: old_string was not found in \"$path\"" }
                check(matches == 1 || args.opt("replace_all") == true) {
                    "FS_AMBIGUOUS_EDIT: old_string matched $matches times in \"$path\"; provide a more specific old_string or set replace_all to true"
                }
                restoreLineEndings(before, content.replace(needle, replacement))
            }
            val change = TextChange(target(path).label, before, after)
            validate(change)
            commit(listOf(change), batch)
            val label = change.path
            when (name) {
                "edit" -> if (args.opt("replace_all") == true) "The file $label has been updated. All occurrences were successfully replaced."
                    else "The file $label has been updated successfully."
                "write" -> {
                    val verb = if (before == null) "Created" else "Updated"
                    "<path>$label</path>\n<type>file</type>\n<content>\n$verb file\n</content>"
                }
                else -> error("Unknown text tool.")
            }
        }
    }

    private fun String?.version() = this?.let { WorkspaceChanges.Version.Text(it) } ?: WorkspaceChanges.Version.Missing
    companion object { private const val MAX_BYTES = 8 * 1024 * 1024 }
}
