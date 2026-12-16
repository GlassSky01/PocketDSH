package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStreamReader
import java.security.DigestInputStream
import java.security.MessageDigest

internal class TextTools(private val workspace: WorkspaceStorage?, private val home: WorkspaceStorage?,
                         private val searchTimeoutMs: Long = 30_000, private val active: () -> Unit) {
    private val observed = mutableMapOf<String, ByteArray>()
    private val specs = mapOf(
        "read" to ("file_path offset? limit?" to "Read numbered UTF-8 lines. offset is 1-based, limit defaults to 2000."),
        "write" to ("file_path content" to "Create or replace a UTF-8 file. Read existing files first. Prefer edit for targeted changes."),
        "edit" to ("file_path old_string new_string replace_all?" to "Read first. Replace unique literal text, or set replace_all to replace all matches."),
        "glob" to ("pattern path?" to "Find files by glob, e.g. **/*.kt. Optional path is a directory."),
        "grep" to ("pattern path? include?" to "Find numbered lines by regular expression. Use ripgrep-compatible syntax. path is a file or directory; include is a glob."),
        "apply_patch" to ("input" to "Read existing files first. Wrap in *** Begin Patch and *** End Patch. Use *** Add File: path with + lines, *** Delete File: path, or *** Update File: path with optional *** Move to: path and @@ hunks (space context, - removed, + added). Preflighted, but I/O failures may leave earlier changes applied.")
    )
    fun handles(name: String) = name in specs
    fun declarations(openAI: Boolean) = specs.mapNotNull { (name, spec) ->
        if (name in setOf("edit", "write", "apply_patch") &&
            workspace?.canWriteWorkspace() != true && home?.canWriteWorkspace() != true) return@mapNotNull null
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
        val hash = MessageDigest.getInstance("SHA-256")
        val body = StringBuilder()
        var bytes = 0
        var total = 0
        var end = offset - 1
        val label = file.label
        check(file.root.exists(file.path)) { "FS_NOT_FOUND: $label" }
        DigestInputStream(file.root.open(file.path), hash).use { input ->
            InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered().forEachLine { line ->
                active()
                require('\u0000' !in line) { "FS_BINARY: $label" }
                total++
                if (total >= offset && total - offset < limit && end == total - 1) {
                    val text = "$total: " + line.take(2000) + (if (line.length > 2000) " … [truncated]" else "") + "\n"
                    bytes += text.toByteArray().size
                    if (bytes <= 50 * 1024) {
                        body.append(text)
                        end = total
                    }
                }
            }
        }
        require(offset <= maxOf(total, 1)) { "FS_NOT_FOUND: offset $offset exceeds $total lines." }
        observed[label] = hash.digest()
        val footer = if (end < total) "(Showing lines $offset-$end of $total. Use offset=${end + 1} to continue.)"
            else "(End of file - total $total lines)"
        return "<path>$label</path>\n<type>file</type>\n<content>\n$body\n$footer\n</content>"
    }

    private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    private fun current(file: Target): String? {
        val label = file.label
        check(file.root.canWriteWorkspace()) { "FS_READ_ONLY: $label" }
        if (!file.root.exists(file.path)) {
            check(label !in observed) { "FS_CHANGED: $label disappeared." }
            return null
        }
        val hash = observed[label] ?: error("FS_NOT_READ: read $label before changing it.")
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
            val base = target(args.optString("path", if (workspace == null) "~/.dsh" else "."), true)
            return searchFiles(base.root, base.path, base.label.startsWith("~/.dsh/"), name, args, active, searchTimeoutMs)
        }
        if (name == "read") {
            val file = target(args.getString("file_path"))
            return read(file, args).also { touch(file.label) }
        }
        return synchronized(WorkspaceFiles) {
            val changes = if (name == "apply_patch") planPatch(args.getString("input")) { current(target(it)) }
            else {
                val path = args.getString("file_path")
                val before = current(target(path))
                val after = if (name == "write") args.getString("content") else {
                    val old = args.getString("old_string")
                    val new = args.getString("new_string")
                    require(old.isNotEmpty() && old != new) { "INVALID_ARGUMENT: provide distinct text and a non-empty old_string." }
                    checkNotNull(before) { "FS_NOT_FOUND: $path" }
                    val index = before.indexOf(old)
                    check(index >= 0) { "FS_NO_MATCH: old_string was not found. Read $path again." }
                    if (args.opt("replace_all") == true) before.replace(old, new) else {
                        check(before.indexOf(old, index + old.length) < 0) { "FS_MULTIPLE_MATCHES: add context or use replace_all." }
                        before.replaceFirst(old, new)
                    }
                }
                listOf(TextChange(path, before, after))
            }
            val targets = changes.map { target(it.path) }
            require(targets.map { it.label }.distinct().size == changes.size) { "PATCH_CONFLICT: repeated target." }
            require(targets.all { it.root === targets.first().root }) { "PATCH_CONFLICT: use separate patches per root." }
            for ((i, change) in changes.withIndex()) {
                require((change.after?.toByteArray()?.size ?: 0) <= MAX_BYTES) { "FS_TOO_LARGE: ${change.path}" }
                val file = targets[i]
                val parent = file.path.substringBeforeLast('/', "")
                if (parent.isNotEmpty() && change.before == null) file.root.listFolder(parent)
            }
            for ((i, change) in changes.withIndex()) {
                active()
                val file = targets[i]
                check(current(file) == change.before) { "FS_CHANGED: ${file.label}" }
                if (change.after == null) {
                    file.root.deleteFile(file.path)
                    observed.remove(file.label)
                } else {
                    WorkspaceFiles.writeText(file.root, file.path, change.after, maxBytes = MAX_BYTES)
                    observed[file.label] = digest(change.after)
                }
                touch(file.label)
                record(file.label, change.before.version(), change.after.version())
            }
            val path = targets.first().label
            when (name) {
                "edit" -> if (args.opt("replace_all") == true) "The file $path has been updated. All occurrences were successfully replaced."
                    else "The file $path has been updated successfully."
                "write" -> {
                    val verb = if (changes.first().before == null) "Created" else "Updated"
                    "<path>$path</path>\n<type>file</type>\n<content>\n$verb file\n</content>"
                }
                else -> "Applied patch:\n" + targets.joinToString("\n") { it.label }
            }
        }
    }

    private fun String?.version() = this?.let { WorkspaceChanges.Version.Text(it) } ?: WorkspaceChanges.Version.Missing
    companion object { private const val MAX_BYTES = 8 * 1024 * 1024 }
}
