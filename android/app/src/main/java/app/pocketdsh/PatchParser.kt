package app.pocketdsh

/** Parse every operation before resolving a single workspace path. Line numbers
 * refer to the original input, including blank lines and literal EOF wrappers. */
internal class PatchSyntax(val line: Int, reason: String) :
    IllegalArgumentException("Invalid patch at line $line: $reason")

internal data class PatchHunk(
    val line: Int, val anchor: String? = null, var eof: Boolean = false,
    val old: MutableList<String> = mutableListOf(), val replacement: MutableList<String> = mutableListOf()
) {
    fun requireBody(at: Int) {
        if (old.isEmpty() && replacement.isEmpty()) {
            throw PatchSyntax(at, "Update hunk must contain context, added, or removed lines")
        }
    }
}

internal data class PatchInput(
    val line: Int, val action: String, val path: String,
    var move: String? = null, val content: StringBuilder = StringBuilder(),
    val hunks: MutableList<PatchHunk> = mutableListOf()
) {
    fun finish(at: Int) {
        if (action != "update") return
        val last = hunks.lastOrNull() ?: throw PatchSyntax(line, "Update for '$path' requires at least one hunk")
        last.requireBody(at)
    }

    fun update(at: Int, raw: String) {
        val value = raw.trimEnd(::patchSpace)
        val marker = value == "@@" || value.startsWith("@@ ")
        val last = hunks.lastOrNull()
        if (last?.eof == true) {
            if (value.isEmpty()) return
            if (!marker) throw PatchSyntax(at, "Expected '@@' after '*** End of File'")
        }
        when {
            last == null && move == null && value.startsWith("*** Move to: ") -> move = value.removePrefix("*** Move to: ")
            marker -> {
                last?.requireBody(at)
                hunks += PatchHunk(at, value.takeIf { it.startsWith("@@ ") }?.substring(3))
            }
            value == "*** End of File" -> {
                last?.requireBody(at)
                last?.eof = true
            }
            else -> {
                val hunk = last ?: PatchHunk(at).also { hunks += it }
                val text = raw.drop(1)
                when (raw.firstOrNull()) {
                    '+' -> hunk.replacement += text
                    '-' -> hunk.old += text
                    ' ', null -> {
                        hunk.old += text
                        hunk.replacement += text
                    }
                    else -> throw PatchSyntax(at, "Expected a context (' '), added ('+'), removed ('-') line, or '@@'")
                }
            }
        }
    }
}

internal fun patchSpace(c: Char) = c == '\u0085' || (c.isWhitespace() && c !in '\u001c'..'\u001f')

internal fun parsePatch(input: String): List<PatchInput> {
    val rows = input.replace("\r\n", "\n").split('\n')
    var first = rows.indexOfFirst { line -> line.any { !patchSpace(it) } }
    var last = rows.indexOfLast { line -> line.any { !patchSpace(it) } }
    if (first < 0) throw PatchSyntax(rows.size, "Expected '*** Begin Patch'")
    if (last - first >= 3 && rows[first].trimStart(::patchSpace) in setOf("<<EOF", "<<'EOF'", "<<\"EOF\"") &&
        rows[last].trimEnd(::patchSpace).endsWith("EOF")) {
        first++
        last--
    }
    if (rows[first].trim(::patchSpace) != "*** Begin Patch") throw PatchSyntax(first + 1, "Expected '*** Begin Patch'")
    if (rows[last].trim(::patchSpace) != "*** End Patch") throw PatchSyntax(last + 1, "Expected '*** End Patch'")
    val operations = mutableListOf<PatchInput>()
    var ended = false
    for (index in first + 1..last) {
        val raw = if (index < last) rows[index].removeSuffix("\r") else rows[index]
        val line = index + 1
        val op = operations.lastOrNull()
        val header = if (op?.action == "update" && index < last) raw.trimEnd(::patchSpace) else raw.trim(::patchSpace)
        fun start(action: String, prefix: String) {
            op?.finish(line)
            operations += PatchInput(line, action, header.removePrefix(prefix))
        }
        when {
            ended && index != last -> if (raw.any { !patchSpace(it) }) throw PatchSyntax(line, "Unexpected content after '*** End Patch'")
            header == "*** End Patch" -> {
                op?.finish(line)
                ended = true
            }
            header.startsWith("*** Add File: ") -> start("add", "*** Add File: ")
            header.startsWith("*** Update File: ") -> start("update", "*** Update File: ")
            header.startsWith("*** Delete File: ") -> start("delete", "*** Delete File: ")
            op == null && header.startsWith("*** Environment ID:") ->
                throw PatchSyntax(line, "Environment ID headers are unsupported; the caller selects the filesystem provider")
            op?.action == "add" && raw.startsWith('+') -> op.content.appendLine(raw.substring(1))
            op?.action == "update" -> op.update(line, raw)
            else -> throw PatchSyntax(line, "Expected an Add File, Delete File, or Update File header; added content must start with +")
        }
    }
    return operations
}
