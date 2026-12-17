package app.pocketdsh

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** Keep binary Git writes separate from script text edits. Only publish the index/ref last. */
internal class GitSnapshot(private val files: ShellFiles, private val active: () -> Unit) {
    private data class Input(val file: ShellPath, val before: ByteArray?)
    private val inputs = mutableMapOf<String, Input>()
    private val content = GitContent(files, active)
    private val writes = linkedMapOf<ShellPath, ByteArray?>()
    private val checkout = mutableSetOf<String>()
    private var workOp: String? = null
    private var replay = false
    private var operation: String? = null
    var conflict = false
        private set
    private val folders = linkedMapOf<ShellPath, List<String>>()
    private var targetRef: String? = null
    private var tag: String? = null
    private var stash = false
    private var saving = false
    private var resetMode: String? = null
    private var amendFrom: String? = null
    private var merging = false
    private val staged = linkedSetOf<String>()
    private val packs = mutableMapOf<String, List<GitPack>>()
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
                require(data.size() + count <= 4_194_304) { "[limit] Git file exceeds 4 MiB." }
                data.write(buffer, 0, count)
            }
        }
        return data.toByteArray()
    }

    private fun previousRef(prefix: String, ref: String): String? =
        inputs.getValue(prefix + ref).before?.toString(Charsets.UTF_8)?.trim()
            ?: inputs.getValue(prefix + "packed-refs").before?.toString(Charsets.UTF_8)?.lineSequence()
                ?.singleOrNull { it.endsWith(" $ref") }?.substringBefore(' ')

    private fun packed(key: String, name: String): String {
        val match = Regex("(.*/)?\\.git/objects/([a-f0-9]{2})/([a-f0-9]{38})").matchEntire(name)
            ?: error("Invalid Git object path.")
        val dir = name.dropLast(41) + "pack"
        val available = packs.getOrPut(dir) {
            val root = files.resolve(dir)
            val source = files.reader(root.root)
            if (!source.exists(root.path)) emptyList()
            else source.listFolder(root.path).filter { it.matches(Regex("pack-[0-9a-f]{40}\\.idx")) }.map { leaf ->
                val path = "$dir/$leaf"
                val index = snapshot(key.dropLast(41) + "pack/" + leaf, path)
                val pack = files.resolve(path.dropLast(3) + "pack")
                GitPack(checkNotNull(index.before), { source.open(pack.path) }, active)
            }
        }
        val oid = match.groupValues[2] + match.groupValues[3]
        for (pack in available) {
            val bytes = pack.loose(oid) ?: continue
            total += bytes.size
            require(total <= 16_777_216) { "[limit] Git input exceeds 16 MiB." }
            return Base64.encodeToString(bytes, Base64.NO_WRAP)
        }
        return ""
    }

    private fun snapshot(key: String, name: String) = inputs.getOrPut(key) {
        val file = files.resolve(name)
        val bytes = read(file)
        content.verify(file, bytes)
        total += bytes?.size ?: 0
        require(total <= 16_777_216) { "[limit] Git input exceeds 16 MiB." }
        Input(file, bytes)
    }

    fun request(op: String, key: String, name: String): Any {
        if (op == "gitPacked") return packed(key, name)
        if (op == "gitHash") {
            val file = files.resolve(name)
            require(workspacePath(file.path).none { it.equals(".git", true) })
            return content.hash(file)
        }
        if (op == "gitCleanDir") {
            val root = checkNotNull(meta)
            val file = files.resolve(name)
            require(workOp == "gitClean" && file.root === root.root &&
                file.path.startsWith(root.path.removeSuffix(".git")) && file.path != root.path.substringBeforeLast('/', "") &&
                workspacePath(file.path).none { it.equals(".git", true) } && key !in inputs)
            val children = files.reader(file.root).listFolder(file.path).sorted()
            require(children.none { it.removeSuffix("/").equals(".git", true) })
            folders[file] = children
            inputs[key] = Input(file, ByteArray(0))
            checkout.add(key)
            return true
        }
        val input = snapshot(key, name)
        if (op == "gitRead") return Base64.encodeToString(checkNotNull(input.before), Base64.NO_WRAP)
        if (op == "gitReplay") {
            val root = checkNotNull(meta)
            require(!replay && workOp == null && tag == null && !stash && resetMode == null && amendFrom == null &&
                targetRef == null && input.file.root === root.root && input.file.path == root.path + "/PDSH_SEQUENCE")
            replay = true
            return input.before != null
        }
        if (op == "gitRestore" || op == "gitClean") {
            val root = checkNotNull(meta)
            require(workOp == null && tag == null && !stash && resetMode == null && amendFrom == null && targetRef == null &&
                input.file.root === root.root && input.file.path == root.path + "/index")
            workOp = op
            return true
        }
        if (op == "gitTag") {
            val root = checkNotNull(meta)
            val ref = input.file.path.removePrefix(root.path + "/")
            require(input.file.root === root.root && input.file.path == root.path + "/" + ref &&
                tag == null && ref.startsWith("refs/tags/") && ref.length <= 138 &&
                ref.split('/').none { it.startsWith('.') || it.endsWith('.') || it.endsWith(".lock") })
            tag = ref
            return input.before != null
        }
        if (op == "gitAmend") {
            val root = checkNotNull(meta)
            val ref = checkNotNull(branch)
            require(amendFrom == null && resetMode == null && !stash && targetRef == null &&
                input.file.root === root.root && input.file.path == root.path + "/" + ref)
            val old = previousRef(key.removeSuffix(ref), ref) ?: return false
            require(old.matches(Regex("[0-9a-f]{40}")))
            amendFrom = old
            return true
        }
        if (op == "gitSoftReset" || op == "gitMixedReset" || op == "gitHardReset") {
            val root = checkNotNull(meta)
            require(resetMode == null && !stash && targetRef == null && input.file.root === root.root &&
                input.file.path == root.path + "/ORIG_HEAD")
            resetMode = when (op) {
                "gitSoftReset" -> "--soft"
                "gitHardReset" -> "--hard"
                else -> "--mixed"
            }
            return true
        }
        if (op == "gitStash") {
            val root = checkNotNull(meta)
            require(resetMode == null && !stash && targetRef == null && input.file.root === root.root &&
                input.file.path == root.path + "/refs/stash")
            stash = true
            return input.before != null
        }
        if (op == "gitBranch" || op == "gitMerge" || op == "gitCheckout") {
            val root = checkNotNull(meta)
            require(input.file.root === root.root)
            if (op != "gitCheckout") {
                require(!stash && resetMode == null)
                merging = op == "gitMerge"
                val ref = input.file.path.removePrefix(root.path + "/")
                require(input.file.path == root.path + "/" + ref && ref.startsWith("refs/heads/") &&
                    !ref.equals(branch, true) && targetRef == null)
                targetRef = ref
            } else {
                val base = root.path.removeSuffix(".git")
                require((stash || targetRef != null || workOp != null || replay || resetMode == "--hard") && input.file.path.startsWith(base) &&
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
        require(entries.length() in 1..128)
        val root = checkNotNull(meta)
        val prefix = inputs.entries.single { it.value.file.label == root.label + "/HEAD" }.key.removeSuffix("HEAD")
        val logs = linkedMapOf<String, ByteArray?>()
        var bytes = 0
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val key = entry.getString("path")
            if (key in checkout) {
                val dest = inputs.getValue(key).file
                require(writes.keys.none { it.path.equals(dest.path, true) })
                val data = if (entry.isNull("bytes")) null else Base64.decode(entry.getString("bytes"), Base64.NO_WRAP)
                bytes += data?.size ?: 0
                require(bytes <= 4_194_304) { "[limit] Git writes exceed 4 MiB." }
                writes[dest] = data
                continue
            }
            require(key.startsWith(prefix))
            val path = key.removePrefix(prefix)
            workspacePath(path)
            if (!stash && path.startsWith("logs/")) {
                val ref = path.removePrefix("logs/")
                require(ref !in logs && key in inputs && (ref == "HEAD" || ref == branch || ref == targetRef))
                val data = if (entry.isNull("bytes")) null else Base64.decode(entry.getString("bytes"), Base64.NO_WRAP)
                bytes += data?.size ?: 0
                require(bytes <= 4_194_304) { "[limit] Git writes exceed 4 MiB." }
                logs[ref] = data
                continue
            }
            if (stash && path in setOf("refs/stash", "logs/refs/stash")) {
                val dest = inputs.getValue(key).file
                require(dest !in writes)
                val data = if (entry.isNull("bytes")) null else Base64.decode(entry.getString("bytes"), Base64.NO_WRAP)
                bytes += data?.size ?: 0
                require(bytes <= 4_194_304)
                writes[dest] = data
                continue
            }
            if (replay && path == "PDSH_SEQUENCE" && entry.isNull("bytes")) {
                val state = inputs.getValue(key)
                require(state.before != null && state.file !in writes)
                writes[state.file] = null
                continue
            }
            if (entry.isNull("bytes")) {
                require((path == targetRef || path == tag) && entries.length() <= 2 && inputs[key]?.before != null)
                writes[inputs.getValue(key).file] = null
                continue
            }
            val data = Base64.decode(entry.getString("bytes"), Base64.NO_WRAP)
            bytes += data.size
            require(bytes <= 4_194_304) { "[limit] Git writes exceed 4 MiB." }
            val dest = files.resolve(root.label + "/" + path)
            require(dest !in writes)
            when {
                path.matches(Regex("objects/[0-9a-f]{2}/[0-9a-f]{38}")) -> {
                    check(!dest.root.exists(dest.path)) { "Git object already exists. Check repository state." }
                }
                path == "HEAD" -> {
                    require(targetRef != null && data.toString(Charsets.UTF_8) == "ref: $targetRef\n")
                }
                tag != null && path == "packed-refs" -> {
                    val original = checkNotNull(inputs.getValue(key).before).toString(Charsets.UTF_8)
                    val lines = Regex("[^\\n]*\\n|[^\\n]+$").findAll(original).map { it.value }.toMutableList()
                    val ref = checkNotNull(tag)
                    val row = lines.indexOfFirst {
                        it.trimEnd().matches(Regex("[0-9a-f]{40} " + Regex.escape(ref)))
                    }
                    require(row >= 0)
                    lines.removeAt(row)
                    if (lines.getOrNull(row)?.startsWith('^') == true) {
                        require(lines[row].trimEnd().matches(Regex("\\^[0-9a-f]{40}")))
                        lines.removeAt(row)
                    }
                    require(data.contentEquals(lines.joinToString("").toByteArray()))
                }
                path == targetRef || path == tag -> {
                    require(key in inputs && inputs[key]?.before == null &&
                        data.toString(Charsets.UTF_8).matches(Regex("[0-9a-f]{40}\n")))
                }
                path == "config" -> {
                    require(entries.length() == 1 && key in inputs && data.isNotEmpty() && 0.toByte() !in data)
                }
                path == "index" -> {
                    require(key in inputs && data.size >= 32 && String(data, 0, 4) == "DIRC")
                }
                replay && path == "PDSH_SEQUENCE" -> {
                    require(key in inputs && data.size in 1..65536)
                    conflict = true
                }
                path == branch || ((resetMode != null || replay) && path == "ORIG_HEAD") -> {
                    require(key in inputs && data.toString(Charsets.UTF_8).matches(Regex("[0-9a-f]{40}\n")))
                }
                else -> error("$denied Unexpected Git destination.")
            }
            writes[dest] = data
        }
        if (replay) {
            require(workOp == null && targetRef == null && tag == null && !stash && resetMode == null && amendFrom == null)
            val record = inputs.getValue(prefix + "PDSH_SEQUENCE")
            val backup = inputs[prefix + "ORIG_HEAD"]?.file
            val currentRef = checkNotNull(branch)
            val tip = inputs.getValue(prefix + currentRef).file
            val old = checkNotNull(previousRef(prefix, currentRef))
            val next = writes[tip]?.toString(Charsets.UTF_8)?.trim() ?: old
            if (record.before == null) {
                require(backup != null && writes[backup]?.toString(Charsets.UTF_8) == "$old\n")
            } else require(record.file in writes && (backup == null || backup !in writes))
            val workFiles = checkout.map { inputs.getValue(it).file }.toSet()
            require(writes.keys.all { it == tip || it == record.file || it == backup || it in workFiles ||
                it.path == root.path + "/index" || it.path.startsWith(root.path + "/objects/") })
            checkout.removeAll { inputs.getValue(it).file !in writes }
            fun validate(bytes: ByteArray, expected: String): JSONObject {
                val state = JSONObject(bytes.toString(Charsets.UTF_8))
                val kind = state.getString("kind")
                require(kind in setOf("merge", "rebase", "revert", "cherry-pick") && state.getInt("version") == 1)
                require(state.getString("ref") == currentRef && state.getString("head") == expected)
                require(state.getString("original").matches(Regex("[0-9a-f]{40}")))
                val todo = state.getJSONArray("todo")
                require(todo.length() in 1..32 && (0 until todo.length()).all { todo.getString(it).matches(Regex("[0-9a-f]{40}")) })
                require(operation == null || operation == kind)
                operation = kind
                return state
            }
            val before = record.before?.let { validate(it, old) }
            writes[record.file]?.let {
                val after = validate(it, next)
                require(after.getString("original") == (before?.getString("original") ?: old))
            }
        } else if (workOp != null) {
            require(!stash && tag == null && targetRef == null && resetMode == null && amendFrom == null && logs.isEmpty())
            val workFiles = checkout.map { inputs.getValue(it).file }.toSet()
            val index = inputs.getValue(prefix + "index").file
            require(writes.keys.containsAll(workFiles))
            if (workOp == "gitClean") {
                require(writes.keys == workFiles && writes.values.all { it == null })
                require(checkout.all { inputs.getValue(it).before != null })
            } else {
                require(writes.keys.all { it == index || it in workFiles })
            }
        } else if (tag != null) {
            require(!stash && targetRef == null && resetMode == null && amendFrom == null && logs.isEmpty())
            val pointer = inputs.getValue(prefix + tag).file
            val packed = inputs.getValue(prefix + "packed-refs").file
            if (writes[pointer] != null) {
                require(previousRef(prefix, checkNotNull(tag)) == null)
                require(writes.keys.all { it == pointer || it.path.startsWith(root.path + "/objects/") })
            } else {
                require(writes.keys.all { it == pointer || it == packed })
                require((pointer in writes) == (inputs.getValue(prefix + tag).before != null))
                val stored = inputs.getValue(prefix + "packed-refs").before?.toString(Charsets.UTF_8)
                    ?.lineSequence()?.any { it.endsWith(" $tag") } == true
                require(stored == (packed in writes))
            }
        } else if (amendFrom != null) {
            val tip = inputs.getValue(prefix + checkNotNull(branch)).file
            require(!stash && resetMode == null && targetRef == null && tip in writes)
            require(writes.keys.all { it == tip || it.path.startsWith(root.path + "/objects/") })
        } else if (resetMode != null) {
            val ref = checkNotNull(branch)
            val old = previousRef(prefix, ref)
            val backup = inputs.getValue(prefix + "ORIG_HEAD").file
            require(old != null && writes[backup]?.toString(Charsets.UTF_8) == "$old\n")
            val workFiles = checkout.map { inputs.getValue(it).file }.toSet()
            require(writes.keys.containsAll(workFiles))
            require(writes.keys.all { it == backup || it == inputs.getValue(prefix + ref).file ||
                resetMode != "--soft" && it == inputs.getValue(prefix + "index").file ||
                resetMode == "--hard" && it in workFiles })
        } else if (stash) {
            val pointer = inputs.getValue(prefix + "refs/stash")
            val history = inputs.getValue(prefix + "logs/refs/stash")
            val workFiles = checkout.map { inputs.getValue(it).file }.toSet()
            // Index-only paths still participate in approval-time revalidation.
            if (!writes.keys.containsAll(workFiles)) {
                require(writes.keys.any { it.path == root.path + "/index" })
                checkout.removeAll { inputs.getValue(it).file !in writes }
            }
            val updating = pointer.file in writes
            require(updating == (history.file in writes))
            if (updating) {
                val before = history.before?.toString(Charsets.UTF_8).orEmpty()
                val after = writes[history.file]?.toString(Charsets.UTF_8).orEmpty()
                saving = validateStashLog(before, after)
                val oid = writes[pointer.file]?.toString(Charsets.UTF_8)
                if (after.isEmpty()) require(oid == null && writes[history.file] == null)
                else require(oid == after.trimEnd('\n').substringAfterLast('\n').split(' ')[1] + "\n")
            }
            // A standalone drop may only remove one log row and update its pointer.
            if (workFiles.isEmpty()) require(updating && !saving && writes.size == 2)
            require(writes.keys.all { it in workFiles || it == pointer.file || it == history.file ||
                it.path == root.path + "/index" || saving && it.path.startsWith(root.path + "/objects/") })
        } else if (targetRef == null) {
            require(writes.keys.count { !it.path.startsWith(root.path + "/objects/") } == 1)
        } else {
            val paths = writes.keys.map { it.path.removePrefix(root.path + "/") }
            val workFiles = checkout.map { inputs.getValue(it).file.path }.toSet()
            val pointer = if (merging) checkNotNull(branch) else "HEAD"
            if (merging) {
                require(pointer in paths)
                val source = previousRef(prefix, checkNotNull(targetRef))
                val destination = inputs.getValue(prefix + pointer).file
                require(source != null && writes[destination]?.toString(Charsets.UTF_8)?.trim() == source)
            }
            require(paths.all { (!merging && it == targetRef) || it == pointer || it == "index" || it in workFiles })
            require(paths.containsAll(workFiles))
            require(if (checkout.isEmpty()) "index" !in paths else pointer in paths && "index" in paths)
        }
        if (logs.isNotEmpty()) validateReflogs(prefix, logs)
        check(root.root.canWriteWorkspace()) { "$denied Read-only scope." }
    }

    private fun validateReflogs(prefix: String, logs: Map<String, ByteArray?>) {
        val current = checkNotNull(branch)
        val zero = "0".repeat(40)
        fun previous(ref: String) = previousRef(prefix, ref) ?: zero
        val switching = inputs.getValue(prefix + "HEAD").file in writes
        for ((ref, data) in logs) {
            val log = inputs.getValue(prefix + "logs/" + ref)
            val source = if (ref == "HEAD") current else ref
            val dest = if (ref == "HEAD" && switching) checkNotNull(targetRef) else source
            val pointer = inputs.getValue(prefix + dest).file
            if (data == null) {
                require(ref == targetRef && pointer in writes && writes[pointer] == null && log.before != null)
            } else {
                require(pointer in writes || (ref == "HEAD" && switching) || resetMode != null)
                val from = previous(source)
                val to = if (pointer in writes) checkNotNull(writes[pointer]).toString(Charsets.UTF_8).trim() else previous(dest)
                val n = log.before?.size ?: 0
                require(data.size > n && (log.before == null || data.copyOfRange(0, n).contentEquals(log.before)))
                val line = String(data, n, data.size - n, Charsets.UTF_8)
                require(line.startsWith("$from $to ") &&
                    line.matches(Regex("[0-9a-f]{40} [0-9a-f]{40} [^\\r\\n\\t]+ [0-9]+ [+-][0-9]{4}\\t[^\\r\\n]*\\n")))
            }
            writes[log.file] = data
        }
    }

    private fun validateStashLog(before: String, after: String): Boolean {
        val pattern = Regex("[0-9a-f]{40} [0-9a-f]{40} [^\n\t]+\t[^\n]*")
        fun rows(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            require(text.endsWith('\n'))
            return text.dropLast(1).split('\n').also { lines -> require(lines.all(pattern::matches)) }
        }
        val old = rows(before)
        val next = rows(after)
        if (next.size == old.size + 1) {
            require(after.startsWith(before))
            val previous = old.lastOrNull()?.substring(41, 81) ?: "0".repeat(40)
            require(next.last().startsWith(previous))
            return true
        }
        require(old.size == next.size + 1)
        val removed = next.indices.firstOrNull { old[it] != next[it] } ?: next.size
        if (removed < next.size) {
            require(next[removed] == old[removed].take(40) + old[removed + 1].drop(40))
            for (i in removed + 1 until next.size) require(next[i] == old[i + 1])
        }
        return false
    }

    fun describe(summary: JSONArray) {
        tag?.let { ref ->
            val creating = writes.any { it.key.path == checkNotNull(meta).path + "/" + ref && it.value != null }
            summary.put("git tag " + (if (creating) "" else "-d ") + ref.removePrefix("refs/tags/"))
        }
        amendFrom?.let { old ->
            val path = checkNotNull(meta).path + "/" + branch
            val next = checkNotNull(writes.entries.single { it.key.path == path }.value).toString(Charsets.UTF_8)
            summary.put("git commit --amend " + old.take(7) + " → " + next.take(7))
        }
        resetMode?.let { mode ->
            val root = checkNotNull(meta)
            val ref = writes.entries.firstOrNull { it.key.path == root.path + "/" + branch }
            val target = ref?.value?.toString(Charsets.UTF_8)?.trim() ?: "HEAD"
            summary.put("git reset $mode $target")
        }
        if (replay) summary.put("git " + (operation ?: "update history") + if (conflict) " (conflicts)" else "")
        if (workOp == "gitClean") summary.put("git clean (delete untracked entries)")
        if (workOp == "gitRestore") summary.put("git restore")
        staged.forEach { summary.put("git add " + it) }
        writes.keys.forEach { file ->
            if (!file.path.startsWith(checkNotNull(meta).path + "/objects/")) summary.put((if (writes[file] == null) "- " else "Git ") + file.label)
        }
    }

    fun verify() {
        if (!watched) return
        val root = checkNotNull(meta)
        if (targetRef != null || stash || resetMode != null || amendFrom != null || replay) check(!files.reader(root.root).exists(root.path + "/worktrees")) {
            "Branch changes are unavailable in a repository with linked worktrees."
        }
        if (!replay && files.reader(root.root).exists(root.path + "/PDSH_SEQUENCE")) {
            check(workOp == "gitRestore" || staged.isNotEmpty()) { "Complete or abort the pending Git operation first." }
        }
        checkLocks(root)
        content.verifyUnloaded(inputs.values.mapTo(mutableSetOf()) { it.file })
        verifyInputs()
    }

    private fun checkLocks(root: ShellPath) {
        val logLocks = writes.keys.filter { it.path.startsWith(root.path + "/logs/") }
            .map { it.path.removePrefix(root.path + "/") + ".lock" }
        for (lock in logLocks + listOf("ORIG_HEAD.lock", "refs/stash.lock", "logs/refs/stash.lock", "config.lock", "index.lock", "HEAD.lock", "packed-refs.lock", "MERGE_HEAD", "CHERRY_PICK_HEAD",
            "REVERT_HEAD", "rebase-apply", "rebase-merge", checkNotNull(branch) + ".lock") + listOfNotNull(targetRef?.let { "$it.lock" }, tag?.let { "$it.lock" })) {
            active()
            check(!files.reader(root.root).exists(root.path + "/" + lock)) { "Repository busy: $lock" }
        }
    }

    private fun verifyInputs(unwrittenOnly: Boolean = false) {
        for ((file, before) in inputs.values) {
            if (unwrittenOnly && file in writes) continue
            active()
            if (file in folders) {
                check(folders[file] == files.reader(file.root).listFolder(file.path).sorted()) { "Directory changed: " + file.label }
            } else check(before.contentEquals(read(file))) { "Git input changed: " + file.label }
        }
    }

    fun publish(batch: WorkspaceTransaction, observe: (String, String?) -> Unit, record: ChangeRecorder) {
        if (!hasChanges) return
        val root = checkNotNull(meta)
        val original = inputs.values.associate { it.file to it.before }
        fun order(file: ShellPath) = when {
            stash && file.path == root.path + "/refs/stash" -> if (saving) 2 else 4
            stash && file.path == root.path + "/logs/refs/stash" -> if (saving) 1 else 3
            saving && !file.path.startsWith(root.path + "/objects/") -> 3
            file.path == root.path + "/HEAD" || file.path == root.path + "/" + branch -> 3
            file.path == root.path + "/index" -> 2
            file.path == root.path + "/PDSH_SEQUENCE" -> if (conflict) 1 else 4
            file.path.startsWith(root.path + "/refs/") -> 1
            else -> 0
        }
        for ((file, data) in writes.entries.sortedBy { order(it.key) }) {
            active()
            if (data != null) batch.parents(file)
            batch.put(file, original[file], data, folder = file in folders)
        }
        // A provider write can take seconds. Refuse a Git lock acquired in
        // that window, and revalidate untouched inputs before retiring the undo
        // journal. Never reuse an approval-time listing across a provider write.
        batch.commit(beforeWrite = { file ->
            if (file in writes && file.path.startsWith(root.path + "/") &&
                !file.path.startsWith(root.path + "/objects/")) {
                check(!root.root.exists(file.path + ".lock")) { "Repository busy: " + file.label + ".lock" }
            }
        }, beforeFinish = {
            files.beginReadPhase()
            try {
                checkLocks(root)
                verifyInputs(unwrittenOnly = true)
            } finally {
                files.endReadPhase()
            }
        })
        for (key in checkout) {
            val input = inputs.getValue(key)
            if (input.file in folders) continue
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
