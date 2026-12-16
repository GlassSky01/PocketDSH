package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject

/** Match the provider's majority vote in the first 4096 UTF-16 units. */
internal fun restoreLineEndings(before: String, normalized: String): String {
    var balance = 0
    for (i in 0 until minOf(before.length, 4096)) {
        if (before[i] == '\n') balance += if (i > 0 && before[i - 1] == '\r') 1 else -1
    }
    return if (balance > 0) normalized.replace("\n", "\r\n") else normalized
}

internal data class TextChange(val path: String, val before: String?, val after: String?)

// Match the DSH NormalizeToLf order. Exhaust each pass before relaxing the next one.
private fun patchSpace(c: Char) = c.isWhitespace() || c == '\u0085'
private fun punctuation(line: String) = buildString {
    for (c in line.trim(::patchSpace)) append(when (c) {
        in '\u2010'..'\u2015', '\u2212' -> '-'
        in '\u2018'..'\u201b' -> '\''
        in '\u201c'..'\u201f' -> '"'
        '\u00a0', in '\u2002'..'\u200a', '\u202f', '\u205f', '\u3000' -> ' '
        else -> c
    })
}

private val passes = listOf<(String) -> String>(
    { it }, { it.trimEnd(::patchSpace) }, { it.trim(::patchSpace) }, ::punctuation
)

private fun findBlock(lines: List<String>, pattern: List<String>, cursor: Int, eof: Boolean): Int? {
    if (pattern.isEmpty()) return cursor
    val last = lines.size - pattern.size
    if (last < 0) return null
    for (normalize in passes) {
        val expected = pattern.map(normalize)
        for (start in (if (eof) last else cursor)..last) {
            if (expected.indices.all { normalize(lines[start + it]) == expected[it] }) return start
        }
    }
    return null
}

private data class Replacement(val start: Int, val length: Int, val lines: List<String>)

private fun updateText(before: String, path: String,
                       lines: List<String>, start: Int, end: Int): String {
    val original = before.replace("\r\n", "\n").split('\n').toMutableList()
    if (original.last() == "") original.removeAt(original.lastIndex)
    val edits = mutableListOf<Replacement>()
    var cursor = 0
    var i = start
    while (i < end && !lines[i].startsWith("*** ")) {
        val number = i + 1
        val marker = lines[i].trimEnd(::patchSpace)
        val explicit = marker == "@@" || marker.startsWith("@@ ")
        if (explicit) i++
        else require(edits.isEmpty()) { "PATCH_INVALID: expected @@ at line $number" }
        fun mismatch(stage: String, expected: String): Nothing {
            val preview = expected.take(80) + if (expected.length > 80) "…" else ""
            error("FS_PATCH_MISMATCH: cannot patch \"$path\": hunk at patch line $number ($stage) does not match — $preview")
        }
        val old = mutableListOf<String>()
        val new = mutableListOf<String>()
        while (i < end) {
            val row = lines[i]
            when (row.firstOrNull()) {
                '+', '-', ' ', null -> {
                    if (!row.startsWith("+")) old.add(row.drop(1))
                    if (!row.startsWith("-")) new.add(row.drop(1))
                    i++
                }
                else -> break
            }
        }
        require(old.isNotEmpty() || new.isNotEmpty()) { "PATCH_INVALID: empty hunk at line $number" }
        val eof = lines[i].trimEnd(::patchSpace) == "*** End of File"
        if (eof) {
            i++
            while (i < end && lines[i].isBlank()) i++
        }
        if (marker.startsWith("@@ ")) {
            val anchor = marker.drop(3)
            cursor = (findBlock(original, listOf(anchor), cursor, false) ?: mismatch("context", anchor)) + 1
        }
        if (old.isEmpty()) {
            val at = if (original.lastOrNull() == "") original.lastIndex else original.size
            edits.add(Replacement(at, 0, new))
            continue
        }
        val first = old.first()
        var pos = findBlock(original, old, cursor, eof)
        if (pos == null && old.last() == "") {
            old.removeAt(old.lastIndex)
            if (new.lastOrNull() == "") new.removeAt(new.lastIndex)
            pos = findBlock(original, old, cursor, eof)
        }
        val at = pos ?: mismatch("oldLines", first)
        edits.add(Replacement(at, old.size, new))
        cursor = at + old.size
    }
    require(edits.isNotEmpty()) { "PATCH_INVALID: update for $path requires a hunk" }
    for (edit in edits.sortedBy { it.start }.asReversed()) {
        original.subList(edit.start, minOf(original.size, edit.start + edit.length)).clear()
        original.addAll(edit.start, edit.lines)
    }
    if (original.lastOrNull() != "") original.add("")
    require(i == end) { "PATCH_INVALID: unexpected marker at line " + (i + 1) }
    return original.joinToString("\n")
}

