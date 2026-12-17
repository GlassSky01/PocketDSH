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
    private val skillExecutor = Executors.newSingleThreadExecutor()
    private val historyExecutor = Executors.newSingleThreadExecutor()
    private val available = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    private val schedules = ScheduleReceiver.store(activity)
    private val vault = KeyVault(activity.applicationContext)
    private val folders = WorkspaceFolderBindings(activity.applicationContext)
    private val vaultAvailable = available && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    private var keysScript: ScriptHandler? = null
    private var workspacesScript: ScriptHandler? = null
    private var notificationRequested = false

    init {
        historyExecutor.execute { WorkspaceHistory(activity.fileTransactions).trim() }
        executor.execute {
            // Release obsolete instruction-only grants without removing user files or shared workspace grants.
            for (id in listOf("instruction-home-dsh", "instruction-home-agents")) runCatching { folders.detach(id) }
        }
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
                    val global = workspaceId == GlobalHome.ID
                    try {
                        val initial = if (global) GlobalHome(activity).initial(args.optBoolean("reset")) else folders.get(workspaceId)
                        activity.pickWorkspaceFolder(initial, false) { uri, flags ->
                            executor.execute {
                                val selected = runCatching {
                                    if (uri == null) JSONObject().put("cancelled", true)
                                    else if (global) GlobalHome(activity).bind(uri, flags, args.optBoolean("reset")).also { refreshWorkspaceBootstrap() }
                                    else {
                                        JSONObject().put("name", folders.bind(workspaceId, uri, flags)).also { refreshWorkspaceBootstrap() }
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
                if (method == "network.start" && args.optBoolean("foreground") ||
                    method == "schedules.call" && args.optString("method") == "schedule_create" && !args.optBoolean("preview")) {
                    requestNotifications()
                }
                val worker = when (method) {
                    "skills.list" -> skillExecutor
                    "workspace.history" -> historyExecutor
                    else -> executor
                }
                worker.execute {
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
                            "checkpoint.list", "checkpoint.read", "checkpoint.ack" -> StreamRequests.checkpoint(activity, method, args)
                            "agents.snapshot", "agents.interrupt", "agents.send", "agents.stopWorkflow" -> AgentRuns.handle(activity, method, args)
                            "sessions.index" -> SessionLibrary(activity).store(args)
                            "sessions.reset" -> {
                                SessionLibrary(activity).clear()
                                PendingTurns(activity).cancel(origin = "relay")
                            }
                            "schedules.call" -> {
                                val scope = AgentScope(args.getString("session"), args.optString("workspace"))
                                val tools = ScheduleTools(schedules, scope, args.optJSONObject("settings") ?: JSONObject(),
                                    ScheduleReceiver::notifyChanges)
                                tools.call(args.getString("method"), args.getJSONObject("input"), args.optBoolean("preview"))
                            }
                            "sessions.pending" -> {
                                val inbox = schedules.pending(PendingTurns(activity).list())
                                if (inbox.getJSONArray("entries").length() == 0) ScheduleReceiver.clearAlert(activity)
                                inbox
                            }
                            "sessions.ack" -> {
                                val delivery = args.getString("id")
                                schedules.ack(delivery, args.optBoolean("delivered", true))
                                PendingTurns(activity).ack(delivery)
                            }
                            "agent.release" -> {
                                val scope = args.optString("session").takeIf { it.isNotEmpty() }
                                AndroidShell.reset(scope)
                                AgentRuns.clear(activity, scope)
                                SessionLibrary(activity).clear(scope)
                                PendingTurns(activity).cancel(scope)
                                schedules.clear(scope)
                                McpConnections.reset(scope = scope)
                            }
                            "jobs.list" -> ShellJobs.snapshot()
                            "jobs.inspect" -> ShellJobs.inspect(args.getString("session"), args.getString("job_id"))
                            "jobs.claim" -> ShellJobs.claim(args.getString("session"), args.getString("job_id"))
                            "jobs.stop" -> ShellJobs.call(args.getString("session"), "job_kill",
                                JSONObject().put("job_id", args.getString("job_id")).put("reason", "Stopped by user")) {}
                            "shell.reset" -> {
                                AndroidShell.reset(args.optString("session").takeIf { it.isNotEmpty() })
                                JSONObject()
                            }
                            "mcp.status" -> McpConnections.status()
                            "mcp.reset" -> McpConnections.reset(args.getString("id"))
                            "network.start" -> StreamRequests.start(activity, args)
                            "network.decide" -> StreamRequests.decide(args)
                            "network.waitingSession" -> JSONObject().put("session", activity.takeWaitingSession())
                            "network.answer" -> StreamRequests.answer(args)
                            "network.poll" -> StreamRequests.poll(args.getString("id"), args.getLong("offset"), args.optString("knownToken"))
                            "network.release" -> StreamRequests.release(args.getString("id"))
                            "skills.list" -> {
                                val workspace = args.optString("id").takeIf { it.isNotEmpty() }?.let {
                                    require(it != GlobalHome.ID && !it.startsWith("instruction-home-"))
                                    WorkspaceFiles.storage(activity, validateWorkspaceId(it))
                                }
                                val home = runCatching { GlobalHome(activity).storage() }.getOrNull()
                                WorkspaceSkills(workspace, home, {}, "", "") { activity.assets.open("skills/pocketdsh-doc/README.md").bufferedReader().use { it.readText() } }.userCatalog()
                            }
                            "workspace.history" -> HistoryActions(activity.applicationContext).call(args)
                            "workspace.openDelivery" -> Deliverables.open(activity, args)
                            "workspace.diffPage" -> DiffPages.read(java.io.File(activity.filesDir, "workspace-runs/diffs"),
                                args.getString("ref"), args.getInt("page"))
                            "sharedStorage.status" -> sharedStorageStatus()
                            "globalHome.readInstructions" -> GlobalHome(activity).instructions()
                            "globalHome.saveInstructions" -> GlobalHome(activity).instructions(args)
                            "globalHome.status" -> GlobalHome(activity).status()
                            "globalHome.reset" -> GlobalHome(activity).reset().also { refreshWorkspaceBootstrap() }
                            "workspace.detachFolder" -> {
                                val workspace = args.getString("id")
                                folders.detach(workspace)
                                schedules.detach(workspace)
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
            .put("homeLinked", folders.get(GlobalHome.ID) != null)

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
        skillExecutor.shutdownNow()
        historyExecutor.shutdown()
        if (available) WebViewCompat.removeWebMessageListener(webView, CHANNEL)
        keysScript?.remove()
        workspacesScript?.remove()
        executor.shutdownNow()
    }

    companion object {
        private const val CHANNEL = "PocketDSHNative"
    }
}
