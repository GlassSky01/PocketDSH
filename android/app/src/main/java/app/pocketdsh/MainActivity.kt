package app.pocketdsh

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.WindowInsets
import android.widget.FrameLayout
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedDispatcher
import androidx.webkit.WebViewAssetLoader

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private var fileChooser: ValueCallback<Array<Uri>>? = null
    private var microphoneRequest: PermissionRequest? = null
    private var folderChooser: ((Uri?, Int) -> Unit)? = null
    private var sharedStorageSettings: (() -> Unit)? = null
    private var bridge: AndroidBridge? = null

    private val waitingSession = java.util.concurrent.atomic.AtomicReference<String?>()
    internal fun takeWaitingSession(): String? = waitingSession.getAndSet(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        WaitingNotification.session(this, intent)?.let {
            waitingSession.set(it)
            webView.evaluateJavascript("document.dispatchEvent(new Event('pocketdshwaiting'))", null)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        waitingSession.set(WaitingNotification.session(this, intent))
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this)
        bridge = AndroidBridge(this, webView)
        current = java.lang.ref.WeakReference(this)
        with(webView.settings) {
            @Suppress("SetJavaScriptEnabled")
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = true // Only the URIs returned by Android's file chooser are handed to the page.
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                assets.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (isLocalOrigin(request.url) && request.url.path?.startsWith("/assets/web/") == true) return false
                if (request.isForMainFrame && request.url.scheme in setOf("https", "http", "mailto")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    } catch (_: ActivityNotFoundException) {
                        // No installed application can open the requested link.
                    }
                }
                return true
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                fileChooser?.onReceiveValue(null)
                fileChooser = callback
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(params.createIntent(), FILE_CHOOSER)
                } catch (_: ActivityNotFoundException) {
                    fileChooser = null
                    callback.onReceiveValue(null)
                }
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                if (!isLocalOrigin(request.origin) || !request.resources.contentEquals(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))) {
                    request.deny()
                    return
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    return
                }
                microphoneRequest?.deny()
                microphoneRequest = request
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (microphoneRequest === request) microphoneRequest = null
            }
        }
        val content = FrameLayout(this).apply {
            addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        setContentView(content)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                ::handleBack,
            )
        }
        content.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
                WindowInsets.CONSUMED
            } else {
                insets
            }
        }
        content.requestApplyInsets()
        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl("$ORIGIN/assets/web/index.html")
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Legacy Android back callback")
    override fun onBackPressed() = handleBack()

    private fun handleBack() {
        webView.evaluateJavascript(
            "document.dispatchEvent(new Event('pocketdshback', {cancelable:true}))",
        ) { unhandled ->
            if (unhandled == "true" && !isDestroyed) moveTaskToBack(true)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    internal fun pickWorkspaceFolder(initial: Uri?, readOnly: Boolean = false, result: (Uri?, Int) -> Unit) {
        check(folderChooser == null) { "A folder picker is already open." }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or (if (readOnly) 0 else Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        initial?.let { intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
        folderChooser = result
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, WORKSPACE_FOLDER)
        } catch (error: Exception) {
            folderChooser = null
            throw error
        }
    }

    internal fun showWorkspaceFolder(tree: Uri) {
        val document = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        try {
            startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(document, DocumentsContract.Document.MIME_TYPE_DIR)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            // Some devices only expose directory navigation through the system chooser.
            pickWorkspaceFolder(tree) { _, _ -> }
        }
    }

    @Suppress("DEPRECATION")
    internal fun openSharedStorageSettings(result: () -> Unit) {
        check(Build.VERSION.SDK_INT >= 30) { "Shared storage access requires Android 11 or later." }
        check(sharedStorageSettings == null) { "Storage settings are already open." }
        sharedStorageSettings = result
        try {
            try {
                startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", packageName, null)),
                    SHARED_STORAGE_SETTINGS,
                )
            } catch (_: ActivityNotFoundException) {
                startActivityForResult(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), SHARED_STORAGE_SETTINGS)
            }
        } catch (error: Exception) {
            sharedStorageSettings = null
            throw error
        }
    }

    @Deprecated("Uses the Activity result callback for the WebView file chooser")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == FILE_CHOOSER) {
            val callback = fileChooser
            fileChooser = null
            callback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
        }
        if (requestCode == WORKSPACE_FOLDER) {
            val callback = folderChooser
            folderChooser = null
            callback?.invoke(data?.data?.takeIf { resultCode == RESULT_OK }, data?.flags ?: 0)
        }
        if (requestCode == SHARED_STORAGE_SETTINGS) {
            val callback = sharedStorageSettings
            sharedStorageSettings = null
            callback?.invoke()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MICROPHONE) return
        val request = microphoneRequest ?: return
        microphoneRequest = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        } else {
            request.deny()
        }
    }

    override fun onDestroy() {
        fileChooser?.onReceiveValue(null)
        microphoneRequest?.deny()
        folderChooser = null
        sharedStorageSettings = null
        if (current?.get() === this) current = null
        bridge?.close()
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private var current: java.lang.ref.WeakReference<MainActivity>? = null
        internal fun inForeground() = current?.get()?.hasWindowFocus() == true

        internal fun pendingTurnsChanged() {
            current?.get()?.webView?.evaluateJavascript("document.dispatchEvent(new Event('pocketdshturns'))", null)
        }

        internal fun jobsChanged() {
            current?.get()?.webView?.evaluateJavascript("document.dispatchEvent(new Event('pocketdshjobs'))", null)
        }

        const val ORIGIN = "https://appassets.androidplatform.net"
        private const val FILE_CHOOSER = 10
        private const val MICROPHONE = 11
        private const val WORKSPACE_FOLDER = 13
        private const val SHARED_STORAGE_SETTINGS = 14

        fun isLocalOrigin(uri: Uri): Boolean =
            uri.scheme == "https" && uri.host == "appassets.androidplatform.net" && uri.port in listOf(-1, 443)
    }
}
