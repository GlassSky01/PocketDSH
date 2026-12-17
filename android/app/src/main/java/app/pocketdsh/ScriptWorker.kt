package app.pocketdsh

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.os.SystemClock
import android.util.Base64
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Reuse only the static loader. Each invocation gets a fresh Worker and virtual filesystem. */
internal class ScriptWorker(private val context: Context, private val active: () -> Unit) {
    private class Renderer(val view: WebView) {
        var error: java.util.concurrent.atomic.AtomicReference<Throwable>? = null
    }
    private var renderer: Renderer? = null
    private val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
    private fun await(latch: CountDownLatch) {
        val deadline = SystemClock.elapsedRealtime() + 15000
        do {
            active()
            failure.get()?.let { throw it }
            if (SystemClock.elapsedRealtime() > deadline) throw ToolTimeoutError(15000)
        } while (!latch.await(100, TimeUnit.MILLISECONDS))
        failure.get()?.let { throw it }
    }

    private fun post(block: () -> Unit) {
        main.post { try { block() } catch (e: Exception) { failure.set(e) } }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun load() {
        val acquired = CountDownLatch(1)
        post {
            renderer = idle
            idle = null
            main.removeCallbacks(expire)
            renderer?.error = failure
            acquired.countDown()
        }
        await(acquired)
        if (renderer != null) return
        val source = context.assets.open("shell/worker.js").use { Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) }
        val loaded = CountDownLatch(1)
        post {
            check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROCESS) &&
                WebViewCompat.isMultiProcessEnabled()) { "Multiprocess WebView required for Bash." }
            val web = WebView(context.applicationContext)
            val host = Renderer(web)
            renderer = host
            host.error = failure
            web.settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
            }
            web.webViewClient = LoaderClient(host, loaded)
            web.loadDataWithBaseURL("https://${UUID.randomUUID()}.invalid/", """
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; worker-src blob:; connect-src 'none'">
                <script>
                function decode(input) {
                    if (Uint8Array.fromBase64) return Uint8Array.fromBase64(input)
                    const ascii = atob(input)
                    const bytes = new Uint8Array(ascii.length)
                    for (let i = 0; i < bytes.length; i++) bytes[i] = ascii.charCodeAt(i)
                    return bytes
                }
                const url = URL.createObjectURL(new Blob([decode('$source')],{type:'text/javascript'}))
                const queue = []
                let worker = null
                function next(reply) {
                    if (reply) worker.postMessage(JSON.parse(new TextDecoder().decode(decode(reply))))
                    return queue.shift() || null
                }
                function run(input) {
                    if (worker || queue.length) return 'busy'
                    const current = worker = new Worker(url)
                    const timer = setTimeout(()=>finish({error:'timeout'}),30000)
                    function finish(value) {
                        if (worker !== current) return
                        clearTimeout(timer)
                        current.terminate()
                        worker = null
                        queue.length = 0
                        queue.push(JSON.stringify(value))
                    }
                    current.onerror = e=>finish({error:e.message || 'worker error'})
                    current.onmessage = e=>{
                        if (worker !== current) return
                        if (!e.data.id) return finish(e.data)
                        if (queue.length >= 256) return finish({error:'pending request limit'})
                        queue.push(JSON.stringify(e.data))
                    }
                    current.postMessage(input)
                    return 'started'
                }
                </script>
            """.trimIndent(), "text/html", "utf-8", null)
        }
        await(loaded)
    }

    private fun evaluate(script: String): String {
        val done = CountDownLatch(1)
        var output = ""
        post { renderer?.view?.evaluateJavascript(script) { output = it; done.countDown() } }
        await(done)
        return output
    }

    private fun run(input: JSONObject, resolve: (String, String) -> Any): JSONObject {
        val payload = Base64.encodeToString(input.toString().toByteArray(), Base64.NO_WRAP)
        check(evaluate("run(JSON.parse(new TextDecoder().decode(decode('$payload'))))") == "\"started\"") { "Worker startup failed" }
        val end = SystemClock.elapsedRealtime() + 32000
        var next = "next()"
        var requests = 0
        while (SystemClock.elapsedRealtime() < end) {
            val value = evaluate(next)
            next = "next()"
            if (value == "null") { Thread.sleep(10); continue }
            val json = JSONObject(JSONTokener(value).nextValue() as String)
            if (json.optString("error") == "timeout") throw ToolTimeoutError(30000)
            check(!json.has("error")) { json.toString() }
            if (!json.has("id")) return json
            require(++requests <= 2048) { "[limit] Too many file requests." }
            val response = JSONObject().put("id", json.getInt("id"))
                .put("value", resolve(json.getString("op"), json.getString("path")))
            val encoded = Base64.encodeToString(response.toString().toByteArray(), Base64.NO_WRAP)
            next = "next('$encoded')"
        }
        throw ToolTimeoutError(32000)
    }

    fun execute(input: JSONObject, resolve: (String, String) -> Any = { _, _ -> error("No file broker") }): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        val deadline = SystemClock.elapsedRealtime() + 30000
        while (!slot.tryAcquire(100, TimeUnit.MILLISECONDS)) {
            active()
            if (SystemClock.elapsedRealtime() >= deadline) throw ToolTimeoutError(30000)
        }
        var healthy = false
        try {
            active()
            load()
            return run(input, resolve).also { healthy = true }
        } finally {
            main.post {
                try {
                    renderer?.let { host ->
                        if (host.error != null) {
                            host.error = null
                            if (healthy && failure.get() == null) {
                                idle = host
                                main.postDelayed(expire, 60_000)
                            } else host.view.destroy()
                        }
                    }
                    renderer = null
                } finally { slot.release() }
            }
        }
    }

    private class LoaderClient(private val host: Renderer, private val loaded: CountDownLatch) : WebViewClient() {
        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            host.error?.set(IllegalStateException("Bash renderer stopped."))
            host.error = null
            if (idle === host) idle = null
            view.destroy()
            return true
        }

        override fun onPageFinished(view: WebView, url: String) { loaded.countDown() }
    }

    companion object {
        private val slot = java.util.concurrent.Semaphore(1, true)
        private val main = Handler(Looper.getMainLooper())
        private var idle: Renderer? = null
        private val expire = Runnable {
            val host = idle
            idle = null
            host?.view?.destroy()
        }
    }
}
