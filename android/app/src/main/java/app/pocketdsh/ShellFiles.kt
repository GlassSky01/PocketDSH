package app.pocketdsh

import org.json.JSONObject

internal data class ShellPath(val root: WorkspaceStorage, val path: String, val label: String)
internal typealias ChangeRecorder = (String, WorkspaceChanges.Version, WorkspaceChanges.Version) -> Unit

internal class ShellFiles(
    private val workspace: WorkspaceStorage?, private val home: WorkspaceStorage?,
    private val state: ShellState, private val writable: Boolean, private val active: () -> Unit,
    private val observe: (String, String?) -> Unit, private val record: ChangeRecorder,
    private val recovery: java.io.File? = null,
    private val historyOwner: WorkspaceHistory.Owner? = null
) {
    private val views = mutableMapOf<WorkspaceStorage, WorkspaceStorage>()

    fun beginReadPhase() {
        check(views.isEmpty())
        for (storage in listOfNotNull(workspace, home)) {
            if (storage is DocumentWorkspaceStorage) views[storage] = storage.readView()
        }
    }

    fun endReadPhase() = views.clear()
    fun reader(root: WorkspaceStorage) = views[root] ?: root

    private var entries = 0
    private var bytes = 0
    private var writes = 0

    fun resolve(raw: String): ShellPath {
        active()
        require(raw.isNotBlank() && !raw.startsWith("/") && !wildcard(raw)) { "$denied Expected a relative path or ~/.dsh." }
        val explicit = raw == "~/.dsh" || raw.startsWith("~/.dsh/")
        val global = explicit || state.cwd == "~/.dsh" || state.cwd.startsWith("~/.dsh/")
        val parts = mutableListOf<String>()
        val base = if (explicit) "." else state.cwd.removePrefix("~/.dsh").removePrefix("/")
        for (part in (base + "/" + if (explicit) raw.removePrefix("~/.dsh") else raw).split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    require(parts.isNotEmpty()) { "$denied Cannot leave the granted directory." }
                    parts.removeAt(parts.lastIndex)
                }
                else -> { require(validPathPart(part)) { "$denied Invalid path." }; parts.add(part) }
            }
        }
        val path = parts.joinToString("/").ifEmpty { "." }
        require(path.length <= 4096 && (global || !path.startsWith("~"))) { "$denied Invalid path." }
        val root = checkNotNull(if (global) home else workspace) { "$denied Directory unavailable." }
        return ShellPath(root, path, if (global) if (path == ".") "~/.dsh" else "~/.dsh/$path" else path)
    }

    fun list(raw: String, limit: Int = 5000): List<String> {
        val dir = resolve(raw)
        val result = reader(dir.root).listFolder(dir.path)
        entries += result.size
        require(entries <= limit) { "Directory limit exceeded." }
        return result.sorted()
    }

    fun expand(raw: String): List<String> {
        if (!wildcard(raw)) return listOf(raw)
        val prefix = raw.substringBeforeLast('/', "")
        val mask = raw.substringAfterLast('/')
        require(!raw.startsWith("/") && !wildcard(prefix) && mask.length <= 256) { unsupported }
        val matches = list(prefix.ifEmpty { "." }).map { it.removeSuffix("/") }.filter {
            (!it.startsWith('.') || mask.startsWith('.')) && shellMatch(mask, it)
        }
        require(matches.isNotEmpty() && matches.size <= 64) { "Pattern must match 1 to 64 entries." }
        return matches.map { if (prefix.isEmpty()) it else "$prefix/$it" }
    }

    fun stream(input: List<ShellPath>, sink: java.io.OutputStream, checkActive: () -> Unit) {
        val buffer = ByteArray(32768)
        var budget = 64L * 1024 * 1024
        for (file in input) {
            checkActive()
            require(file.path != ".")
            val small = java.io.ByteArrayOutputStream()
            var size = 0
            reader(file.root).open(file.path).use { source ->
                while (true) {
                    checkActive()
                    val n = source.read(buffer)
                    if (n < 0) break
                    budget -= n
                    size += n
                    require(budget >= 0) { "[limit] Pipeline input exceeds 64 MiB." }
                    if (size <= FILTER_LIMIT) small.write(buffer, 0, n)
                    try {
                        sink.write(buffer, 0, n)
                    } catch (e: java.io.IOException) {
                        checkActive()
                        if (e.message.orEmpty().contains("EPIPE") || e.message.orEmpty().contains("Broken pipe")) return
                        throw e
                    }
                }
            }
            if (size <= FILTER_LIMIT) {
                val text = runCatching { WorkspaceFiles.readText(small.toByteArray().inputStream(), FILTER_LIMIT) }.getOrNull()
                if (text != null) observe(file.label, text)
            }
        }
    }

    fun read(file: ShellPath, remember: Boolean = true): String {
        active()
        require(file.path != ".") { "Expected a regular file." }
        if (!reader(file.root).exists(file.path)) throw java.io.FileNotFoundException(file.label)
        val text = reader(file.root).open(file.path).use { WorkspaceFiles.readText(it, FILTER_LIMIT) }
        bytes += text.toByteArray().size
        require(bytes <= 1048576) { "Shell input exceeds 1 MiB." }
        if (remember) observe(file.label, text)
        return text
    }

    /** Script snapshots have an independent aggregate byte budget. */
    fun scriptBytes(file: ShellPath): ByteArray? {
        active()
        require(file.path != ".")
        val source = reader(file.root)
        val stream = when {
            source is DocumentWorkspaceStorage -> source.openIfPresent(file.path) ?: return null
            source.exists(file.path) -> source.open(file.path)
            else -> return null
        }
        return stream.use { it.readBounded(SCRIPT_FILE_LIMIT, active) }
    }

    fun prior(file: ShellPath): String? = if (reader(file.root).exists(file.path)) read(file, false) else null

    private fun mutation(file: ShellPath) {
        active()
        check(writable && file.path != "." && file.root.canWriteWorkspace()) { "$denied Write access required." }
        require(++writes <= 32) { "Shell mutation limit exceeded." }
    }

    private fun transaction() = WorkspaceTransaction(checkNotNull(recovery) { "No undo directory for this command." }, active).retain(historyOwner)

    private data class Edit(val file: ShellPath, val before: ByteArray?, val after: ByteArray?)

    // The destination and the source of mv belong to one command. Publish
    // observations and diff events only when both operations have succeeded.
    private fun commit(vararg edits: Edit) = synchronized(WorkspaceFiles) {
        val batch = transaction()
        for ((file, before, after) in edits) {
            mutation(file)
            batch.put(file, before, after)
        }
        batch.commit()
        for ((file, before, after) in edits) {
            val version = WorkspaceChanges.version(after)
            observe(file.label, (version as? WorkspaceChanges.Version.Text)?.content)
            record(file.label, WorkspaceChanges.version(before), version)
        }
    }

    fun save(file: ShellPath, before: String?, text: String) =
        commit(Edit(file, before?.toByteArray(), WorkspaceFiles.textBytes(text, FILTER_LIMIT)))

    private fun contents(file: ShellPath): ByteArray =
        file.root.readBounded(file.path, BinaryFiles.FILE_LIMIT, active)

    fun priorBytes(file: ShellPath): ByteArray? {
        require(file.path != ".") { "$denied Cannot modify a root." }
        return if (file.root.exists(file.path)) contents(file) else null
    }

    fun redirect(file: ShellPath, before: ByteArray?, append: Boolean, produce: (java.io.OutputStream) -> Unit) {
        val sink = object : java.io.ByteArrayOutputStream() {
            private fun limit(length: Int) {
                require(length <= BinaryFiles.FILE_LIMIT - size()) { "[limit] File exceeds 16 MiB." }
            }
            override fun write(b: Int) { limit(1); super.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { limit(len); super.write(b, off, len) }
        }
        if (append && before != null) sink.write(before)
        produce(sink)
        commit(Edit(file, before, sink.toByteArray()))
    }

    fun modify(op: String, args: List<String>) {
        val parents = op == "mkdir" && args.firstOrNull() == "-p"
        val operands = if (parents) args.drop(1) else args
        require(operands.isNotEmpty() && operands.none { it.startsWith("-") || wildcard(it) }) { unsupported }
        require(operands.size == if (op == "cp" || op == "mv") 2 else 1) { unsupported }
        val file = resolve(operands.first())
        require(file.path != ".") { "$denied Cannot modify a root." }
        when (op) {
            "mkdir" -> synchronized(WorkspaceFiles) {
                mutation(file)
                val existed = parents && file.root.exists(file.path)
                val batch = transaction()
                if (!parents) batch.put(file, null, ByteArray(0), folder = true)
                else {
                    val parts = workspacePath(file.path)
                    require(parts.size <= 24) { "[limit] Depth limit exceeded." }
                    var current = ""
                    for (part in parts) {
                        active()
                        current = if (current.isEmpty()) part else "$current/$part"
                        if (file.root.exists(current)) file.root.listFolder(current)
                        else {
                            val label = if (file.root === home) "~/.dsh/$current" else current
                            batch.put(ShellPath(file.root, current, label), null, ByteArray(0), folder = true)
                        }
                    }
                }
                batch.commit()
                if (!parents || !existed) record(file.label + "/", WorkspaceChanges.Version.Missing, WorkspaceChanges.Version.Text(""))
            }
            "touch" -> {
                if (!file.root.exists(file.path)) save(file, null, "")
                else error("Updating timestamps is unavailable for this storage provider.")
            }
            "rm" -> commit(Edit(file, contents(file), null))
            "cp", "mv" -> synchronized(WorkspaceFiles) {
                val target = resolve(operands.last())
                require(file.root === target.root && file.path != target.path && target.path != ".") { "$denied Use distinct files within one root." }
                val content = contents(file)
                val prior = priorBytes(target)
                val copy = Edit(target, prior, content)
                if (op == "mv") commit(copy, Edit(file, content, null))
                else {
                    commit(copy)
                    (WorkspaceChanges.version(content) as? WorkspaceChanges.Version.Text)?.let { observe(file.label, it.content) }
                }
            }
        }
    }

    fun browse(op: String, args: List<String>): String {
        val rest = args.toMutableList()
        val flags = if (op == "ls" && rest.firstOrNull()?.matches(Regex("-[la]+")) == true) rest.removeAt(0) else ""
        val start = if (rest.isNotEmpty() && !rest.first().startsWith("-")) rest.removeAt(0) else "."
        var mask = "*"
        var type = ""
        while (rest.isNotEmpty()) {
            require(op == "find" && rest.size >= 2) { unsupported }
            when (rest.removeAt(0)) {
                "-name" -> mask = literal(rest.removeAt(0))
                "-type" -> type = rest.removeAt(0).also { require(it == "d" || it == "f") }
                else -> error(unsupported)
            }
        }
        require(mask.length <= 256)
        val out = StringBuilder()
        fun walk(path: String, depth: Int) {
            require(depth <= 24) { "Depth limit exceeded." }
            for (name in list(path)) {
                active()
                val dir = name.endsWith('/')
                val leaf = name.removeSuffix("/")
                val child = "$path/$leaf"
                if (op == "ls" && 'a' !in flags && name.startsWith('.')) continue
                if ((type.isEmpty() || (type == "d") == dir) && shellMatch(patternWord(mask), leaf)) {
                    when (op) {
                        "ls" -> {
                            if ('l' in flags) {
                                val f = resolve(child)
                                out.append(if (dir) "dir" else "file").append('\t')
                                    .append(f.root.modifiedAt(f.path) ?: "-").append('\t')
                            }
                            out.appendLine(name)
                        }
                        "tree" -> out.append("  ".repeat(depth)).appendLine(name)
                        else -> out.appendLine(child)
                    }
                    require(out.length <= FILTER_LIMIT) { "Directory output too large." }
                }
                if (dir && op != "ls") walk(child, depth + 1)
            }
        }
        walk(start.removeSuffix("/").ifEmpty { start }, 0)
        return out.toString()
    }

    fun recursive(pattern: String, base: String): String {
        val dir = resolve(base)
        return searchFiles(dir.root, dir.path, dir.label.startsWith("~/.dsh"), "grep",
            JSONObject().put("pattern", pattern), active)
    }
}
