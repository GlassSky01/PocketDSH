package app.pocketdsh

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.util.concurrent.Executors

// The bridge lifecycle and its asynchronous replies are guarded by WebViewFeature checks.
@SuppressLint("RequiresFeature")
internal class AndroidBridge(private val activity: MainActivity, private val webView: WebView) {
    private val executor = Executors.newSingleThreadExecutor()
    private val available = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    private val vault = KeyVault(activity.applicationContext)
    private val folders = WorkspaceFolderBindings(activity.applicationContext)
    private val vaultAvailable = available && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    private var keysScript: ScriptHandler? = null
    private var workspacesScript: ScriptHandler? = null
    private var notificationRequested = false

    init {
        if (vaultAvailable) {
            updateKeyBootstrap(vault.snapshot())
            refreshWorkspaceBootstrap()
        }
        if (available) {
            WebViewCompat.addWebMessageListener(webView, CHANNEL, setOf(MainActivity.ORIGIN)) listener@{ _, message, origin, isMainFrame, reply ->
                if (!isMainFrame || !MainActivity.isLocalOrigin(origin)) return@listener
                val call = runCatching { JSONObject(message.data ?: "") }.getOrNull() ?: return@listener
                val id = call.optString("callId")
                val method = call.optString("method")
                val args = call.optJSONObject("args") ?: JSONObject()
                if (method == "workspace.pickFolder") {
                    val workspaceId = args.optString("id")
                    val readOnly = workspaceId == WorkspaceInstructions.DSH_HOME || workspaceId == WorkspaceInstructions.AGENTS_HOME
                    try {
                        activity.pickWorkspaceFolder(folders.get(workspaceId), readOnly) { uri, flags ->
                            executor.execute {
                                val selected = runCatching {
                                    if (uri == null) JSONObject().put("cancelled", true)
                                    else {
                                        val permission = if (readOnly) flags and android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION else flags
                                        JSONObject().put("name", folders.bind(workspaceId, uri, permission)).also { refreshWorkspaceBootstrap() }
                                    }
                                }
                                val result = JSONObject().put("callId", id)
                                selected.fold({ result.put("value", it) }, { result.put("error", it.message ?: "Could not link this folder.") })
                                activity.runOnUiThread { if (!activity.isDestroyed) reply.postMessage(result.toString()) }
                            }
                        }
                    } catch (error: Exception) {
                        reply.postMessage(JSONObject().put("callId", id).put("error", error.message ?: "Could not open the folder picker.").toString())
                    }
                    return@listener
                }
                if (method == "workspace.open") {
                    val result = JSONObject().put("callId", id)
                    try {
                        activity.showWorkspaceFolder(folders.requireFolder(args.getString("id")))
                        result.put("value", JSONObject())
                    } catch (error: Exception) {
                        result.put("error", error.message ?: "Could not open the folder.")
                    }
                    reply.postMessage(result.toString())
                    return@listener
                }
                if (method == "sharedStorage.openSettings") {
                    val result = JSONObject().put("callId", id)
                    try {
                        activity.openSharedStorageSettings {
                            if (!activity.isDestroyed) reply.postMessage(result.put("value", sharedStorageStatus()).toString())
                        }
                    } catch (_: Exception) {
                        reply.postMessage(result.put("error", "Could not open shared storage settings.").toString())
                    }
                    return@listener
                }
                if (method == "network.start" && args.optBoolean("foreground")) requestNotifications()
                executor.execute {
                    val result = JSONObject().put("callId", id)
                    var keys: JSONObject? = null
                    try {
                        val value = when (method) {
                            "vault.set" -> {
                                check(vaultAvailable) { "Update Android System WebView to store API keys." }
                                vault.save(args.getString("id"), if (args.isNull("value")) null else args.getString("value"))
                                keys = vault.snapshot()
                                JSONObject()
                            }
                            "network.start" -> StreamRequests.start(activity, args)
                            "network.poll" -> StreamRequests.poll(args.getString("id"), args.getLong("offset"))
                            "network.release" -> StreamRequests.release(args.getString("id"))
                            "sharedStorage.status" -> sharedStorageStatus()
                            "workspace.detachFolder" -> {
                                folders.detach(args.getString("id"))
                                refreshWorkspaceBootstrap()
                                JSONObject()
                            }
                            "workspace.checkInstructionDirectory" -> {
                                val directory = args.getString("directory")
                                val storage = WorkspaceFiles.storage(activity, args.getString("id"))
                                JSONObject().put("exists", storage.hasInstructionDirectory(directory))
                            }
                            else -> error("Unknown Android app operation")
                        }
                        result.put("value", value)
                    } catch (error: Exception) {
                        result.put("error", error.message ?: "Android app operation failed")
                    }
                    activity.runOnUiThread {
                        if (!activity.isDestroyed) {
                            keys?.let(::updateKeyBootstrap)
                            reply.postMessage(result.toString())
                        }
                    }
                }
            }
        }
    }

    private fun sharedStorageStatus(): JSONObject =
        JSONObject().put("supported", Build.VERSION.SDK_INT >= 30)
            .put("granted", SharedStorageFiles.isGranted())

    private fun refreshWorkspaceBootstrap() {
        if (!vaultAvailable) return
        activity.runOnUiThread {
            if (activity.isDestroyed) return@runOnUiThread
            workspacesScript?.remove()
            workspacesScript = WebViewCompat.addDocumentStartJavaScript(
                webView, "if (window === window.top) window.__pocketDshWorkspaceIds = ${folders.ids()};",
                setOf(MainActivity.ORIGIN),
            )
        }
    }

    private fun updateKeyBootstrap(keys: JSONObject) {
        keysScript?.remove()
        keysScript = WebViewCompat.addDocumentStartJavaScript(
            webView,
            "if (window === window.top) window.__pocketDshKeys = JSON.parse(${JSONObject.quote(keys.toString())});",
            setOf(MainActivity.ORIGIN),
        )
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && !notificationRequested) {
            notificationRequested = true
            if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 12)
            }
        }
    }

    fun close() {
        if (available) WebViewCompat.removeWebMessageListener(webView, CHANNEL)
        keysScript?.remove()
        workspacesScript?.remove()
        executor.shutdownNow()
    }

    companion object {
        private const val CHANNEL = "PocketDSHNative"
    }
}
