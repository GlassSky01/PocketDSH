package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLStreamHandler
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal fun verifyMcp(cache: File): String {
    verifyMcpHttp()
    val directory = File(cache, "mcp-test-" + UUID.randomUUID()).apply { check(mkdir()) }
    try {
        verifyMcpStdio(directory)
    } finally {
        directory.deleteRecursively()
    }
    return "PASS: MCP independent notification and result cursors, single POST, ping, stdio, trust, argument boundaries, refresh and cancellation.\n"
}

private fun verifyMcpHttp() {
    val notifications = CountDownLatch(1)
    val ping = CountDownLatch(1)
    val calls = AtomicInteger()
    val deletes = AtomicInteger()
    URL.setURLStreamHandlerFactory { scheme ->
        if (scheme != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL) = object : HttpURLConnection(url) {
                private val sent = ByteArrayOutputStream()
                private val request get() = JSONObject(sent.toString("UTF-8"))
                private val cursor get() = getRequestProperty("Last-Event-ID")
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = sent
                override fun getContentType() = if (requestMethod == "GET" || request.optString("method") == "tools/call")
                    "text/event-stream; charset=utf-8" else "application/json"
                override fun getHeaderField(name: String) = if (name == "Mcp-Session-Id") "unique-session" else null
                override fun getResponseCode(): Int {
                    check(url.host == "mcp.test" && !instanceFollowRedirects)
                    check(getRequestProperty("Authorization") == "Bearer test")
                    if (requestMethod != "POST" || request.optString("method") != "initialize") {
                        check(getRequestProperty("Mcp-Session-Id") == "unique-session")
                        check(getRequestProperty("MCP-Protocol-Version") == "2025-11-25")
                    }
                    if (requestMethod == "DELETE") {
                        deletes.incrementAndGet()
                        return 204
                    }
                    if (requestMethod == "GET") {
                        check(getRequestProperty("Accept") == "text/event-stream")
                        if (cursor == "notice") {
                            notifications.countDown()
                            return 405
                        }
                        check(cursor == null || cursor == "response")
                        return 200
                    }
                    val rpc = request
                    if (rpc.optString("method") == "tools/call") calls.incrementAndGet()
                    if (rpc.optString("id") == "server-ping") {
                        check(rpc.has("result"))
                        ping.countDown()
                        return 202
                    }
                    return if (rpc.has("id")) 200 else 202
                }
                override fun getInputStream(): java.io.InputStream {
                    if (requestMethod == "GET") {
                        if (cursor == "response") {
                            return ("data: {\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"resumed\"}]}}\n\n").byteInputStream()
                        }
                        return ("retry: 100\nid: notice\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n" +
                            "data: {\"jsonrpc\":\"2.0\",\"id\":\"server-ping\",\"method\":\"ping\"}\n\n").byteInputStream()
                    }
                    val rpc = request
                    val result = when (rpc.getString("method")) {
                        "initialize" -> JSONObject("""{"protocolVersion":"2025-11-25","capabilities":{"tools":{}}}""")
                        "tools/list" -> JSONObject("""{"tools":[{"name":"query","inputSchema":{"type":"object"}}]}""")
                        "tools/call" -> return "retry: 100\nid: response\ndata:\n\n".byteInputStream()
                        else -> error("Unexpected RPC.")
                    }
                    return JSONObject().put("jsonrpc", "2.0").put("id", rpc.getInt("id"))
                        .put("result", result).toString().byteInputStream()
                }
            }
        }
    }
    val config = JSONObject("""{"name":"test","url":"https://mcp.test/tools","token":"test"}""")
    WorkspaceMcp(config, {}).use { mcp ->
        val tool = mcp.initialize().single()
        check(notifications.await(5, TimeUnit.SECONDS) && ping.await(1, TimeUnit.SECONDS) && mcp.dirty)
        check(mcp.call(tool, JSONObject()).content == "resumed" && calls.get() == 1)
    }
    check(deletes.get() == 1)
}

private fun verifyMcpStdio(directory: File) {
    val script = """
        [ "${'$'}1" = 'an argument; with spaces' ] || exit 99
        echo "diagnostic data" >&2
        IFS= read -r row || exit 81
        echo '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-11-25","capabilities":{"tools":{}}}}'
        IFS= read -r row || exit 82
        IFS= read -r row || exit 83
        echo '{"jsonrpc":"2.0","id":"server-id","method":"ping"}'
        IFS= read -r row || exit 84
        case "${'$'}row" in *server-id*result*) ;; *) exit 85;; esac
        echo '{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"query","inputSchema":{"type":"object"}}]}}'
        IFS= read -r row || exit 86
        echo '{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}'
        echo '{"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"你好"}]}}'
        IFS= read -r row || exit 87
        echo '{"jsonrpc":"2.0","id":4,"result":{"tools":[{"name":"next","inputSchema":{"type":"object"}}]}}'
        IFS= read -r row || exit 88
        sleep 60
    """.trimIndent()
    val config = JSONObject().put("name", "local").put("id", "test-local")
        .put("transport", "stdio").put("command", "/system/bin/sh")
        .put("args", JSONArray(listOf("-c", script, "fixture", "an argument; with spaces")))
    check(runCatching { WorkspaceMcp(config, {}, directory).use { it.initialize() } }.isFailure)
    check(!File(directory, "local").exists())
    config.put("trusted", true).put("token", "should-not-be-sent")
    check(runCatching { WorkspaceMcp(config, {}, directory).use { it.initialize() } }.isFailure)
    config.remove("token")
    var cancelAt = Long.MAX_VALUE
    val scope = "test-scope"
    WorkspaceMcpTools(scope, directory).use { tools ->
        tools.connect(JSONArray().put(config)) { if (System.nanoTime() >= cancelAt) throw InterruptedException() }
        check(tools.contains("mcp__local__query"))
        check(tools.call("mcp__local__query", JSONObject().put("s", "line1\nline2")).content == "你好")
        tools.refresh()
        check(!tools.contains("mcp__local__query") && tools.contains("mcp__local__next"))
        val start = System.nanoTime()
        cancelAt = start + TimeUnit.MILLISECONDS.toNanos(300)
        val aborted = runCatching { tools.call("mcp__local__next", JSONObject()) }
        check(aborted.isFailure && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5))
        McpConnections.reset(scope = scope)
        check(!McpConnections.status().has("test-local"))
    }
}
