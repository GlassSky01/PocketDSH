package app.pocketdsh

import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.security.DigestInputStream
import java.security.MessageDigest

private const val LINE_LIMIT = 2000
private const val WINDOW_BYTES = 50 * 1024

/** Hash the original bytes, including any BOM. Only buffer the visible part of a line. */
internal fun readWindow(source: InputStream, hash: MessageDigest, label: String, offset: Int,
                        limit: Int, active: () -> Unit): String {
    val stream = object : DigestInputStream(source, hash) {
        private var sample = 8192
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            val count = super.read(buffer, off, len)
            if (sample > 0 && count > 0) {
                val checked = minOf(sample, count)
                for (i in off until off + checked) {
                    require(buffer[i] != 0.toByte()) { "FS_NOT_TEXT: cannot read \"$label\": binary file" }
                }
                sample -= checked
            }
            return count
        }
    }
    val reader = InputStreamReader(stream, Charsets.UTF_8.newDecoder())
    val buffer = CharArray(8192)
    val line = StringBuilder(LINE_LIMIT + 2)
    val body = StringBuilder()
    var total = 0L
    var kept = 0
    var bytes = 0
    var capped = false
    var hasText = false
    fun wanted() = !capped && kept < limit && total + 1 >= offset
    fun flush() {
        if (wanted()) {
            if (line.lastOrNull() == '\r') line.setLength(line.length - 1)
            val text = if (line.length <= LINE_LIMIT) line.toString() else {
                val end = if (line[LINE_LIMIT - 1].isHighSurrogate()) LINE_LIMIT - 1 else LINE_LIMIT
                line.substring(0, end) + "... (line truncated to $LINE_LIMIT chars)"
            }
            bytes += text.toByteArray().size + if (kept == 0) 0 else 1
            if (bytes > WINDOW_BYTES) capped = true else {
                body.append(total + 1).append(": ").appendLine(text)
                kept++
            }
            line.setLength(0)
        }
        total++
        hasText = false
    }
    var first = true
    try {
        while (true) {
            active()
            val size = reader.read(buffer)
            if (size < 0) break
            if (size == 0) continue
            var start = if (first && buffer[0] == '\uFEFF') 1 else 0
            first = false
            while (start < size) {
                var end = start
                while (end < size && buffer[end] != '\n') end++
                if (end > start) {
                    hasText = true
                    if (wanted()) line.append(buffer, start, minOf(end - start, LINE_LIMIT + 2 - line.length))
                }
                if (end < size) flush()
                start = end + 1
            }
        }
    } catch (error: CharacterCodingException) {
        throw IllegalArgumentException("FS_NOT_TEXT: cannot read \"$label\": invalid UTF-8", error)
    }
    if (hasText) flush()
    require(offset <= maxOf(total, 1L)) { "FS_NOT_FOUND: offset $offset is out of range for \"$label\" ($total lines)" }
    val end = offset.toLong() + kept - 1
    val footer = when {
        capped -> "(Output capped. Showing lines $offset-$end. Use offset=${end + 1} to continue.)"
        end < total -> "(Showing lines $offset-$end of $total. Use offset=${end + 1} to continue.)"
        else -> "(End of file - total $total lines)"
    }
    if (kept > 0) body.appendLine()
    return "<path>$label</path>\n<type>file</type>\n<content>\n$body$footer\n</content>"
}
