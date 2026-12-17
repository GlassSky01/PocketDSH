package app.pocketdsh

import java.io.Reader

/** SSE ids are stream-local. An empty data event can prime a resumable stream. */
internal class McpFrames {
    var lastId: String? = null
        private set
    var retryMs = 1000L
        private set
    private var first = true
    private var afterCR = false

    // Handle LF, CRLF, CR and split fields without unbounded BufferedReader.readLine.
    private fun line(reader: Reader, active: () -> Unit): String? {
        val line = StringBuilder()
        while (true) {
            if (line.length % 8192 == 0) active()
            val c = reader.read()
            if (c < 0) return if (line.isEmpty()) null else line.toString()
            if (first) {
                first = false
                if (c == 0xfeff) continue
            }
            if (afterCR) {
                afterCR = false
                if (c == 10) continue
            }
            if (c == 13 || c == 10) {
                afterCR = c == 13
                return line.toString()
            }
            check(line.length < LIMIT) { "MCP frame exceeds 1 Mi characters." }
            line.append(c.toChar())
        }
    }

    fun events(reader: Reader, active: () -> Unit, consume: (String) -> Boolean) {
        first = true
        afterCR = false
        val data = StringBuilder()
        var pending = lastId
        while (true) {
            val row = line(reader, active) ?: return
            if (row.isEmpty()) {
                lastId = pending
                if (data.isNotBlank() && !consume(data.toString())) return
                data.clear()
                continue
            }
            val value = row.substringAfter(':', "").removePrefix(" ")
            when (row.substringBefore(':')) {
                "data" -> {
                    if (data.isNotEmpty()) data.append('\n')
                    check(data.length + value.length <= LIMIT) { "MCP event exceeds 1 Mi characters." }
                    data.append(value)
                }
                "id" -> if (value.length <= 1024 && value.all { it.code in 32..126 }) {
                    pending = value.takeIf { it.isNotEmpty() }
                }
                "retry" -> value.toLongOrNull()?.takeIf { it >= 0 }?.let { retryMs = it.coerceIn(250, 30_000) }
            }
        }
    }

    fun lines(reader: Reader, active: () -> Unit, consume: (String) -> Unit) {
        while (true) {
            val row = line(reader, active) ?: return
            if (row.isNotBlank()) consume(row)
        }
    }

    companion object {
        const val LIMIT = 1_048_576
        fun json(reader: Reader, active: () -> Unit): String {
            val buf = CharArray(8192)
            val body = StringBuilder()
            while (true) {
                active()
                val n = reader.read(buf)
                if (n < 0) return body.toString()
                check(body.length + n <= LIMIT) { "MCP response exceeds 1 Mi characters." }
                body.append(buf, 0, n)
            }
        }
    }
}
