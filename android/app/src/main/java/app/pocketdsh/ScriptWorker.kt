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

/** No WebView bridge. Only the explicit snapshot reaches this disposable Worker. */
internal class ScriptWorker(private val context: Context, private val active: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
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
        val source = context.assets.open("shell/worker.js").use { Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) }
        val loaded = CountDownLatch(1)
        post {
            check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROCESS) &&
                WebViewCompat.isMultiProcessEnabled()) { "Multiprocess WebView required for Bash." }
            val web = WebView(context.applicationContext)
            this.web = web
            web.settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
            }
            web.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    failure.set(IllegalStateException("Bash renderer stopped."))
                    this@ScriptWorker.web = null
                    view.destroy()
                    return true
                }
                override fun onPageFinished(view: WebView, url: String) { loaded.countDown() }
            }
            web.loadDataWithBaseURL("https://${UUID.randomUUID()}.invalid/", """
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; worker-src blob:; connect-src 'none'">
                <script>
                const url = URL.createObjectURL(new Blob([Uint8Array.from(atob('$source'),c=>c.charCodeAt(0))],{type:'text/javascript'}))
                let result = null
                function run(input) {
                    result = null
                    const worker = new Worker(url)
                    const timer = setTimeout(()=>finish({error:'timeout'}),15000)
                    function finish(value) { clearTimeout(timer); worker.terminate(); result = JSON.stringify(value) }
                    worker.onerror = e=>finish({error:e.message || 'worker error'})
                    worker.onmessage = e=>finish(e.data)
                    worker.postMessage(input)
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
        post { web?.evaluateJavascript(script) { output = it; done.countDown() } }
        await(done)
        return output
    }

    private fun run(input: JSONObject): JSONObject {
        val payload = Base64.encodeToString(input.toString().toByteArray(), Base64.NO_WRAP)
        check(evaluate("run(JSON.parse(new TextDecoder().decode(Uint8Array.from(atob('$payload'),c=>c.charCodeAt(0)))))") == "\"started\"") { "Worker startup failed" }
        val end = SystemClock.elapsedRealtime() + 20000
        while (SystemClock.elapsedRealtime() < end) {
            Thread.sleep(50)
            val value = evaluate("result")
            if (value == "null") continue
            val json = JSONObject(JSONTokener(value).nextValue() as String)
            check(!json.has("error")) { json.toString() }
            return json
        }
        error("Worker timed out")
    }

    fun execute(input: JSONObject): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        val deadline = SystemClock.elapsedRealtime() + 30000
        while (!slot.tryAcquire(100, TimeUnit.MILLISECONDS)) {
            active()
            if (SystemClock.elapsedRealtime() >= deadline) throw ToolTimeoutError(30000)
        }
        return try {
            active()
            load()
            run(input)
        } finally {
            main.post { try { web?.destroy() } finally { slot.release() } }
        }
    }

    companion object { private val slot = java.util.concurrent.Semaphore(1) }
}
