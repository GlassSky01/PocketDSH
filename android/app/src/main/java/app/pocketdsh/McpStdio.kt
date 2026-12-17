package app.pocketdsh

import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Only user-saved, explicitly trusted Android programs can start here.
 * Neither a model argument nor the server's output is evaluated as a command. */
internal class McpStdio(
    config: JSONObject, directory: File, receive: (JSONObject) -> JSONObject?, private val onExit: () -> Unit
) : AutoCloseable {
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
    private val closed = AtomicBoolean()
    private val process: ShellProcess
    private val writing = Any()

    init {
        require(config.optBoolean("trusted") && config.optString("token").isEmpty()) {
            "Trust this local server in settings before starting it."
        }
        val executable = config.getString("command")
        require(executable.length in 1..4096 && executable.startsWith('/') && executable.none(Char::isISOControl))
        val program = File(executable)
        require(program.isFile && program.canExecute()) { "Local MCP program is not executable." }
        val args = config.getJSONArray("args")
        require(args.length() <= 64 && args.toString().length <= 16384)
        val argv = listOf(executable) + List(args.length()) {
            (args.get(it) as String).also { arg -> require('\u0000' !in arg) }
        }
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val env = mapOf("HOME" to directory.absolutePath, "TMPDIR" to directory.absolutePath,
            "PATH" to "/system/bin:/system/xbin", "LANG" to "C.UTF-8", "ANDROID_ROOT" to "/system",
            "ANDROID_DATA" to "/data")
        process = ShellProcess.start(argv, directory, env = env)
        thread(isDaemon = true, name = "PocketDSH-MCP-stderr") {
            runCatching {
                process.errorStream.use { input ->
                    val data = ByteArray(8192)
                    // Drain without retaining server log data or exposing it to the model.
                    while (!closed.get() && input.read(data) >= 0) Unit
                }
            }
        }
        thread(isDaemon = true, name = "PocketDSH-MCP-stdio") {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    McpFrames().lines(reader, { check(!closed.get()) }) { line ->
                        val event = JSONObject(line)
                        if (event.has("method")) receive(event)?.let(::write)
                        else if (event.opt("id") is Number) pending[event.getInt("id")]?.complete(event)
                    }
                }
            } catch (_: Exception) {
                // A failed pipe has the same ambiguity as a disconnected server.
            } finally {
                close()
            }
        }
    }

    private fun write(message: JSONObject) = synchronized(writing) {
        check(!closed.get()) { "MCP server disconnected." }
        val payload = message.toString()
        require(payload.length <= McpFrames.LIMIT && '\n' !in payload && '\r' !in payload)
        process.outputStream.write((payload + "\n").toByteArray())
        process.outputStream.flush()
    }

    fun send(message: JSONObject, id: Int?, active: () -> Unit): JSONObject? {
        active()
        val answer = CompletableFuture<JSONObject>()
        if (id != null) check(pending.putIfAbsent(id, answer) == null)
        try {
            write(message)
            if (id == null) return null
            while (true) {
                active()
                try {
                    return answer.get(100, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // The caller owns cancellation and the overall RPC deadline.
                }
            }
        } finally {
            if (id != null) pending.remove(id)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        onExit()
        pending.values.forEach {
            it.completeExceptionally(IllegalStateException("Local MCP server closed. Verify the operation before retrying."))
        }
        process.close()
    }
}
