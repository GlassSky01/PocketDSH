package app.pocketdsh

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal val filterNames = setOf("cat", "grep", "wc", "sort", "uniq", "head", "tail", "sed", "tr", "cut", "awk")
internal const val FILTER_LIMIT = 131072
internal class FilterResult private constructor(
    val code: Int, private val message: String?, val raw: ByteArray?, val diagnostics: String
) {
    constructor(code: Int, text: String) : this(code, text, null, "")
    constructor(code: Int, bytes: ByteArray, diagnostics: String = "") : this(code, null, bytes, diagnostics)

    // Decode only at the chat boundary. Never substitute invalid bytes in a file.
    val text: String get() {
        if (message != null) return message
        val hint = "Binary output. Redirect to a file and use read_binary to inspect it."
        val stdout = try {
            checkNotNull(raw).decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IllegalArgumentException(hint)
        }
        require('\u0000' !in stdout) { hint }
        return stdout + diagnostics
    }
}

/** No workspace paths, credentials or file descriptors cross into this process. */
class SandboxFilters : Service() {
    override fun onBind(intent: Intent): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == PIPELINE || code == STOP_PIPELINE) {
                check(Process.myUid() != Binder.getCallingUid()) { "Shell isolation unavailable" }
                if (code == PIPELINE) IsolatedPipelines.execute(data, checkNotNull(reply)) else IsolatedPipelines.stop(data)
                return true
            }
            if (code != FIRST_CALL_TRANSACTION || reply == null) return super.onTransact(code, data, reply, flags)
            check(Process.myUid() != Binder.getCallingUid()) { "Shell isolation unavailable" }
            val args = requireNotNull(data.createStringArrayList())
            val bytes = requireNotNull(data.createByteArray())
            require(bytes.size <= FILTER_LIMIT && args.first() in filterNames && args.sumOf { it.length } <= 16384)
            val child = ProcessBuilder(listOf("/system/bin/" + args.first()) + args.drop(1))
                .directory(File("/")).apply { environment().clear() }.start()
            fun reader(input: java.io.InputStream) = FutureTask {
                input.use { WorkspaceFiles.readText(it, FILTER_LIMIT) }
            }.also { thread(isDaemon = true, block = it::run) }
            try {
                val stdout = reader(child.inputStream)
                val stderr = reader(child.errorStream)
                val writer = FutureTask { child.outputStream.use { it.write(bytes) } }
                thread(isDaemon = true, block = writer::run)
                check(child.waitFor(8, TimeUnit.SECONDS)) { "Filter timed out" }
                val status = child.exitValue()
                val err = stderr.get(1, TimeUnit.SECONDS)
                val text = stdout.get(1, TimeUnit.SECONDS)
                // head may deliberately close stdin early.
                if (status == 0 && args.first() != "head") writer.get(1, TimeUnit.SECONDS)
                val output = (if (err.isNotEmpty()) text + "[stderr]\n" + err else text).toByteArray()
                require(output.size <= FILTER_LIMIT) { "[limit] Filter output exceeds 128 KiB." }
                reply.writeNoException()
                reply.writeInt(status)
                reply.writeByteArray(output)
            } finally { child.destroyForcibly() }
            return true
        }
    }
}

internal fun isolatedFilter(context: Context, args: List<String>, input: String): FilterResult {
    val queue = ArrayBlockingQueue<IBinder>(1)
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { queue.offer(service) }
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    check(context.bindService(Intent(context, SandboxFilters::class.java), connection, Context.BIND_AUTO_CREATE)) {
        "Cannot bind isolated Shell service."
    }
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    try {
        val remote = checkNotNull(queue.poll(10, TimeUnit.SECONDS)) { "Isolated Shell unavailable." }
        data.writeStringList(args)
        data.writeByteArray(input.toByteArray())
        check(remote.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0))
        reply.readException()
        val code = reply.readInt()
        val output = requireNotNull(reply.createByteArray())
        require(output.size <= FILTER_LIMIT)
        return FilterResult(code, output.inputStream().use { WorkspaceFiles.readText(it, FILTER_LIMIT) })
    } finally {
        data.recycle()
        reply.recycle()
        context.unbindService(connection)
    }
}
