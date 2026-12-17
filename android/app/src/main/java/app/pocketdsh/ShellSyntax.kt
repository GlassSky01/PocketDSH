package app.pocketdsh

internal const val unsupported = "[unsupported syntax] Use supported commands or built-in file tools. No automatic escalation."
internal const val denied = "[sandbox denied]"
internal fun shellFailure(error: Throwable, approval: String?): Pair<String, String> {
    val message = error.message.orEmpty()
    return when {
        approval == "rejected" -> "SANDBOX_REJECTED" to "[approval rejected] Do not retry this action or work around the rejection."
        error is ToolTimeoutError -> error.code to "[timed out after ${error.budgetMs}ms] Check for partial changes before retrying."
        error is SecurityException || message.startsWith(denied) ->
            "SANDBOX_DENIED" to "$denied ${message.removePrefix(denied).trim()} Stay within the current grants."
        message == unsupported -> "SHELL_UNSUPPORTED" to unsupported
        message.startsWith("[limit]") -> "SHELL_LIMIT" to message
        else -> "SHELL_COMMAND_ERROR" to "[command error] ${message.ifBlank { "Invalid command or arguments." }} Check arguments before retrying."
    }
}

internal class ShellState(var cwd: String = ".", val env: MutableMap<String, String> = mutableMapOf()) {
    fun snapshot() = ShellState(cwd, env.toMutableMap())
}

internal data class ShellLine(val condition: String, val stages: List<List<String>>, val redirect: String?, val target: String?) {
    val writes = target != null || stages.any {
        it.first() in setOf("mkdir", "touch", "cp", "mv", "rm") ||
            it.first() == "sed" && it.getOrNull(1) == "-i"
    }
}

// These sentinels exist only in parsed words. Substituted values are never parsed as shell syntax.
private const val DOLLAR = '\u0001'
private const val STAR = '\u0002'
private const val QUESTION = '\u0003'
private val variable = Regex("$DOLLAR([A-Za-z_][A-Za-z0-9_]*)\u0000")
internal fun expandWord(word: String, state: ShellState): String {
    val text = variable.replace(word) {
        val name = it.groupValues[1]
        if (name == "PWD") state.cwd else state.env[name] ?: error("Undefined variable: $name")
    }
    require(text.length <= 16384) { "Expanded word too long." }
    return text
}
internal fun literal(word: String) = word.replace(STAR, '*').replace(QUESTION, '?')
internal fun wildcard(word: String) = STAR in word || QUESTION in word

// Single-component * and ? matching without regular-expression backtracking.
internal fun shellMatch(pattern: String, name: String): Boolean {
    var i = 0
    var j = 0
    var star = -1
    var retry = 0
    while (j < name.length) {
        when {
            pattern.getOrNull(i) == STAR -> { star = i++; retry = j }
            pattern.getOrNull(i) == QUESTION || pattern.getOrNull(i) == name[j] -> { i++; j++ }
            star >= 0 -> { i = star + 1; j = ++retry }
            else -> return false
        }
    }
    return pattern.drop(i).all { it == STAR }
}
internal fun patternWord(word: String) = word.replace('*', STAR).replace('?', QUESTION)

internal fun parseShell(command: String): List<ShellLine> {
    require(command.isNotBlank() && command.length <= 16384 && command.none { it <= QUESTION }) { unsupported }
    val lines = mutableListOf<ShellLine>()
    val stages = mutableListOf<List<String>>()
    val words = mutableListOf<String>()
    val word = StringBuilder()
    var started = false
    var quote: Char? = null
    var redirect: String? = null
    var condition = ";"
    var count = 0
    fun flush() {
        if (started) {
            require(++count <= 256) { "Too many shell arguments." }
            words.add(word.toString())
        }
        started = false
        word.clear()
    }
    fun stage() {
        require(words.isNotEmpty() && stages.size < 8 && redirect == null) { unsupported }
        require(words.first().matches(Regex("[a-z][a-z0-9]*"))) { unsupported }
        stages.add(words.toList())
        words.clear()
    }
    fun finish(next: String) {
        if (redirect == null) stage() else require(words.size == 1) { unsupported }
        require(lines.size < 16) { "At most 16 commands per call." }
        lines.add(ShellLine(condition, stages.toList(), redirect, words.singleOrNull()))
        stages.clear()
        words.clear()
        condition = next
        redirect = null
    }
    var i = 0
    while (i < command.length) {
        val c = command[i++]
        when {
            c == quote -> quote = null
            quote == '\'' -> word.append(c)
            c == '\\' && quote == null -> {
                require(i < command.length) { unsupported }
                started = true
                word.append(command[i++])
            }
            c == '$' -> {
                val braced = command.getOrNull(i) == '{'
                if (braced) i++
                val start = i
                while (i < command.length && (command[i].isLetterOrDigit() || command[i] == '_')) i++
                val name = command.substring(start, i)
                require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && (!braced || command.getOrNull(i++) == '}')) { unsupported }
                started = true
                word.append(DOLLAR).append(name).append('\u0000')
            }
            c == '`' || c == '\r' || c == '\n' -> throw IllegalArgumentException(unsupported)
            quote != null -> word.append(c)
            c == '\'' || c == '"' -> { started = true; quote = c }
            c.isWhitespace() -> flush()
            c in ";&|>" -> {
                require(!(c == '>' && started && word.all { it.isDigit() })) { unsupported }
                flush()
                val op = if (command.getOrNull(i) == c) { i++; "$c$c" } else c.toString()
                when (op) {
                    ">", ">>" -> { stage(); redirect = op }
                    "|" -> stage()
                    ";", "&&", "||" -> finish(op)
                    else -> throw IllegalArgumentException(unsupported)
                }
            }
            c in "<(){}[]#" -> throw IllegalArgumentException(unsupported)
            else -> { started = true; word.append(when (c) { '*' -> STAR; '?' -> QUESTION; else -> c }) }
        }
    }
    require(quote == null) { unsupported }
    flush()
    if (words.isNotEmpty() || stages.isNotEmpty() || condition != ";") finish(";")
    require(lines.isNotEmpty()) { unsupported }
    return lines
}
