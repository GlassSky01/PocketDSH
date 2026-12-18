package app.pocketdsh

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal const val PIPELINE = IBinder.FIRST_CALL_TRANSACTION + 1
internal const val STOP_PIPELINE = PIPELINE + 1
internal val streamPrograms = setOf("cat", "wc", "head", "tail", "grep", "sort", "uniq", "tr", "cut",
    "base64", "md5sum", "sha1sum", "sha256sum", "strings", "tac", "nl")

/** Parse an argument-only filter, with file operands remaining on the caller's side. */
internal fun filterArguments(argv: List<String>): List<String>? {
    val name = argv.firstOrNull() ?: return null
    if (name !in streamPrograms) return null
    val args = argv.drop(1)
    val first = args.firstOrNull().orEmpty()
    val count = when (name) {
        "head", "tail" -> when {
            first == "-n" && args.getOrNull(1)?.toIntOrNull() in 0..100_000 -> 2
            first.matches(Regex("-[0-9]{1,5}")) -> 1
            first.startsWith('-') -> return null
            else -> 0
        }
        "grep" -> {
            val n = if (first.matches(Regex("-[inFEcvw]+"))) 1 else 0
            val pattern = args.getOrNull(n) ?: return null
            if (pattern.startsWith('-')) return null
            n + 1
        }
        "tr" -> {
            val n = if (first.matches(Regex("-[ds]+"))) 1 else 0
            val end = n + if (n == 1 && 'd' in first) 1 else 2
            if (args.size != end || args.drop(n).any { it.startsWith('-') }) return null
            end
        }
        "cut" -> {
            var n = 0
            if (first.startsWith("-d")) {
                n = if (first == "-d") 2 else 1
                if ((if (n == 2) args.getOrNull(1) else first.drop(2))?.length != 1) return null
            }
            val key = args.getOrNull(n++) ?: return null
            if (key.take(2) !in listOf("-f", "-c", "-b")) return null
            val columns = if (key.length == 2) args.getOrNull(n++) else key.drop(2)
            if (columns?.matches(Regex("[0-9,-]{1,64}")) != true) return null
            n
        }
        else -> {
            val pattern = when (name) {
                "wc" -> "-[clwm]+"
                "sort" -> "-[nru]+"
                "uniq" -> "-[cd]+"
                else -> null
            }
            if (first.startsWith('-')) {
                if (pattern == null || !first.matches(Regex(pattern))) return null
                1
            } else 0
        }
    }
    return argv.take(count + 1)
}

internal class StreamPlan(val commands: List<List<String>>, val input: List<ShellPath>) {
    companion object {
        fun parse(line: ShellLine, state: ShellState, files: ShellFiles): StreamPlan? {
            if (line.stages.size == 1 && line.stages.first().first() == "cat") return null
            val commands = mutableListOf<List<String>>()
            val operands = mutableListOf<String>()
            for ((i, stage) in line.stages.withIndex()) {
                if (stage.first() !in streamPrograms) return null
                val args = stage.map { expandWord(it, state) }
                val argv = filterArguments(args) ?: return null
                val rest = args.drop(argv.size)
                if (rest.any { it.startsWith('-') } || (i != 0 && rest.isNotEmpty())) return null
                if (i == 0) operands.addAll(rest)
                commands.add(argv.map(::literal))
            }
            if (operands.isEmpty()) return null
            val input = operands.flatMap(files::expand).map(files::resolve)
            require(input.size in 1..256)
            return StreamPlan(commands, input)
        }
    }
}

/** Only an anonymous, one-way pipe and checked options cross the isolated UID boundary. */
internal class FilterPipeline(private val context: Context, private val plan: StreamPlan, private val files: ShellFiles) {
    private val id = Binder()
    @Volatile private var binder: IBinder? = null
    @Volatile private var writer: OutputStream? = null

    fun cancel() {
        val remote = binder
        if (remote != null) {
            val parcel = Parcel.obtain()
            try {
                parcel.writeStrongBinder(id)
                remote.transact(STOP_PIPELINE, parcel, null, IBinder.FLAG_ONEWAY)
            } finally { parcel.recycle() }
        }
        runCatching { writer?.close() }
    }

