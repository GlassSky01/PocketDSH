package app.pocketdsh

import org.json.JSONObject

private const val unsupported = "Unsupported sandbox syntax. Use file tools or request sandbox_permissions=danger-full-access with justification if permitted."
private data class Stage(val args: List<String>, val file: String? = null)
private data class Sink(val path: String, val append: Boolean)

/** Parse a small data-flow language. The original command is never evaluated by sh. */
internal class WorkspaceShell(command: String, private val workspace: WorkspaceStorage?, private val home: WorkspaceStorage?) {
    private val stages = mutableListOf<Stage>()
    private var sink: Sink? = null
    val writes get() = sink != null

    init {
        require(command.isNotBlank() && command.length <= 16384 && '\u0000' !in command)
        val words = mutableListOf<String>()
        val word = StringBuilder()
        var started = false
        var quote: Char? = null
        var escape = false
        var redirect: Boolean? = null
        fun flush() {
            if (started) words.add(word.toString())
            started = false
            word.clear()
        }
        var i = 0
        while (i < command.length) {
            val c = command[i++]
            when {
                escape -> { word.append(c); escape = false }
                c == quote -> quote = null
                c == '\\' && quote == null -> { escape = true; started = true }
                quote == '\'' -> word.append(c)
                c in "$`\n\r" -> throw IllegalArgumentException(unsupported)
                quote != null -> word.append(c)
                c == '\'' || c == '"' -> { started = true; quote = c }
                c == ' ' || c == '\t' -> flush()
                c == '|' || c == '>' -> {
                    require(redirect == null && sink == null && !(c == '>' && started && word.all { it.isDigit() })) { unsupported }
                    flush()
                    stage(words)
                    words.clear()
                    if (c == '>') {
                        redirect = command.getOrNull(i) == '>'
                        if (redirect) i++
                    }
                }
                c in ";&<(){}*?[]#" -> throw IllegalArgumentException(unsupported)
                else -> { word.append(c); started = true }
            }
        }
        require(!escape && quote == null) { unsupported }
        flush()
        if (redirect == null) stage(words) else {
            require(sink == null && words.size == 1) { unsupported }
            sink = Sink(words.single(), redirect)
        }
    }

    private fun stage(words: List<String>) {
        require(words.isNotEmpty() && stages.size < 8 && sink == null) { unsupported }
        val op = words.first()
        val args = words.drop(1).toMutableList()
        fun take(): String {
            require(args.isNotEmpty()) { unsupported }
            return args.removeAt(0)
        }
        val filter = mutableListOf(op)
        when (op) {
            "echo" -> { require(stages.isEmpty() && args.firstOrNull()?.startsWith("-") != true) { unsupported }; filter.addAll(args); args.clear() }
            "pwd" -> require(stages.isEmpty() && args.isEmpty()) { unsupported }
            "ls" -> require(stages.isEmpty()) { unsupported }
            "cat" -> Unit
            "grep" -> {
                val flags = if (args.firstOrNull()?.matches(Regex("-[inFvErR]+")) == true) take() else ""
                if (flags == "-r" || flags == "-R" || flags == "-rn" || flags == "-nr") {
                    require(stages.isEmpty()) { unsupported }
                    filter[0] = "recursive"
                } else if (flags.isNotEmpty()) {
                    require(!flags.contains('r', true)) { unsupported }
                    filter.add(flags)
                }
                filter.add("-e")
                filter.add(take())
            }
            "sed" -> {
                val inplace = args.firstOrNull() == "-i"
                if (inplace) take()
                val expression = take()
                require(expression.matches(Regex("s/[^/\\r\\n]+/[^/\\r\\n]*/g?")) &&
                    !expression.contains('\\')) { "Only simple sed s/old/new/g substitutions are supported." }
                filter.add(expression)
                if (inplace) {
                    require(stages.isEmpty() && args.size == 1) { unsupported }
                    sink = Sink(args.single(), false)
                }
            }
            "head", "tail" -> if (args.firstOrNull() == "-n") {
                filter.add(take())
                filter.add(take().also { require(it.toIntOrNull() in 0..100000) { unsupported } })
            }
            "wc", "sort", "uniq" -> {
                val flags = when (op) { "wc" -> "-[clwm]+"; "sort" -> "-[nru]+"; else -> "-[cd]+" }
                if (args.firstOrNull()?.matches(Regex(flags)) == true) filter.add(take())
            }
            else -> throw IllegalArgumentException(unsupported)
        }
        require(args.isEmpty() || (stages.isEmpty() && args.size == 1 && !args.single().startsWith("-"))) { unsupported }
        stages.add(Stage(filter, args.singleOrNull()))
    }

    private fun resolve(raw: String, folder: Boolean = false): Triple<WorkspaceStorage, String, String> {
        require(!raw.startsWith("/") && raw.isNotBlank()) { "Only relative workspace paths and ~/.dsh are available." }
        val key = if (folder) "path" else "name"
        val args = JSONObject().put(key, raw)
        val route = FileRoute.resolve(workspace, home, if (folder) "list_workspace_folder" else "read", args)
        val path = args.getString(key)
        return Triple(route.root, path, route.display(path))
    }

    fun execute(writable: Boolean, active: () -> Unit, filter: (List<String>, String) -> FilterResult,
                record: (String, WorkspaceChanges.Version, WorkspaceChanges.Version) -> Unit): WorkspaceMcp.Result {
        active()
        val destination = sink?.let {
            check(writable) { "Sandbox is read-only." }
            resolve(it.path).also { target -> check(target.first.canWriteWorkspace()) { "Android grant is read-only." } }
        }
        val before = destination?.let { (root, path) ->
            if (root.exists(path)) root.open(path).use { WorkspaceFiles.readText(it, FILTER_LIMIT) } else null
        }
        var text = ""
        for (stage in stages) {
            active()
            val args = stage.args
            text = when (args.first()) {
                "echo" -> args.drop(1).joinToString(" ") + "\n"
                "pwd" -> if (workspace != null) ".\n" else "~/.dsh\n"
                "ls" -> {
                    val (root, path) = resolve(stage.file ?: if (workspace == null) "~/.dsh" else ".", true)
                    root.listFolder(path).joinToString("\n", postfix = "\n")
                }
                "recursive" -> TextTools(workspace, home, active = active).call("grep",
                    JSONObject().put("pattern", args.last()).put("path", stage.file ?: if (workspace == null) "~/.dsh" else "."), {}, { _, _, _ -> })
                else -> {
                    stage.file?.let {
                        val (root, path) = resolve(it)
                        text = if (root === destination?.first && path == destination.second) checkNotNull(before)
                            else root.open(path).use { stream -> WorkspaceFiles.readText(stream, FILTER_LIMIT) }
                    }
                    val result = filter(args, text)
                    if (result.code != 0) return WorkspaceMcp.Result("Exit code: " + result.code + "\n" + result.text, true)
                    result.text
                }
            }
            require(text.toByteArray().size <= FILTER_LIMIT) { "Sandbox output exceeds 128 KiB." }
        }
        active()
        if (destination != null) {
            val (root, path, label) = destination
            val after = (if (sink?.append == true) before.orEmpty() else "") + text
            WorkspaceFiles.writeText(root, path, after, FILTER_LIMIT, {
                check(it == before) { "File changed during sandbox command." }
                active()
            }) { record(label, it, WorkspaceChanges.Version.Text(after)) }
            text = ""
        }
        return WorkspaceMcp.Result("Exit code: 0\n" + text, false)
    }
}
