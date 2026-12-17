package app.pocketdsh

import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One connection per read-only lookup. Closing a connection can itself wait
 * for a blocked read. Never make the caller wait for disconnect on cancellation. */
internal class WebCall(val body: String, val timeoutMs: Long) {
    private val connection = AtomicReference<HttpURLConnection?>()
    @Volatile private var cancelled = false

    fun attach(current: HttpURLConnection) {
        check(connection.compareAndSet(null, current))
        if (cancelled) {
            disconnect()
            error("Web request cancelled")
        }
    }

    private fun disconnect() {
        connection.getAndSet(null)?.let { runCatching { it.disconnect() } }
    }

    private fun cancel() {
        cancelled = true
        // The worker retains its finally block even if the bounded queue fills.
        if (connection.get() != null) cleanup.execute(::disconnect)
    }

    fun <T> execute(active: () -> Unit, exchange: (WebCall) -> T): T =
        requests.run(active, timeoutMs, ::cancel) {
            try {
                exchange(this)
            } catch (error: SocketTimeoutException) {
                // A connect/read timeout can arrive before the outer deadline.
                throw ToolTimeoutError(timeoutMs, error)
            } finally {
                disconnect()
            }
        }

    companion object {
        private val requests = ToolDeadline("web", "WEB_BUSY: previous web requests are still stopping.")
        private val cleanup = ThreadPoolExecutor(3, 3, 30, TimeUnit.SECONDS, ArrayBlockingQueue(12),
            { task -> Thread(task, "PocketDSH-cancel-web").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardPolicy()).apply { allowCoreThreadTimeOut(true) }
    }
}