internal class PatchFailure(message: String, val diagnostics: JSONArray, cause: Throwable? = null) :
    IllegalStateException(message, cause)

internal data class PatchOperation(
    val index: Int, val line: Int, val kind: String, val path: String, val destination: String?,
    val changes: List<TextChange>
) {
    fun diagnostic(status: String, reason: String? = null) = JSONObject()
        .put("index", index - 1).put("patchLine", line).put("kind", kind)
        .put("path", path).put("destination", destination).put("status", status)
        .put("message", reason?.take(512))

    fun describe() = "- operation $index ($kind $path" +
        (destination?.let { " -> $it" } ?: "") + ", patch line $line)"
    fun summary() = when (kind) {
        "add" -> "A $path"
        "delete" -> "D $path"
        else -> "M " + (destination ?: path)
    }
}

private fun List<PatchOperation>.summaries() = sortedBy { "AMD".indexOf(it.summary().first()) }
    .joinToString("\n") { it.summary() }

/** Only admitted operations feed the next operation. No writes occur during simulation. */
internal fun planPatch(input: String, resolve: (String) -> String = { it },
                       validate: (TextChange) -> Unit = {}, load: (String) -> String?): List<PatchOperation> {
    val lines = input.replace("\r\n", "\n").split('\n')
    fun invalid(reason: String): Nothing = error("PATCH_INVALID: $reason")
    var first = lines.indexOfFirst { it.isNotBlank() }
    var last = lines.indexOfLast { it.isNotBlank() }
    if (first < 0) invalid("Empty patch.")
    if (lines[first].trim() in setOf("<<EOF", "<<'EOF'", "<<\"EOF\"") && lines[last].trim() == "EOF") {
        first++
        last--
    }
    if (first >= last || lines[first].trim() != "*** Begin Patch" || lines[last].trim() != "*** End Patch")
        invalid("Missing patch envelope.")
    val staged = mutableMapOf<String, String?>()
    val directories = mutableSetOf<String>()
    fun parents(path: String) = generateSequence(path.substringBeforeLast('/', "")) {
        it.substringBeforeLast('/', "")
    }.takeWhile { it.isNotEmpty() }
    fun state(path: String) = if (staged.containsKey(path)) staged[path] else load(path)
    val plan = mutableListOf<PatchOperation>()
    val refused = mutableListOf<String>()
    val diagnostics = JSONArray()
    val headers = mapOf("*** Add File: " to "add", "*** Delete File: " to "delete", "*** Update File: " to "update")
    var i = first + 1
    while (i < last) {
        val line = i + 1
        val header = headers.keys.firstOrNull { lines[i].startsWith(it) } ?: invalid("Expected file header at line $line")
        val raw = lines[i++].drop(header.length).trim()
        val move = if (headers[header] == "update" && i < last && lines[i].startsWith("*** Move to: "))
            lines[i++].removePrefix("*** Move to: ").trim() else null
        val start = i
        while (i < last && headers.keys.none { lines[i].startsWith(it) }) i++
        val kind = if (move != null) "move" else headers.getValue(header)
        val op = PatchOperation(plan.size + refused.size + 1, line, kind, raw, move, emptyList())
        try {
            val path = resolve(raw)
            val destination = move?.let(resolve)
            require(destination != path) { "PATCH_CONFLICT: source and destination are identical." }
            val before = state(path)
            val changes = when (kind) {
                "add" -> {
                    val content = buildString {
                        for (n in start until i) {
                            if (!lines[n].startsWith("+")) invalid("Expected + at line " + (n + 1))
                            appendLine(lines[n].drop(1))
                        }
                    }
                    listOf(TextChange(path, before, content))
                }
                "delete" -> {
                    if (i != start) invalid("Unexpected delete content at line " + (start + 1))
                    listOf(TextChange(path, before ?: error("FS_NOT_FOUND: $path"), null))
                }
                else -> {
                    val source = before ?: error("FS_NOT_FOUND: $path")
                    val after = restoreLineEndings(source,
                        updateText(source.removePrefix("\uFEFF"), path, lines, start, i))
                    if (destination == null) listOf(TextChange(path, before, after))
                    else listOf(TextChange(destination, state(destination), after), TextChange(path, before, null))
                }
            }
            for (change in changes) {
                validate(change)
                if (change.after != null) {
                    check(change.path !in directories && parents(change.path).none { staged[it] != null }) {
                        "PATCH_CONFLICT: file and directory paths overlap at " + change.path
                    }
                }
            }
            for (change in changes) {
                staged[change.path] = change.after
                if (change.after != null) directories.addAll(parents(change.path))
            }
            plan.add(op.copy(path = path, destination = destination, changes = changes))
        } catch (error: Exception) {
            if (error is java.util.concurrent.CancellationException || error is InterruptedException) throw error
            diagnostics.put(op.diagnostic("refused", error.message))
            refused.add(op.describe() + ": " + (error.message ?: "FS_IO_ERROR"))
        }
    }
    if (refused.isNotEmpty()) throw PatchFailure(
        "Patch rejected before any change (" + refused.size + " problems):\n" + refused.joinToString("\n"), diagnostics
    )
    return plan
}

