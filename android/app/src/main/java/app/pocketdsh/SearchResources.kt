package app.pocketdsh

import android.os.CancellationSignal
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Interrupting a thread does not cancel a remote DocumentsProvider call or a
 * pipe read. Keep only live, per-search operations and close them on timeout. */
internal class SearchResources {
    private val closing = mutableSetOf<() -> Unit>()
    private var stopped = false

    @Synchronized private fun attach(cancel: () -> Unit): Boolean {
        if (stopped) return false
        closing.add(cancel)
        return true
    }

    @Synchronized private fun detach(cancel: () -> Unit) {
        closing.remove(cancel)
    }

    fun <T> request(action: (CancellationSignal) -> T): T {
        val signal = CancellationSignal()
        val cancel = { signal.cancel() }
        check(attach(cancel)) { "Search cancelled" }
        try {
            return action(signal)
        } finally {
            detach(cancel)
        }
    }

    fun track(input: InputStream): InputStream {
        val closed = AtomicBoolean()
        val finish = { if (closed.compareAndSet(false, true)) input.close() }
        if (!attach(finish)) {
            finish()
            error("Search cancelled")
        }
        return object : FilterInputStream(input) {
            override fun close() {
                detach(finish)
                finish()
            }
        }
    }

    fun cancel() {
        val pending = synchronized(this) {
            stopped = true
            closing.toList().also { closing.clear() }
        }
        pending.forEach { action -> cleanup.execute { runCatching(action) } }
    }

    companion object {
        // A provider may also block closing a descriptor. Never wait for it on
        // the agent or UI thread. The original reader retains its own finally.
        private val cleanup = ThreadPoolExecutor(3, 3, 20, TimeUnit.SECONDS, ArrayBlockingQueue(48),
            { task -> Thread(task, "PocketDSH-cancel-read").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardPolicy()).apply { allowCoreThreadTimeOut(true) }
    }
}
