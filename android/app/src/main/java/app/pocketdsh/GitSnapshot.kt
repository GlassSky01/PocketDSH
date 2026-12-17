package app.pocketdsh

import android.util.Base64
import org.json.JSONArray
import java.io.ByteArrayOutputStream

/** Keep binary Git writes separate from script text edits. Only publish the index/ref last. */
internal class GitSnapshot(private val files: ShellFiles, private val active: () -> Unit) {
    private data class Input(val file: ShellPath, val before: ByteArray?)
    private val inputs = mutableMapOf<String, Input>()
    private val writes = linkedMapOf<ShellPath, ByteArray?>()
    private val checkout = mutableSetOf<String>()
    private var targetRef: String? = null
    private var merging = false
    private val staged = linkedSetOf<String>()
    private var total = 0
    private var watched = false
    private var meta: ShellPath? = null
    private var branch: String? = null
    val hasChanges get() = writes.isNotEmpty()

    private fun read(file: ShellPath): ByteArray? {
        val source = files.reader(file.root)
        val input = when {
            source is DocumentWorkspaceStorage -> source.openIfPresent(file.path) ?: return null
            source.exists(file.path) -> source.open(file.path)
            else -> return null
        }
        val data = ByteArrayOutputStream()
        input.use { stream ->
            val buffer = ByteArray(8192)
            while (true) {
                active()
                val count = stream.read(buffer)
                if (count < 0) break
                require(data.size() + count <= 1048576) { "[limit] Git file exceeds 1 MiB." }
                data.write(buffer, 0, count)
            }
        }
        return data.toByteArray()
    }

    fun request(op: String, key: String, name: String): Any {
        val input = inputs.getOrPut(key) {
            val file = files.resolve(name)
            val bytes = read(file)
            total += bytes?.size ?: 0
            require(total <= 4194304) { "[limit] Git input exceeds 4 MiB." }
            Input(file, bytes)
        }
        if (op == "gitRead") return Base64.encodeToString(checkNotNull(input.before), Base64.NO_WRAP)
        if (op == "gitBranch" || op == "gitMerge" || op == "gitCheckout") {
            val root = checkNotNull(meta)
            require(input.file.root === root.root)
            if (op != "gitCheckout") {
                merging = op == "gitMerge"
                val ref = input.file.path.removePrefix(root.path + "/")
                require(input.file.path == root.path + "/" + ref && ref.startsWith("refs/heads/") &&
                    !ref.equals(branch, true) && targetRef == null)
                targetRef = ref
            } else {
                val base = root.path.removeSuffix(".git")
                require(targetRef != null && input.file.path.startsWith(base) &&
                    workspacePath(input.file.path).none { it.equals(".git", true) })
                checkout.add(key)
            }
            return input.before != null
        }
        if (op == "gitStage") staged.add(input.file.label)
        watched = true
        if (key.endsWith("/.git/HEAD")) {
            meta = files.resolve(name.removeSuffix("/HEAD"))
            val head = checkNotNull(input.before).toString(Charsets.UTF_8).trim()
            require(head.startsWith("ref: refs/heads/")) { "A local branch is required." }
            branch = head.removePrefix("ref: ")
        }
        return true
    }

