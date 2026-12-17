package app.pocketdsh

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.os.SystemClock
import android.util.Base64
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Reuse only the static loader. Each invocation gets a fresh Worker and virtual filesystem. */
internal class ScriptWorker(private val context: Context, private val active: () -> Unit) {
    /** Only an idle loader is registered. Active scripts must keep running
     * when the UI is hidden, including when the phone is locked. */
    private class Renderer(val view: WebView) : ComponentCallbacks2, Runnable {
        var error: java.util.concurrent.atomic.AtomicReference<Throwable>? = null

        fun park() {
            check(idle?.get() == null)
            idle = java.lang.ref.WeakReference(this)
            view.context.applicationContext.registerComponentCallbacks(this)
            main.postDelayed(this, 60_000)
        }

        fun detach() {
            if (idle?.get() !== this) return
            idle = null
            main.removeCallbacks(this)
            view.context.applicationContext.unregisterComponentCallbacks(this)
        }

        override fun run() {
            if (idle?.get() === this) {
                detach()
                view.destroy()
            }
        }

        override fun onConfigurationChanged(newConfig: Configuration) = Unit
        @Deprecated("Compatibility callback on older devices")
        override fun onLowMemory() = run()
        override fun onTrimMemory(level: Int) = run()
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
    private fun load(dedicated: Boolean) {
        val acquired = CountDownLatch(1)
        post {
            if (!dedicated) {
                renderer = idle?.get()
                renderer?.detach()
                renderer?.error = failure
            }
            acquired.countDown()
        }
        await(acquired)
        if (renderer != null) return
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
            val origin = "https://${UUID.randomUUID()}.invalid/"
            web.webViewClient = LoaderClient(host, loaded, origin, context.assets)
            web.loadUrl(origin + "loader.html")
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
        val budget = if (input.has("workflow")) 1_800_000L else 32_000L
        val end = SystemClock.elapsedRealtime() + budget
        var next = "next()"
        var requests = 0
        while (SystemClock.elapsedRealtime() < end) {
            val value = evaluate(next)
            next = "next()"
            if (value == "null") { Thread.sleep(10); continue }
            val json = JSONObject(JSONTokener(value).nextValue() as String)
            if (json.optString("error") == "timeout") throw ToolTimeoutError(if (input.has("workflow")) budget else 30_000L)
            check(!json.has("error")) { json.toString() }
            if (!json.has("id")) return json
            require(++requests <= 2048) { "[limit] Too many file requests." }
            val response = JSONObject().put("id", json.getInt("id"))
                .put("value", resolve(json.getString("op"), json.getString("path")))
            val encoded = Base64.encodeToString(response.toString().toByteArray(), Base64.NO_WRAP)
            next = "next('$encoded')"
        }
        throw ToolTimeoutError(budget)
    }

    fun execute(input: JSONObject, resolve: (String, String) -> Any = { _, _ -> error("No file broker") }): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        val deadline = SystemClock.elapsedRealtime() + 30000
        // A workflow awaits children which may need the regular slot for
        // local plugins or commands. Never hold that slot across an agent call.
        val dedicated = input.has("workflow")
        val permit = if (dedicated) workflows else slot
        while (!permit.tryAcquire(100, TimeUnit.MILLISECONDS)) {
            active()
            if (SystemClock.elapsedRealtime() >= deadline) throw ToolTimeoutError(30000)
        }
        var healthy = false
        try {
            active()
            load(dedicated)
            return run(input, resolve).also { healthy = true }
        } finally {
            main.post {
                try {
                    renderer?.let { host ->
                        if (host.error != null) {
                            host.error = null
                            if (!dedicated && healthy && failure.get() == null) {
                                host.park()
                            } else host.view.destroy()
                        }
                    }
                    renderer = null
                } finally { permit.release() }
            }
        }
    }

    private class LoaderClient(
        private val host: Renderer, private val loaded: CountDownLatch,
        private val origin: String, private val assets: android.content.res.AssetManager
    ) : WebViewClient() {
        // All URLs, including subresources, terminate here. No file/content URLs
        // or addJavascriptInterface are needed to load the offline interpreters.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val url = request.url.toString()
            val name = url.removePrefix(origin)
            val mime = when (name) {
                "loader.html" -> "text/html"
                "worker.js" -> "text/javascript"
                "python.wasm" -> "application/wasm"
                "python315.zip" -> "application/zip"
                else -> null
            }
            if (mime == null || url != origin + name || request.method != "GET") {
                return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), null)
            }
            return WebResourceResponse(mime, if (mime.startsWith("text/")) "UTF-8" else null, 200, "OK", mapOf(
                "Content-Security-Policy" to "default-src 'none'; script-src 'unsafe-inline' 'wasm-unsafe-eval'; " +
                    "worker-src blob:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'",
                "Cross-Origin-Opener-Policy" to "same-origin",
                "Cross-Origin-Embedder-Policy" to "require-corp",
                "Cache-Control" to "no-store",
                "X-Content-Type-Options" to "nosniff"
            ), assets.open("shell/$name"))
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
            if (request.isForMainFrame) {
                host.error?.set(IllegalStateException("Cannot load local shell: ${error.description}"))
                loaded.countDown()
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            host.error?.set(IllegalStateException("Bash renderer stopped."))
            host.error = null
            host.detach()
            view.destroy()
            return true
        }

        override fun onPageFinished(view: WebView, url: String) { loaded.countDown() }
    }

    companion object {
        private val workflows = java.util.concurrent.Semaphore(2, true)
        private val slot = java.util.concurrent.Semaphore(1, true)
        private val main = Handler(Looper.getMainLooper())
        private var idle: java.lang.ref.WeakReference<Renderer>? = null
    }
}
