package app.pocketdsh

internal data class TextChange(val path: String, val before: String?, val after: String?)

/** Plan every hunk against the original text before opening any output stream. */
internal fun planPatch(input: String, load: (String) -> String?): List<TextChange> {
    val lines = input.trimEnd('\r', '\n').lines()
    fun invalid(reason: String): Nothing = error("PATCH_INVALID: $reason")
    if (lines.first() != "*** Begin Patch" || lines.last() != "*** End Patch") invalid("Missing patch envelope.")
    var i = 1
    val plan = mutableListOf<TextChange>()
    fun peek() = lines.getOrNull(i).orEmpty()
    fun header(prefix: String): String {
        if (!peek().startsWith(prefix)) invalid("Expected $prefix at line ${i + 1}")
        return lines[i++].removePrefix(prefix).trim().ifEmpty { invalid("Missing path.") }
    }
    fun add(path: String, text: String) {
        if (load(path) != null) invalid("$path already exists.")
        plan.add(TextChange(path, null, text))
    }
    while (i < lines.lastIndex) {
        when {
            peek().startsWith("*** Add File: ") -> {
                val path = header("*** Add File: ")
                val text = StringBuilder()
                while (peek().startsWith("+")) text.append(lines[i++].drop(1)).append('\n')
                add(path, text.toString())
            }
            peek().startsWith("*** Delete File: ") -> {
                val path = header("*** Delete File: ")
                plan.add(TextChange(path, load(path) ?: invalid("Missing $path"), null))
            }
            else -> {
                val path = header("*** Update File: ")
                val before = load(path) ?: invalid("Missing $path")
                val move = if (peek().startsWith("*** Move to: ")) header("*** Move to: ") else null
                val eol = if ("\r\n" in before) "\r\n" else "\n"
                val original = if (before.isEmpty()) emptyList() else before.removeSuffix(eol).lines()
                val output = mutableListOf<String>()
                var cursor = 0
                var edited = false
                while (peek() == "@@" || peek().startsWith("@@ ")) {
                    val anchor = lines[i++].drop(2).trim()
                    val old = mutableListOf<String>()
                    val new = mutableListOf<String>()
                    while (peek().firstOrNull() in listOf(' ', '+', '-')) {
                        val line = lines[i++]
                        if (line.first() != '+') old.add(line.drop(1))
                        if (line.first() != '-') new.add(line.drop(1))
                    }
                    if (old == new) invalid("Empty hunk in $path")
                    val eof = peek() == "*** End of File"
                    if (eof) i++
                    val start = if (anchor.isEmpty()) cursor else
                        ((cursor until original.size).firstOrNull { original[it].trim() == anchor }
                            ?: invalid("Anchor not found in $path")) + 1
                    val last = original.size - old.size
                    val matches = (start..last).asSequence().filter { pos ->
                        (!eof || pos == last) && old.indices.all { original[pos + it] == old[it] }
                    }.take(2).toList()
                    val pos = if (old.isEmpty()) original.size else matches.singleOrNull()
                        ?: invalid("Missing or ambiguous hunk in $path. Include more context.")
                    output.addAll(original.subList(cursor, pos))
                    output.addAll(new)
                    cursor = pos + old.size
                    edited = true
                }
                if (!edited && move == null) invalid("No changes for $path")
                output.addAll(original.drop(cursor))
                val after = if (!edited) before else output.joinToString(eol) +
                    if (output.isNotEmpty() && (before.isEmpty() || before.endsWith('\n'))) eol else ""
                if (move != null) add(move, after)
                plan.add(TextChange(path, before, if (move == null) after else null))
            }
        }
    }
    if (plan.isEmpty()) invalid("No file operations.")
    return plan
}