    fun prepare(entries: JSONArray) {
        require(entries.length() in 1..32)
        val root = checkNotNull(meta)
        val prefix = inputs.entries.single { it.value.file.label == root.label + "/HEAD" }.key.removeSuffix("HEAD")
        var bytes = 0
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val key = entry.getString("path")
            if (key in checkout) {
                val dest = inputs.getValue(key).file
                require(writes.keys.none { it.path.equals(dest.path, true) })
                val data = if (entry.isNull("bytes")) null else Base64.decode(entry.getString("bytes"), Base64.NO_WRAP)
                bytes += data?.size ?: 0
                require(bytes <= 1048576) { "[limit] Git writes exceed 1 MiB." }
                writes[dest] = data
                continue
            }
            require(key.startsWith(prefix))
            val path = key.removePrefix(prefix)
            workspacePath(path)
            if (entry.isNull("bytes")) {
                require(path == targetRef && entries.length() == 1 && inputs[key]?.before != null)
                writes[inputs.getValue(key).file] = null
                continue
            }
            val data = Base64.decode(entry.getString("bytes"), Base64.NO_WRAP)
            bytes += data.size
            require(bytes <= 1048576) { "[limit] Git writes exceed 1 MiB." }
            val dest = files.resolve(root.label + "/" + path)
            require(dest !in writes)
            when {
                path.matches(Regex("objects/[0-9a-f]{2}/[0-9a-f]{38}")) -> {
                    check(!dest.root.exists(dest.path)) { "Git object already exists. Check repository state." }
                }
                path == "HEAD" -> {
                    require(targetRef != null && data.toString(Charsets.UTF_8) == "ref: $targetRef\n")
                }
                path == targetRef -> {
                    require(key in inputs && inputs[key]?.before == null &&
                        data.toString(Charsets.UTF_8).matches(Regex("[0-9a-f]{40}\n")))
                }
                path == "config" -> {
                    require(entries.length() == 1 && key in inputs && data.isNotEmpty() && 0.toByte() !in data)
                }
                path == "index" -> {
                    require(key in inputs && data.size >= 32 && String(data, 0, 4) == "DIRC")
                }
                path == branch -> {
                    require(key in inputs && data.toString(Charsets.UTF_8).matches(Regex("[0-9a-f]{40}\n")))
                }
                else -> error("$denied Unexpected Git destination.")
            }
            writes[dest] = data
        }
        if (targetRef == null) {
            require(writes.keys.count { !it.path.startsWith(root.path + "/objects/") } == 1)
        } else {
            val paths = writes.keys.map { it.path.removePrefix(root.path + "/") }
            val workFiles = checkout.map { inputs.getValue(it).file.path }.toSet()
            val pointer = if (merging) checkNotNull(branch) else "HEAD"
            if (merging) {
                require(pointer in paths)
                val source = inputs.getValue(prefix + targetRef).before?.toString(Charsets.UTF_8)?.trim()
                    ?: inputs.getValue(prefix + "packed-refs").before?.toString(Charsets.UTF_8)?.lineSequence()
                        ?.singleOrNull { it.endsWith(" $targetRef") }?.substringBefore(' ')
                val destination = inputs.getValue(prefix + pointer).file
                require(source != null && writes[destination]?.toString(Charsets.UTF_8)?.trim() == source)
            }
            require(paths.all { (!merging && it == targetRef) || it == pointer || it == "index" || it in workFiles })
            require(paths.containsAll(workFiles))
            require(if (checkout.isEmpty()) "index" !in paths else pointer in paths && "index" in paths)
        }
        check(root.root.canWriteWorkspace()) { "$denied Read-only scope." }
    }

    fun describe(summary: JSONArray) {
        staged.forEach { summary.put("git add " + it) }
        writes.keys.forEach { file ->
            if (!file.path.startsWith(checkNotNull(meta).path + "/objects/")) summary.put((if (writes[file] == null) "- " else "Git ") + file.label)
        }
    }

    fun verify() {
        if (!watched) return
        val root = checkNotNull(meta)
        if (targetRef != null) check(!files.reader(root.root).exists(root.path + "/worktrees")) {
            "Branch changes are unavailable in a repository with linked worktrees."
        }
        for (lock in listOf("config.lock", "index.lock", "HEAD.lock", "packed-refs.lock", "MERGE_HEAD", "CHERRY_PICK_HEAD",
            "REVERT_HEAD", "rebase-apply", "rebase-merge", checkNotNull(branch) + ".lock") + listOfNotNull(targetRef?.let { "$it.lock" })) {
            active()
            check(!files.reader(root.root).exists(root.path + "/" + lock)) { "Repository busy: $lock" }
        }
        for ((file, before) in inputs.values) {
            active()
            check(before.contentEquals(read(file))) { "Git input changed: " + file.label }
        }
    }

    fun publish(observe: (String, String?) -> Unit, record: ChangeRecorder) {
        if (!hasChanges) return
        val root = checkNotNull(meta)
        val original = inputs.values.associate { it.file to it.before }
        val touched = mutableListOf<ShellPath>()
        val created = mutableListOf<ShellPath>()
        fun order(file: ShellPath) = when {
            file.path == root.path + "/HEAD" || merging && file.path == root.path + "/" + branch -> 3
            file.path == root.path + "/index" -> 2
            file.path.startsWith(root.path + "/refs/") -> 1
            else -> 0
        }
        try {
            for ((file, data) in writes.entries.sortedBy { order(it.key) }) {
                active()
                val storage = file.root
                val parent = file.path.substringBeforeLast('/', "")
                if (parent.isNotEmpty() && !storage.exists(parent)) {
                    val parts = workspacePath(parent)
                    for (i in parts.indices) {
                        val dir = parts.take(i + 1).joinToString("/")
                        if (!storage.exists(dir)) {
                            check(storage.createFolder(dir) == dir)
                            created.add(file.copy(path = dir))
                        }
                    }
                }
                check(original[file].contentEquals(read(file))) { "Git destination changed: " + file.label }
                active()
                touched.add(file)
                if (data == null) storage.deleteFile(file.path)
                else storage.write(file.path) { it.write(data) }
            }
        } catch (e: Exception) {
            // Providers can truncate on open. Restore only paths touched by this operation.
            for (file in touched.asReversed()) runCatching {
                val before = original[file]
                if (before != null) file.root.write(file.path) { it.write(before) }
                else if (file.root.exists(file.path)) file.root.deleteFile(file.path)
            }.onFailure { e.addSuppressed(it) }
            for (folder in created.asReversed()) runCatching { folder.root.deleteFolder(folder.path, false) }
            if (e.suppressed.isNotEmpty()) throw IllegalStateException("Git rollback incomplete. Check repository state.", e)
            throw e
        }
        for (key in checkout) {
            val input = inputs.getValue(key)
            val after = version(writes[input.file])
            observe(input.file.label, (after as? WorkspaceChanges.Version.Text)?.content)
            record(input.file.label, version(input.before), after)
        }
    }

    private fun version(bytes: ByteArray?): WorkspaceChanges.Version = when {
        bytes == null -> WorkspaceChanges.Version.Missing
        bytes.size > FILTER_LIMIT -> WorkspaceChanges.Version.Oversized
        else -> runCatching { WorkspaceChanges.Version.Text(WorkspaceFiles.readText(bytes.inputStream(), FILTER_LIMIT)) }
            .getOrElse { WorkspaceChanges.Version.Binary }
    }
}