internal fun executePatch(plan: List<PatchOperation>, apply: (TextChange) -> Unit,
                          unchanged: (TextChange) -> Boolean): String {
    if (plan.isEmpty()) return "Success. No operations in patch."
    for ((index, op) in plan.withIndex()) {
        for ((part, change) in op.changes.withIndex()) {
            try {
                apply(change)
            } catch (error: Exception) {
                if (error is java.util.concurrent.CancellationException || error is InterruptedException) throw error
                val known = runCatching { unchanged(change) }.getOrDefault(false)
                val message = buildString {
                    appendLine("Patch stopped after $index of " + plan.size + " operations.")
                    if (index > 0) appendLine("Completed:\n" + plan.take(index).summaries())
                    appendLine(if (known) "Failed:" else "Outcome unknown:")
                    appendLine(op.describe() + ": " + (error.message ?: "FS_IO_ERROR"))
                    if (part > 0) appendLine("  Destination " + op.destination + " was written.")
                    if (!known) appendLine("Re-read the affected files before retrying.")
                    if (index < plan.lastIndex) {
                        appendLine("Not executed:")
                        plan.drop(index + 1).forEach { appendLine(it.describe()) }
                    }
                }
                val diagnostics = JSONArray()
                plan.forEachIndexed { n, item ->
                    val status = when {
                        n < index -> "completed"
                        n > index -> "skipped"
                        known -> "failed"
                        else -> "unknown"
                    }
                    val entry = item.diagnostic(status, error.message.takeIf { n == index })
                    if (n == index && part > 0) entry.put("destinationWritten", true)
                    diagnostics.put(entry)
                }
                throw PatchFailure(message.trimEnd(), diagnostics, error)
            }
        }
    }
    return "Success. Updated the following files:\n" + plan.summaries()
}