    fun run(active: () -> Unit): FilterResult {
        val queue = ArrayBlockingQueue<IBinder>(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { queue.offer(service) }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        check(context.bindService(Intent(context, SandboxFilters::class.java), connection, Context.BIND_AUTO_CREATE)) {
            "Cannot bind isolated filter pipeline."
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val remote = checkNotNull(queue.poll(10, TimeUnit.SECONDS)) { "Filter service unavailable." }
            binder = remote
            active()
            val (read, write) = ParcelFileDescriptor.createReliablePipe()
            read.use {
                val sink = ParcelFileDescriptor.AutoCloseOutputStream(write)
                writer = sink
                data.writeStrongBinder(id)
                data.writeInt(plan.commands.size)
                for (command in plan.commands) data.writeStringList(command)
                it.writeToParcel(data, 0)
                val sent = asyncFilter {
                    sink.use { output -> files.stream(plan.input, output, active) }
                }
                check(remote.transact(PIPELINE, data, reply, 0)) { "Isolated filter pipeline failed." }
                reply.readException()
                val code = reply.readInt()
                val bytes = checkNotNull(reply.createByteArray())
                val diagnostics = checkNotNull(reply.readString())
                require(bytes.size + diagnostics.toByteArray().size <= FILTER_LIMIT)
                // A short-circuiting head may have consumed just a prefix.
                read.close()
                data.setDataSize(0)
                sent.get(3, TimeUnit.SECONDS)
                active()
                return FilterResult(code, bytes, diagnostics)
            }
        } finally {
            binder = null
            runCatching { writer?.close() }
            writer = null
            data.recycle()
            reply.recycle()
            context.unbindService(connection)
        }
    }
}

private fun <T> asyncFilter(block: () -> T) = FutureTask(block).also {
    thread(name = "filter-pipe", isDaemon = true, block = it::run)
}

private fun FutureTask<ByteArray>.outputBytes(): ByteArray = try {
    get(1, TimeUnit.SECONDS)
} catch (error: ExecutionException) {
    // Binder cannot marshal ExecutionException. Preserve the limit failure
    // instead of making a truncated output look like a successful redirect.
    if (error.cause is FileTooLarge) throw IllegalArgumentException("[limit] Filter output exceeds 128 KiB.")
    throw IllegalStateException("Could not read filter output.", error.cause)
}

private class FilterChildren {
    private val children = mutableListOf<Process>()
    private var stopped = false

    @Synchronized fun start(argv: List<String>): Process {
        check(!stopped)
        require(argv.isNotEmpty() && argv.sumOf { it.length } <= 16384 && filterArguments(argv) == argv)
        return ProcessBuilder(listOf("/system/bin/" + argv.first()) + argv.drop(1))
            .directory(File("/")).apply { environment().clear() }.start().also { children.add(it) }
    }

    @Synchronized fun stop() {
        stopped = true
        for (child in children.asReversed()) runCatching { child.destroyForcibly() }
    }
}

internal object IsolatedPipelines {
    private val running = ConcurrentHashMap<IBinder, FilterChildren>()
    fun stop(data: Parcel) { running[data.readStrongBinder()]?.stop() }

    fun execute(data: Parcel, reply: Parcel) {
        val id = checkNotNull(data.readStrongBinder())
        val count = data.readInt().also { require(it in 1..8) }
        val commands = List(count) { checkNotNull(data.createStringArrayList()) }
        val pipe = ParcelFileDescriptor.CREATOR.createFromParcel(data)
        val group = FilterChildren()
        val death = IBinder.DeathRecipient { group.stop() }
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { input ->
            check(running.putIfAbsent(id, group) == null)
            try {
                id.linkToDeath(death, 0)
                val children = commands.map(group::start)
                val pumps = children.mapIndexed { i, child ->
                    val source: InputStream = if (i == 0) input else children[i - 1].inputStream
                    asyncFilter {
                        source.use { from ->
                            val to = child.outputStream
                            try {
                                val buffer = ByteArray(32768)
                                while (true) {
                                    val n = from.read(buffer)
                                    if (n < 0) break
                                    try { to.write(buffer, 0, n) } catch (_: IOException) { break }
                                }
                            } finally { runCatching { to.close() } }
                        }
                    }
                }
                fun read(source: InputStream) = asyncFilter { source.use { it.readBounded(FILTER_LIMIT) {} } }
                val errors = children.map { read(it.errorStream) }
                val output = read(children.last().inputStream)
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
                for (child in children.asReversed()) {
                    check(child.waitFor((end - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS)) { "Filter timed out" }
                }
                for (pump in pumps) pump.get(2, TimeUnit.SECONDS)
                // Only stdout belongs in a redirected file. Keep its exact
                // bytes all the way across Binder, including NUL and non-UTF-8.
                val result = output.outputBytes()
                val diagnostics = buildString {
                    for (error in errors) {
                        val bytes = error.outputBytes()
                        if (bytes.isNotEmpty()) append("[stderr]\n").append(bytes.decodeToString().replace('\u0000', '\uFFFD'))
                    }
                }
                require(result.size + diagnostics.toByteArray().size <= FILTER_LIMIT) { "[limit] Filter output exceeds 128 KiB." }
                reply.writeNoException()
                reply.writeInt(children.last().exitValue())
                reply.writeByteArray(result)
                reply.writeString(diagnostics)
            } finally {
                running.remove(id)
                runCatching { id.unlinkToDeath(death, 0) }
                group.stop()
            }
        }
    }
}
