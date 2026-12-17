package app.pocketdsh

// Match the DSH NormalizeToLf order. Exhaust each pass before relaxing the next one.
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
        if (eof) {
            if (expected.indices.all { normalize(lines[last + it]) == expected[it] }) return last
            continue
        }
        // Prefix matching avoids quadratic scans on long runs of identical lines.
        val fallback = IntArray(expected.size)
        var matched = 0
        for (i in 1 until expected.size) {
            while (matched > 0 && expected[i] != expected[matched]) matched = fallback[matched - 1]
            if (expected[i] == expected[matched]) matched++
            fallback[i] = matched
        }
        matched = 0
        for (i in cursor until lines.size) {
            val value = normalize(lines[i])
            while (matched > 0 && value != expected[matched]) matched = fallback[matched - 1]
            if (value == expected[matched]) matched++
            if (matched == expected.size) return i - matched + 1
        }
    }
    return null
}

internal class PatchMismatch(val hunkLine: Int, val stage: String, path: String, preview: String) :
    IllegalArgumentException("cannot patch \"$path\": hunk at patch line $hunkLine ($stage) does not match — $preview")

private data class Replacement(val start: Int, val length: Int, val lines: List<String>)

internal fun updateText(before: String, path: String, hunks: List<PatchHunk>): String {
    val original = before.replace("\r\n", "\n").split('\n').toMutableList()
    if (original.last() == "") original.removeAt(original.lastIndex)
    val edits = mutableListOf<Replacement>()
    var cursor = 0
    for (hunk in hunks) {
        fun mismatch(stage: String, expected: String): Nothing {
            val preview = if (expected.codePointCount(0, expected.length) > 80)
                expected.substring(0, expected.offsetByCodePoints(0, 80)) + "…" else expected
            throw PatchMismatch(hunk.line, stage, path, preview)
        }
        hunk.anchor?.let {
            cursor = (findBlock(original, listOf(it), cursor, false) ?: mismatch("context", it)) + 1
        }
        var old: List<String> = hunk.old
        var new: List<String> = hunk.replacement
        if (old.isEmpty()) {
            val at = if (original.lastOrNull() == "") original.lastIndex else original.size
            edits.add(Replacement(at, 0, new))
            continue
        }
        var pos = findBlock(original, old, cursor, hunk.eof)
        if (pos == null && old.last() == "") {
            old = old.dropLast(1)
            if (new.lastOrNull() == "") new = new.dropLast(1)
            pos = findBlock(original, old, cursor, hunk.eof)
        }
        val at = pos ?: mismatch("oldLines", old.firstOrNull().orEmpty())
        edits.add(Replacement(at, old.size, new))
        cursor = at + old.size
    }
    for (edit in edits.sortedBy { it.start }.asReversed()) {
        val at = minOf(original.size, edit.start)
        original.subList(at, minOf(original.size, edit.start + edit.length)).clear()
        original.addAll(at, edit.lines)
    }
    if (original.lastOrNull() != "") original.add("")
    return original.joinToString("\n")
}
