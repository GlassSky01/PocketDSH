package app.pocketdsh

import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class WebCallTest {
    private fun fixture(close: () -> Unit) = object : HttpURLConnection(URL("https://example.invalid/")) {
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() = close()
    }

    private fun CountDownLatch.awaitIgnoringInterrupt() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (System.nanoTime() < deadline) try {
            if (await(100, TimeUnit.MILLISECONDS)) return
        } catch (_: InterruptedException) {
            // Some connections stay blocked until the underlying stream is closed.
        }
        error("Cleanup never finished.")
    }

    @Test(timeout = 12_000) fun abortDoesNotWaitForStuckDisconnectAndLaterCallsStillWork() {
        val started = CountDownLatch(1)
        val disconnecting = CountDownLatch(1)
        val released = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val closes = AtomicInteger()
        val cancelled = IllegalStateException("Tool cancelled")
        try {
            val result = runCatching {
                WebCall("query", 5000).execute({ if (started.count == 0L) throw cancelled }) {
                    it.attach(fixture {
                        closes.incrementAndGet()
                        disconnecting.countDown()
                        released.awaitIgnoringInterrupt()
                    })
                    started.countDown()
                    try { released.awaitIgnoringInterrupt() } finally { finished.countDown() }
                }
            }
            assertSame(cancelled, result.exceptionOrNull())
            assertTrue(disconnecting.await(3, TimeUnit.SECONDS))
            assertEquals(1L, finished.count)
            assertEquals("next", WebCall("next", 3000).execute({}) { it.body })
        } finally { released.countDown() }
        assertTrue(finished.await(3, TimeUnit.SECONDS))
        assertEquals(1, closes.get())
    }

    @Test(timeout = 10_000) fun connectionAttachingAfterCancellationIsClosed() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = runCatching {
            WebCall("delayed", 5000).execute({ check(entered.count != 0L) { "cancelled" } }) {
                entered.countDown()
                released.awaitIgnoringInterrupt()
                try { it.attach(fixture { closed.countDown() }) } finally { finished.countDown() }
            }
        }
        released.countDown()
        assertEquals("cancelled", result.exceptionOrNull()?.message)
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals(0L, closed.count)
    }

    @Test(timeout = 12_000) fun realLoopbackReadTimeoutIsARecoverableToolTimeout() {
        val address = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, address).use { server ->
            val closed = CountDownLatch(1)
            val peer = thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    // Accept the request but provide no HTTP response.
                    val bytes = ByteArray(4096)
                    while (socket.getInputStream().read(bytes) >= 0) Unit
                    closed.countDown()
                }
            }
            val error = runCatching {
                WebCall("stalled", 5000).execute({}) {
                    val url = URL("http://127.0.0.1:" + server.localPort + "/test")
                    val http = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
                    it.attach(http)
                    http.connectTimeout = 2000
                    http.readTimeout = 250
                    http.responseCode
                }
            }.exceptionOrNull()
            assertTrue(error.toString(), error is ToolTimeoutError)
            assertEquals("TOOL_TIMEOUT", (error as ToolTimeoutError).code)
            assertTrue(error.cause is SocketTimeoutException)
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            peer.join(1000)
        }
        assertTrue(WebCall("retry", 3000).execute({}) { true })
    }
}
