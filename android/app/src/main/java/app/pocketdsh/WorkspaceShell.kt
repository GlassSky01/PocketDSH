package app.pocketdsh

import java.util.concurrent.TimeUnit

internal fun shellResult(status: Int, output: String): WorkspaceMcp.Result {
    val body = output.ifEmpty { "(no output)" }
    return WorkspaceMcp.Result(if (status == 0) body else body.removeSuffix("\n") + "\n[exit code: $status]", status != 0)
}

/** Only validated arguments reach an isolated filter. No original command string reaches a shell. */
internal class WorkspaceShell(
    command: String, private val workspace: WorkspaceStorage?, private val home: WorkspaceStorage?,
    private val state: ShellState = ShellState(if (workspace == null) "~/.dsh" else "."),
    private val observe: (String, String?) -> Unit = { _, _ -> },
    private val historyOwner: WorkspaceHistory.Owner? = null,
    private val stream: ((StreamPlan, ShellFiles, () -> Unit) -> FilterResult)? = null
) {
    private val lines = parseShell(command)
    val writes = lines.any { it.writes }
    // Decide before executing any stage. A late retry could duplicate earlier writes.
    val needsInterpreter = lines.any { line -> line.stages.any { stage ->
        val args = stage.drop(1)
        val options = args.filter { it.startsWith('-') }
        val first = options.firstOrNull().orEmpty()
        when (stage.first()) {
            "awk" -> !args.any { it.contains("system(") }
            "sed" -> options.any { it != "-i" } || args.none { it.matches(Regex("s/[^/\\r\\n]+/[^/\\r\\n]*/g?")) } ||
                args.any { '\\' in it }
            "grep" -> options.size > 1 || first.isNotEmpty() && !first.matches(Regex("-(?:[inFvEcw]+|rn?|nr|R)"))
            "head", "tail" -> options.size > 1 || first.isNotEmpty() && first != "-n" && !first.matches(Regex("-[0-9]{1,5}")) || args.any { it.startsWith('+') }
            "sort" -> options.size > 1 || first.isNotEmpty() && !first.matches(Regex("-[nru]+"))
            "uniq" -> options.size > 1 || first.isNotEmpty() && !first.matches(Regex("-[cd]+"))
            "wc" -> options.size > 1 || first.isNotEmpty() && !first.matches(Regex("-[clwm]+"))
            "cut", "tr" -> first.startsWith("--")
            "base64", "md5sum", "sha1sum", "sha256sum", "strings", "tac", "nl" ->
                options.isNotEmpty() || line.stages.first().first() !in streamPrograms ||
                    line.stages.any { it.first() !in streamPrograms }
            "cat", "echo" -> options.isNotEmpty()
            "ls" -> options.size > 1 || first.isNotEmpty() && !first.matches(Regex("-[la]+"))
            "find" -> options.size > 1 || first.isNotEmpty() && first !in setOf("-name", "-type")
            "diff" -> options.size > 1 || first.isNotEmpty() && first != "-u"
            else -> false
        }
    } }
    private val builtins = setOf("pwd", "cd", "export", "unset", "echo", "ls", "find", "tree", "mkdir", "touch", "rm", "mv", "cp", "diff")
    init {
        for (line in lines) for ((index, words) in line.stages.withIndex()) {
            val op = words.first()
            require(if (op in builtins) index == 0 else op in filterNames || op in streamPrograms) { unsupported }
            if (op in setOf("cd", "export", "unset", "mkdir", "touch", "rm", "mv", "cp")) {
                require(line.stages.size == 1 && line.target == null) { unsupported }
            }
        }
    }

    fun execute(writable: Boolean, recovery: java.io.File, active: () -> Unit, filter: (List<String>, String) -> FilterResult,
                record: ChangeRecorder): WorkspaceMcp.Result {
        check(!writes || writable) { "$denied Read-only scope." }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        fun checkActive() {
            active()
            if (System.nanoTime() >= deadline) throw ToolTimeoutError(60000)
        }
        checkActive()
        if (writes) WorkspaceTransaction.recover(recovery, workspace, home, writable)
        val files = ShellFiles(workspace, home, state, writable, ::checkActive, observe, record, recovery, historyOwner)
        val out = StringBuilder()
        var code = 0
        for (line in lines) {
            checkActive()
            if (line.condition == "&&" && code != 0 || line.condition == "||" && code == 0) continue
            val result = try {
                pipeline(line, files, ::checkActive, filter)
            } catch (e: java.io.IOException) {
                FilterResult(1, "[stderr]\n" + e.message + "\n")
            }
            code = result.code
            out.append(result.text)
            require(out.length <= FILTER_LIMIT) { "[limit] Combined output too large." }
        }
        checkActive()
        require(out.toString().toByteArray().size <= FILTER_LIMIT) { "[limit] Combined output too large." }
        return shellResult(code, out.toString())
    }

    private fun pipeline(line: ShellLine, files: ShellFiles, active: () -> Unit,
                         filter: (List<String>, String) -> FilterResult): FilterResult {
        var target = line.target?.let { files.resolve(expandWord(it, state)) }
        val single = line.stages.singleOrNull()
        if (target != null && single != null && single.first() == "cat" && single.size > 1) {
            val args = single.drop(1).map { expandWord(it, state) }
            require(args.sumOf { it.length } <= 16384 && args.none { it.startsWith("-") }) { unsupported }
            val sources = args.flatMap(files::expand).map(files::resolve)
            require(sources.size in 1..64)
            files.redirect(target, files.priorBytes(target), line.redirect == ">>") { files.stream(sources, it, active) }
            return FilterResult(0, "")
        }
        if (stream != null) {
            val plan = StreamPlan.parse(line, state, files)
            if (plan != null) {
                val previous = target?.let(files::priorBytes)
                val result = stream.invoke(plan, files, active)
                if (result.code != 0 || target == null) return result
                active()
                files.redirect(target, previous, line.redirect == ">>") { it.write(result.raw ?: result.text.toByteArray()) }
                return FilterResult(0, result.diagnostics)
            }
        }
        var before = target?.let(files::prior)
        var text = ""
        for ((index, words) in line.stages.withIndex()) {
            active()
            val op = words.first()
            val args = words.drop(1).map { expandWord(it, state) }.toMutableList()
            require(args.sumOf { it.length } <= 16384) { "Expanded command too large." }
            fun take(): String {
                require(args.isNotEmpty()) { unsupported }
                return literal(args.removeAt(0))
            }
            fun flags(pattern: String): String =
                if (args.firstOrNull()?.matches(Regex(pattern)) == true) take() else ""
            if (op in builtins) {
                val result = builtin(op, args, files)
                if (result.code != 0) return result
                text = result.text
            } else {
                val argv = mutableListOf(op)
                when (op) {
                    "grep" -> {
                        val opts = flags("-[inFvErR]+")
                        if (opts.contains('r', true)) {
                            require(index == 0 && opts.matches(Regex("-(rn?|nr|R)")) && args.size in 1..2) { unsupported }
                            text = files.recursive(take(), args.singleOrNull() ?: ".")
                            if (text == "No matches found") return FilterResult(1, "")
                            require(text.toByteArray().size <= FILTER_LIMIT)
                            continue
                        }
                        if (opts.isNotEmpty()) argv.add(opts)
                        argv.add("-e")
                        argv.add(take())
                    }
                    "sed" -> {
                        val inplace = words.getOrNull(1) == "-i"
                        if (inplace) take()
                        val expression = take()
                        require(expression.matches(Regex("s/[^/\\r\\n]+/[^/\\r\\n]*/g?")) && '\\' !in expression) { unsupported }
                        argv.add(expression)
                        if (inplace) {
                            require(index == 0 && line.stages.size == 1 && target == null && args.size == 1) { unsupported }
                            target = files.resolve(args.single())
                            before = files.prior(target)
                        }
                    }
                    "head", "tail" -> if (args.firstOrNull() == "-n") {
                        argv.add(take())
                        argv.add(take().also { require(it.toIntOrNull() in 0..100000) { unsupported } })
                    }
                    "wc", "sort", "uniq" -> {
                        val f = flags(when (op) { "wc" -> "-[clwm]+"; "sort" -> "-[nru]+"; else -> "-[cd]+" })
                        if (f.isNotEmpty()) argv.add(f)
                    }
                    "cut" -> {
                        if (args.firstOrNull()?.startsWith("-d") == true) {
                            val opt = take()
                            val delimiter = if (opt == "-d") take() else opt.drop(2)
                            require(delimiter.length == 1) { unsupported }
                            argv.addAll(listOf("-d", delimiter))
                        }
                        val opt = take()
                        require(opt.take(2) in listOf("-f", "-c", "-b")) { unsupported }
                        val fields = if (opt.length == 2) take() else opt.drop(2)
                        require(fields.matches(Regex("[0-9,-]{1,64}"))) { unsupported }
                        argv.addAll(listOf(opt.take(2), fields))
                    }
                    "tr" -> {
                        val opt = flags("-[ds]+")
                        if (opt.isNotEmpty()) argv.add(opt)
                        repeat(if ('d' in opt) 1 else 2) { argv.add(take().also { require(!it.startsWith("-")) { unsupported } }) }
                        require(args.isEmpty()) { unsupported }
                    }
                    "awk" -> {
                        if (args.firstOrNull() == "-F") {
                            argv.add(take())
                            argv.add(take().also { require(it.length == 1) { unsupported } })
                        }
                        val expression = take()
                        require(expression.matches(Regex("""\{\s*print\s+(\$[0-9]{1,3}|NR|NF)(\s*,\s*(\$[0-9]{1,3}|NR|NF))*\s*\}"""))) {
                            "Only awk field projections such as {print $1} are supported."
                        }
                        argv.add(expression)
                    }
                }
                if (args.isNotEmpty()) {
                    require(index == 0 && args.none { it.startsWith("-") }) { unsupported }
                    val inputs = args.flatMap(files::expand)
                    require(inputs.size <= 64)
                    text = buildString {
                        for (raw in inputs) {
                            val file = files.resolve(raw)
                            append(if (file == target) checkNotNull(before) else files.read(file))
                            require(length <= FILTER_LIMIT) { "[limit] Combined input too large." }
                        }
                    }
                }
                require(text.toByteArray().size <= FILTER_LIMIT) { "[limit] Filter input exceeds 128 KiB." }
                val result = filter(argv, text)
                if (result.code != 0) return result
                text = result.text
            }
            require(text.toByteArray().size <= FILTER_LIMIT) { "[limit] Sandbox output exceeds 128 KiB." }
        }
        active()
        if (target != null) {
            files.save(target, before, (if (line.redirect == ">>") before.orEmpty() else "") + text)
            text = ""
        }
        return FilterResult(0, text)
    }

    private fun builtin(op: String, args: List<String>, files: ShellFiles): FilterResult {
        when (op) {
            "pwd" -> { require(args.isEmpty()); return FilterResult(0, state.cwd + "\n") }
            "cd" -> {
                require(args.size == 1) { unsupported }
                val path = files.resolve(args.single())
                path.root.listFolder(path.path)
                state.cwd = path.label
            }
            "export", "unset" -> {
                val value = literal(args.single())
                val name = value.substringBefore('=')
                require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")) && name != "PWD") { unsupported }
                if (op == "unset") { require(name == value); state.env.remove(name) }
                else {
                    require('=' in value && value.length <= 2048 && (state.env.size < 32 || name in state.env))
                    state.env[name] = value.substringAfter('=')
                }
            }
            "echo" -> {
                require(args.firstOrNull()?.startsWith("-") != true) { unsupported }
                return FilterResult(0, args.joinToString(" ", postfix = "\n") { literal(it) })
            }
            "ls", "find", "tree" -> return FilterResult(0, files.browse(op, args))
            "diff" -> {
                val names = args.drop(if (args.firstOrNull() == "-u") 1 else 0)
                require(names.size == 2 && names.none { it.startsWith("-") }) { unsupported }
                val (a, b) = names.map { files.read(files.resolve(it)) }
                if (a == b) return FilterResult(0, "")
                val out = buildString {
                    appendLine("--- " + names[0]); appendLine("+++ " + names[1])
                    val left = a.removeSuffix("\n").split('\n').takeUnless { a.isEmpty() }.orEmpty()
                    val right = b.removeSuffix("\n").split('\n').takeUnless { b.isEmpty() }.orEmpty()
                    appendLine("@@ -" + (if (left.isEmpty()) 0 else 1) + "," + left.size + " +" +
                        (if (right.isEmpty()) 0 else 1) + "," + right.size + " @@")
                    for ((sign, lines, body) in listOf(Triple("-", left, a), Triple("+", right, b))) {
                        lines.forEach { appendLine(sign + it) }
                        if (body.isNotEmpty() && !body.endsWith('\n')) appendLine("\\ No newline at end of file")
                    }
                }
                return FilterResult(1, out)
            }
            else -> files.modify(op, args)
        }
        return FilterResult(0, "")
    }
}
