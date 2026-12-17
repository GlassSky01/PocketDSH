package app.pocketdsh

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** One Streamable HTTP session. GET notifications have an independent cursor.
 * A dropped POST response may resume via its own SSE id, never a second POST. */
internal class McpHttp(
    config: JSONObject, private val receive: (JSONObject) -> JSONObject?, private val expired: () -> Unit
) : AutoCloseable {
    private val endpoint = URI(config.getString("url")).also {
        require(it.scheme.equals("https", true) && it.host != null && it.toString().length <= 2048 && it.userInfo == null && it.fragment == null &&
            !it.host.trimEnd('.').equals("appassets.androidplatform.net", true))
    }.toURL()
    private val token = config.optString("token").also { require(it.length <= 4096 && it.none(Char::isISOControl)) }
    private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val closed = AtomicBoolean()
    @Volatile private var listener: Thread? = null
    @Volatile private var session: String? = null
    @Volatile var protocol: String? = null

    private fun connect(method: String, cursor: String? = null): HttpURLConnection =
        (endpoint.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 8_000
            readTimeout = if (method == "GET") 60_000 else 15_000
            useCaches = false
            setRequestProperty("Accept", if (method == "GET") "text/event-stream" else "application/json, text/event-stream")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
            protocol?.let { setRequestProperty("MCP-Protocol-Version", it) }
            session?.let { setRequestProperty("Mcp-Session-Id", it) }
            cursor?.let { setRequestProperty("Last-Event-ID", it) }
        }

    private fun <T> exchange(method: String, cursor: String?, read: (HttpURLConnection) -> T): T {
        check(!closed.get()) { "MCP connection closed." }
        val connection = connect(method, cursor)
        connections.add(connection)
        try {
            check(!closed.get())
            return read(connection)
        } finally {
            connections.remove(connection)
            connection.disconnect()
        }
    }

    private fun status(connection: HttpURLConnection): Int {
        val status = connection.responseCode
        if (status == 404 && session != null) {
            session = null
            cancel()
            expired()
            error("MCP session expired. No result received. Verify the operation before retrying.")
        }
        return status
    }

    private fun input(connection: HttpURLConnection, frames: McpFrames, id: Int?, active: () -> Unit): JSONObject? {
        val stream = connection.contentType.orEmpty().substringBefore(';').trim()
        return connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            if (!stream.equals("text/event-stream", true)) {
                check(id != null && stream.equals("application/json", true)) { "Unexpected MCP response format." }
                val message = JSONObject(McpFrames.json(reader, active))
                check(!message.has("method") && message.opt("id") == id) { "MCP response ID mismatch." }
                return@use message
            }
            var response: JSONObject? = null
            frames.events(reader, active) { data ->
                val message = JSONObject(data)
                if (message.has("method")) {
                    receive(message)?.let { send(it, null, active) }
                } else if (id != null && message.opt("id") == id) {
                    response = message
                }
                response == null
            }
            response
        }
    }

    fun send(payload: JSONObject, id: Int?, active: () -> Unit): JSONObject? {
        active()
        val events = McpFrames()
        val value = try {
            exchange("POST", null) { connection ->
                connection.setRequestProperty("Content-Type", "application/json")
                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
                val code = status(connection)
                check(code in 200..299) { "MCP server returned HTTP $code." }
                if (payload.optString("method") == "initialize") {
                    connection.getHeaderField("Mcp-Session-Id")?.let {
                        require(it.length in 1..256 && it.all { char -> char.code in 33..126 })
                        session = it
                    }
                }
                if (id == null) null else input(connection, events, id, active)
            }
        } catch (error: java.io.IOException) {
            if (events.lastId == null || closed.get()) throw error
            null
        }
        if (value != null || id == null) return value
        val cursor = checkNotNull(events.lastId) { "MCP response ended without a result. Verify before retrying." }
        active()
        Thread.sleep(events.retryMs)
        active()
        return exchange("GET", cursor) { connection ->
            check(status(connection) == 200) { "MCP response could not be resumed." }
            checkNotNull(input(connection, events, id, active)) {
                "MCP response was interrupted again. Verify the operation before retrying."
            }
        }
    }

    fun listen() {
        check(listener == null)
        listener = thread(isDaemon = true, name = "PocketDSH-MCP-SSE") {
            val frames = McpFrames()
            var failures = 0
            while (!closed.get() && failures < 10) {
                val start = System.nanoTime()
                try {
                    val supported = exchange("GET", frames.lastId) { connection ->
                        when (val code = status(connection)) {
                            200 -> {
                                if (!connection.contentType.orEmpty().startsWith("text/event-stream", true)) return@exchange false
                                input(connection, frames, null) { check(!closed.get()) }
                                true
                            }
                            204, 400, 401, 403, 404, 405, 501 -> false
                            else -> error("MCP notifications unavailable (HTTP $code).")
                        }
                    }
                    if (!supported) return@thread
                } catch (_: Exception) {
                    if (closed.get()) return@thread
                }
                failures = if (System.nanoTime() - start > 15_000_000_000L) 0 else failures + 1
                val delay = (frames.retryMs shl (failures - 1).coerceIn(0, 5)).coerceAtMost(30_000L)
                try { Thread.sleep(delay) } catch (_: InterruptedException) { return@thread }
            }
        }
    }

    fun cancel() {
        closed.set(true)
        listener?.interrupt()
        connections.forEach { runCatching { it.disconnect() } }
    }

    override fun close() {
        cancel()
        if (session == null) return
        val connection = connect("DELETE").apply { connectTimeout = 2_000; readTimeout = 2_000 }
        session = null
        try { connection.responseCode } finally { connection.disconnect() }
    }
}
