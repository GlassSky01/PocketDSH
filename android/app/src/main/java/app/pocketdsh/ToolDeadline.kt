package app.pocketdsh

import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class ToolTimeoutError(val budgetMs: Long, cause: Throwable? = null) :
    IllegalStateException(if (cause == null) "tool call timed out after ${budgetMs}ms"
        else "tool request timed out (budget ${budgetMs}ms)", cause) {
    val code = "TOOL_TIMEOUT"
}

// Only read-only tools may return while an unresponsive provider is still stopping.
// Separate bounded pools keep a blocked SAF provider from starving web requests.
internal class ToolDeadline(private val name: String, private val busy: String) {
    private val workers = ThreadPoolExecutor(0, 3, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "PocketDSH-$name").apply { isDaemon = true }
    }

    fun <T> run(active: () -> Unit, timeoutMs: Long, cancel: () -> Unit = {},
                work: (() -> Unit) -> T): T {
        require(timeoutMs in 1..300_000)
        active()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remaining(): Long {
            active()
            val left = deadline - System.nanoTime()
            if (left <= 0) throw ToolTimeoutError(timeoutMs)
            return left
        }
        val task = try {
            workers.submit<T> {
                val checkActive = {
                    check(!Thread.currentThread().isInterrupted) { "Tool cancelled" }
                    remaining()
                    Unit
                }
                checkActive()
                work(checkActive)
            }
        } catch (_: RejectedExecutionException) {
            error(busy)
        }
        try {
            while (true) {
                val wait = minOf(remaining(), 100_000_000L)
                val result = try {
                    task.get(wait, TimeUnit.NANOSECONDS)
                } catch (_: TimeoutException) {
                    continue
                } catch (error: ExecutionException) {
                    remaining()
                    throw error.cause ?: error
                }
                remaining()
                return result
            }
        } finally {
            if (task.cancel(true)) runCatching(cancel)
        }
    }
}
