package app.pocketdsh

import android.util.Base64
import org.json.JSONArray
import java.io.ByteArrayOutputStream

/** Keep binary Git writes separate from script text edits. Only publish the index/ref last. */
internal class GitSnapshot(private val files: ShellFiles, private val active: () -> Unit) {
    private data class Input(val file: ShellPath, val before: ByteArray?)
    private val inputs = mutableMapOf<String, Input>()
    private val writes = linkedMapOf<ShellPath, ByteArray>()
    private val staged = linkedSetOf<String>()
    private var total = 0
    private var watched = false
    private var meta: ShellPath? = null
    private var branch: String? = null
    val hasChanges get() = writes.isNotEmpty()

    private fun read(file: ShellPath): ByteArray? {
        if (!file.root.exists(file.path)) return null
        val data = ByteArrayOutputStream()
        file.root.open(file.path).use { stream ->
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
            require(key.startsWith(prefix))
            val path = key.removePrefix(prefix)
            workspacePath(path)
            val data = Base64.decode(entry.getString("bytes"), Base64.NO_WRAP)
            bytes += data.size
            require(bytes <= 1048576) { "[limit] Git writes exceed 1 MiB." }
            val dest = files.resolve(root.label + "/" + path)
            require(dest !in writes)
            when {
                path.matches(Regex("objects/[0-9a-f]{2}/[0-9a-f]{38}")) -> {
                    check(!dest.root.exists(dest.path)) { "Git object already exists. Check repository state." }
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
        require(writes.keys.count { !it.path.startsWith(root.path + "/objects/") } == 1)
        check(root.root.canWriteWorkspace()) { "$denied Read-only scope." }
    }

    fun describe(summary: JSONArray) {
        staged.forEach { summary.put("git add " + it) }
        writes.keys.forEach { file ->
            if (!file.path.startsWith(checkNotNull(meta).path + "/objects/")) summary.put("Git " + file.label)
        }
    }

    fun verify() {
        if (!watched) return
        val root = checkNotNull(meta)
        for (lock in listOf("config.lock", "index.lock", "HEAD.lock", "packed-refs.lock", "MERGE_HEAD", "CHERRY_PICK_HEAD",
            "REVERT_HEAD", "rebase-apply", "rebase-merge", checkNotNull(branch) + ".lock")) {
            active()
            check(!root.root.exists(root.path + "/" + lock)) { "Repository busy: $lock" }
        }
        for ((file, before) in inputs.values) {
            active()
            check(before.contentEquals(read(file))) { "Git input changed: " + file.label }
        }
    }

    fun publish() {
        if (!hasChanges) return
        val root = checkNotNull(meta)
        val objects = root.path + "/objects/"
        for ((file, data) in writes.entries.sortedBy { !it.key.path.startsWith(objects) }) {
            active()
            val storage = file.root
            val parent = file.path.substringBeforeLast('/')
            if (!storage.exists(parent)) {
                val parts = workspacePath(parent)
                for (i in parts.indices) {
                    val dir = parts.take(i + 1).joinToString("/")
                    if (!storage.exists(dir)) check(storage.createFolder(dir) == dir)
                }
            }
            val before = inputs.values.firstOrNull { it.file == file }?.before
            check(before.contentEquals(read(file))) { "Git destination changed: " + file.label }
            active()
            try {
                storage.write(file.path) { it.write(data) }
            } catch (e: Exception) {
                // SAF may truncate an existing destination before its stream reports failure.
                if (before != null) runCatching { storage.write(file.path) { it.write(before) } }
                    .onFailure { e.addSuppressed(it) }
                throw e
            }
        }
    }
}
