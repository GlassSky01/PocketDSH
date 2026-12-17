package app.pocketdsh

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Base64
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLStreamHandler
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Exercises the real foreground service with an in-process provider fixture. */
class WorkspaceLockVerification : Instrumentation() {
    private val firstRequest = CountDownLatch(1)
    private val continueWhileLocked = CountDownLatch(1)
    private val finishMessages = CountDownLatch(1)
    private val finishCompletion = CountDownLatch(1)
    private val fixtureFailure = AtomicReference<Throwable?>()
    private var sharedStorageMode: String? = null
    private var agentContextMode = false
    private var workspaceOnly = false
    private var shellIsolation = false
    private var justBash = false
    private var gitScale = false
    private var gitReplay = false
    private var mcp = false
    private var plugins = false
    private var sessionTools = false
    private var team = false
    private var agents = false
    private var workflow = false
    private var schedules = false
    private var panels = false
    private var guests = false
    private var recoveryTest: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        sharedStorageMode = arguments?.getString("sharedStorage")
        agentContextMode = arguments?.getString("agentContext") == "true"
        workspaceOnly = arguments?.getString("workspaceOnly") == "true"
        shellIsolation = arguments?.getString("shellIsolation") == "true"
        gitScale = arguments?.getString("gitScale") == "true"
        recoveryTest = arguments?.getString("recovery")
        mcp = arguments?.getString("mcp") == "true"
        plugins = arguments?.getString("plugins") == "true"
        sessionTools = arguments?.getString("sessionTools") == "true"
        team = arguments?.getString("team") == "true"
        agents = arguments?.getString("agents") == "true"
        workflow = arguments?.getString("workflow") == "true"
        schedules = arguments?.getString("schedules") == "true"
        panels = arguments?.getString("panels") == "true"
        guests = arguments?.getString("guests") == "true"
        gitReplay = arguments?.getString("gitReplay") == "true"
        justBash = arguments?.getString("justBash") == "true"
        start()
    }

    override fun onStart() {
        val report = Bundle()
        try {
            val mode = sharedStorageMode
            if (recoveryTest != null) {
                report.putString("stream", RecoveryVerification(this).run(checkNotNull(recoveryTest)))
            } else if (mcp) {
                report.putString("stream", verifyMcp(targetContext.cacheDir))
            } else if (plugins) {
                report.putString("stream", verifyPlugins(targetContext))
            } else if (sessionTools) {
                report.putString("stream", verifySessionTools(targetContext))
            } else if (team) {
                report.putString("stream", verifyTeamBoard())
            } else if (agents) {
                report.putString("stream", verifyAgentGroup(targetContext))
            } else if (workflow) {
                report.putString("stream", verifyWorkflow(targetContext))
            } else if (schedules) {
                report.putString("stream", verifySchedules(targetContext))
            } else if (panels) {
                report.putString("stream", verifyPanels())
            } else if (guests) {
                report.putString("stream", JustBashVerification(this).use { it.verifyGuests() })
            } else if (gitReplay) {
                report.putString("stream", JustBashVerification(this).use { it.verifyReplay() })
            } else if (gitScale) {
                report.putString("stream", verifyGitScale(targetContext))
            } else if (justBash && !workspaceOnly) {
                report.putString("stream", JustBashVerification(this).use { it.verify() })
            } else if (shellIsolation) {
                report.putString("stream", verifyShellIsolation(targetContext))
            } else if (agentContextMode) {
                verifyAgentContext(targetContext.cacheDir)
                verifyAndroidImages(targetContext.cacheDir)
                report.putString("stream", "PASS: Runtime and time context, workspace instructions, MCP, and saved tool output.\n")
            } else if (mode == null) {
                if (!workspaceOnly) verifyAppStorage()
                verifyWorkspaceFolder()
                val result = if (workspaceOnly) "Model file deletion in the authorized Android workspace."
                    else "Workspace streaming, folder operations, model file deletion, web search, tool-result pruning and context-overflow recovery while locked."
                report.putString("stream", "PASS: $result\n")
            } else {
                check(mode in setOf("granted", "denied"))
                verifySharedStorage(mode == "granted")
                val result = if (mode == "granted") "Authorized chat found and read the Download log without a workspace."
                else "Shared storage tools rejected access."
                report.putString("stream", "PASS: Shared storage permission ($mode). $result\n")
            }
            finish(Activity.RESULT_OK, report)
        } catch (failure: Throwable) {
            report.putString("stream", failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, report)
        }
    }

    private fun verifySharedStorage(granted: Boolean) {
        val id = UUID.randomUUID().toString()
        val name = "PocketDSH-$id.log"
        val folder = "Download/PocketDSH-$id"
        val relative = "$folder/$name"
        val fixture = "sample failure $id"
        val storage = SharedStorageFiles {}
        check(SharedStorageFiles.isGranted() == granted) { "Configure MANAGE_EXTERNAL_STORAGE before running this test." }
        if (!granted) {
            check(runCatching { storage.search(name, folder, "name") }.isFailure)
            check(runCatching { storage.readText(relative) }.isFailure)
            return
        }
        @Suppress("DEPRECATION")
        val root = File(Environment.getExternalStorageDirectory(), folder)
        check(root.mkdir())
        val file = File(root, name)
        try {
            file.writeText(fixture)
            val names = storage.search(name, folder, "name")
            check(names.contains(relative)) { "Search result: $names" }
            check(storage.search(fixture, folder, "text").contains(relative))
            check(storage.readText(relative) == fixture)
            check(runCatching { storage.readText("/sdcard/$relative") }.isFailure)
            check(runCatching { storage.readText("Download/../$relative") }.isFailure)
            check(runCatching { storage.search(name, "Android/data", "name") }.isFailure)

            URL.setURLStreamHandlerFactory { scheme ->
                if (scheme != "https") null else object : URLStreamHandler() {
                    override fun openConnection(url: URL): HttpURLConnection = sharedStorageConnection(url, relative, name, fixture)
                }
            }
            val request = JSONObject().put("id", id).put("url", "https://fixture.pocketdsh.test/messages")
                .put("method", "POST").put("headers", JSONObject())
                .put("workspace", JSONObject().put("openAI", false).put("sharedStorage", true).put("filePolicy", "read-only"))
                .put("body", """{"messages":[{"role":"user","content":"Find the test log in Download."}]}""")
            StreamRequests.start(targetContext, request)
            var offset = 0L
            val output = ByteArrayOutputStream()
            check(awaitState {
                val data = StreamRequests.poll(id, offset)
                val bytes = Base64.decode(data.getString("chunk"), Base64.NO_WRAP)
                output.write(bytes)
                offset += bytes.size
                data.getBoolean("done")
            })
            check(output.toString(Charsets.UTF_8.name()).contains("Found and read the log")) {
                fixtureFailure.get()?.stackTraceToString() ?: output.toString(Charsets.UTF_8.name())
            }
        } finally {
            StreamRequests.release(id)
            file.delete()
            root.delete()
            File(targetContext.filesDir, "workspace-runs/$id.jsonl").delete()
        }
    }

    private fun sharedStorageConnection(url: URL, path: String, name: String, fixture: String): HttpURLConnection =
        object : HttpURLConnection(url) {
            private val body = ByteArrayOutputStream()
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = 200
            override fun getContentType() = "text/event-stream"
            override fun getOutputStream() = body
            override fun getInputStream(): InputStream = try {
                val input = JSONObject(body.toString(Charsets.UTF_8.name()))
                val definitions = input.getJSONArray("tools")
                check(input.getBoolean("stream"))
                // An authorized global directory, goals and skills are independent
                // of shared storage. Assert the exact shared surface and read policy.
                val names = definitions.objects().map { it.getString("name") }
                check(names.filter { "shared" in it }.sorted() == listOf("read_shared_file", "search_shared_files"))
                check(names.none { it in setOf("write", "write_binary", "edit", "apply_patch", "delete_workspace_file",
                    "delete_workspace_folder", "move_workspace_folder", "create_workspace_folder",
                    "rename_workspace_folder", "android_shell", "get_workspace_location") })
                val results = input.getJSONArray("messages").objects().flatMap {
                    it.optJSONArray("content")?.objects().orEmpty()
                }.filter { it.optString("type") == "tool_result" }
                fun result(id: String) = results.single { it.getString("tool_use_id") == id }
                    .also { check(!it.optBoolean("is_error")) }.getString("content")
                fun tool(tool: String, args: JSONObject) =
                    JSONObject().put("type", "tool_use").put("id", tool).put("name", tool).put("input", args)
                val block = when (results.size) {
                    0 -> tool("search_shared_files", JSONObject().put("query", name).put("directory", path.substringBeforeLast('/')).put("mode", "name"))
                    1 -> {
                        check(result("search_shared_files").contains(path))
                        tool("read_shared_file", JSONObject().put("path", path))
                    }
                    2 -> {
                        check(result("read_shared_file") == fixture)
                        JSONObject().put("type", "text").put("text", "Found and read the log")
                    }
                    else -> error("Unexpected shared storage tool loop")
                }
                val reason = if (results.size == 2) "end_turn" else "tool_use"
                val frames = listOf(
                    JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", block),
                    JSONObject().put("type", "content_block_stop").put("index", 0),
                    JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", reason)),
                    JSONObject().put("type", "message_stop"),
                ).joinToString("") { "data: $it\n\n" }
                ByteArrayInputStream(frames.toByteArray())
            } catch (failure: Throwable) {
                fixtureFailure.set(failure)
                throw failure
            }
        }

    private fun verifyAppStorage() {
        val id = UUID.randomUUID().toString()
        val fixtureId = "verification:$id"
        val fixtureKey = "local-fixture-$id"
        var activity = launch()
        try {
            check(awaitState(40_000) { evaluate(activity, "Boolean(document.querySelector('textarea')) && Boolean(window.PocketDSHNative)") == "true" }) {
                "The packaged chat screen or Android bridge did not load."
            }
            evaluate(activity, """
                (() => {
                  const channel = window.PocketDSHNative, original = channel.onmessage;
                  channel.onmessage = (event) => {
                    const reply = JSON.parse(event.data);
                    if (reply.callId === 'verification') window.__verificationKeySaved = !reply.error;
                    else original?.call(channel, event);
                  };
                  channel.postMessage(JSON.stringify({callId:'verification', method:'vault.set', args:{id:'$fixtureId',value:'$fixtureKey'}}));
                  const request = indexedDB.open('chat-demo');
                  request.onsuccess = () => {
                    const db = request.result, now = Date.now();
                    const summary = {id:'$id', title:'PocketDSH storage fixture', createdAt:now, updatedAt:now};
                    const tx = db.transaction(['sessions','sessionSummaries'],'readwrite');
                    tx.objectStore('sessions').put({...summary,messages:[{id:'test-user',role:'user',createdAt:now,content:'Local stored conversation',files:[]}]});
                    tx.objectStore('sessionSummaries').put({...summary,fileIds:[]});
                    tx.oncomplete = () => { db.close(); window.__verificationHistorySaved = true; };
                  };
                })()
            """.trimIndent())
            check(awaitState { evaluate(activity, "window.__verificationKeySaved === true && window.__verificationHistorySaved === true") == "true" }) {
                "The WebView could not save test history and send a vault request."
            }
            val encrypted = targetContext.getSharedPreferences("provider-keys", 0).getString(fixtureId, null)
            check(encrypted != null && !encrypted.contains(fixtureKey))
            runOnMainSync { activity.finish() }
            activity = launch()
            check(awaitState(40_000) { evaluate(activity, "Boolean(document.querySelector('textarea'))") == "true" })
            check(KeyVault(targetContext).snapshot().getString(fixtureId) == fixtureKey)
            evaluate(activity, """
                (() => {
                  document.querySelector('[role=dialog] button[aria-label="Close"], [role=dialog] button[aria-label="关闭"]')?.click();
                  document.querySelector('button[aria-label="Open sidebar"], button[aria-label="打开边栏"]')?.click();
                })()
            """.trimIndent())
            check(awaitState {
                evaluate(activity, "Array.from(document.querySelectorAll('button')).some(button => button.textContent.includes('PocketDSH storage fixture'))") == "true"
            }) { "The saved chat did not appear in history after reopening." }
        } finally {
            KeyVault(targetContext).save(fixtureId, null)
            runCatching {
                evaluate(activity, """
                    (() => {
                      const request = indexedDB.open('chat-demo');
                      request.onsuccess = () => {
                        const db = request.result, tx = db.transaction(['sessions','sessionSummaries'],'readwrite');
                        tx.objectStore('sessions').delete('$id');
                        tx.objectStore('sessionSummaries').delete('$id');
                        tx.oncomplete = () => { db.close(); window.__verificationCleaned = true; };
                      };
                    })()
                """.trimIndent())
                awaitState { evaluate(activity, "window.__verificationCleaned === true") == "true" }
            }
            runOnMainSync { activity.finish() }
        }
    }

    internal fun launch(): Activity = startActivitySync(
        Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )

    internal fun evaluate(activity: Activity, script: String): String? {
        val result = AtomicReference<String?>()
        val completed = CountDownLatch(1)
        runOnMainSync {
            val frame = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
            val webView = frame.getChildAt(0) as WebView
            webView.evaluateJavascript(script) { value -> result.set(value); completed.countDown() }
        }
        return if (completed.await(12, TimeUnit.SECONDS)) result.get() else null
    }

    private fun verifyWorkspaceFolder() {
        val id = UUID.randomUUID().toString()
        val folder = "PocketDSH-$id"
        val publicPath = "/sdcard/Documents/$folder"
        shell("mkdir -p $publicPath/nested")
        shell("touch $publicPath/nested/source.txt")
        check(shell("ls $publicPath/nested").trim() == "source.txt") { "The shared storage fixture could not be created." }
        val bindings = WorkspaceFolderBindings(targetContext)
        val activity = launch() as MainActivity
        try {
            val initial = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents/$folder")
            val selected = AtomicReference<String?>()
            runOnMainSync {
                activity.pickWorkspaceFolder(initial) { uri, flags ->
                    selected.set(if (uri == null) "Cancelled" else runCatching { bindings.bind(id, uri, flags) }
                        .getOrElse { it.stackTraceToString() })
                }
            }
            check(awaitState(25_000) {
                val insideFixture = uiAutomation.rootInActiveWindow
                    ?.findAccessibilityNodeInfosByText("nested")
                    ?.any { it.text?.toString() == "nested" } == true
                if (insideFixture) clickSystemButton("Use this folder", "使用此文件夹")
                else {
                    clickSystemButton(folder) || clickSystemButton("Documents")
                    false
                }
            }) {
                "Android's folder selection button did not appear. ${screenLabels(uiAutomation.rootInActiveWindow)}"
            }
            check(awaitState { clickSystemButton("Allow", "允许") }) {
                "Android's directory access confirmation did not appear."
            }
            check(awaitState { selected.get() != null })
            check(selected.get() == folder) { "Unexpected selection result: ${selected.get()}" }
            val storage = WorkspaceFiles.storage(targetContext, id)
            check(storage.list() == listOf("nested/source.txt"))
            check(storage.location().contains("Documents/$folder"))
            check(storage.listFolder(".") == listOf("nested/"))
            check(storage.createFolder("empty") == "empty")
            check(storage.listFolder(".").contains("empty/"))
            check(storage.renameFolder("empty", "renamed") == "renamed")
            check(storage.moveFolder("renamed", "nested") == "nested/renamed")
            check("renamed/" in storage.listFolder("nested"))
            val nestedRoot = storage.subtree("nested/renamed")
            check(storage.containsFolderById(nestedRoot))
            check(nestedRoot.containsFolderById(nestedRoot))
            check(!nestedRoot.containsFolderById(storage))
            check(runCatching { storage.checkOutsideOtherRoot("nested", nestedRoot) }
                .exceptionOrNull()?.message?.contains("active root") == true)
            storage.checkOutsideOtherRoot("nested/renamed", storage)
            check(runCatching { storage.listFolder("..") }.isFailure)
            check(runCatching { storage.createFolder("../outside") }.isFailure)
            check(runCatching { storage.deleteFolder(".", true) }.isFailure)
            check(runCatching { storage.deleteFolder("../outside", true) }.isFailure)
            check(runCatching { storage.deleteFolder("nested/source.txt", true) }.isFailure)
            check(runCatching { storage.deleteFolder("nested", false) }.isFailure)
            storage.deleteFolder("nested/renamed", false)
            storage.createFolder("remove")
            storage.createFolder("remove/sub")
            WorkspaceFiles.writeText(storage, "remove/sub/child.txt", "test")
            verifyRecoveryActions(targetContext, id, storage)
            storage.deleteFolder("remove", true)
            check(!storage.exists("remove") && !storage.exists("nested/renamed"))
            check(runCatching { storage.deleteFile("nested") }.isFailure)
            check(runCatching { storage.deleteFile("../outside") }.isFailure)
            check(runCatching { storage.deleteFile("nested/missing.txt") }.isFailure)
            check(WorkspaceFiles.readText(storage, "nested/source.txt").isEmpty())
            WorkspaceFiles.writeText(storage, "nested/source.txt", "updated fixture")
            WorkspaceFiles.writeText(storage, "nested/result.txt", "new fixture")
            check(searchFiles(storage, ".", false, "grep", JSONObject().put("pattern", "updated fixture"), {})
                .contains("nested/source.txt\nLine 1: updated fixture"))
            check(searchFiles(storage, ".", false, "grep", JSONObject().put("pattern", "missing text"), {}) ==
                "No matches found")
            check(shell("cat $publicPath/nested/source.txt") == "updated fixture")
            if (justBash) JustBashVerification(this).use { it.verifyStorage(storage, "nested/source.txt") }
            check(shell("cat $publicPath/nested/result.txt") == "new fixture")
            fun sandbox(cmd: String) = WorkspaceShell(cmd, storage, null).execute(true, targetContext.fileTransactions, {},
                { argv, input -> isolatedFilter(targetContext, argv, input) }) { _, _, _ -> }
            check(sandbox("cat nested/source.txt | grep updated").content.contains("updated fixture"))
            check(!sandbox("echo temporary > nested/sandbox.txt").isError)
            check(!sandbox("sed -i 's/temporary/persisted/g' nested/sandbox.txt").isError)
            check(shell("cat $publicPath/nested/sandbox.txt").trim() == "persisted")
            check(sandbox("cd nested && cp sandbox.txt copy.txt && mv copy.txt moved.txt && cat moved.txt").content.trim() == "persisted")
            check(sandbox("cat nested/missing.txt || echo missing").content.contains("missing"))
            check(!sandbox("rm nested/moved.txt").isError)
            storage.deleteFile("nested/sandbox.txt")
            val grant = WorkspaceFolderBindings(targetContext).get(id)
            check(targetContext.contentResolver.persistedUriPermissions.any { it.uri == grant && it.isReadPermission })
            verify(activity, id, storage)
            check(!storage.exists("nested/delete-fixture.txt"))
            shell("wm dismiss-keyguard")
            runOnMainSync { activity.showWorkspaceFolder(checkNotNull(grant)) }
            check(awaitState(20_000) {
                uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("nested")
                    ?.any { it.text?.toString() == "nested" } == true
            }) { "Show in folder did not open the linked directory. ${screenLabels(uiAutomation.rootInActiveWindow)}" }
            shell("input keyevent 4")
            bindings.detach(id)
            check(runCatching { WorkspaceFiles.storage(targetContext, id) }.isFailure)
            check(runCatching { storage.deleteFile("nested/result.txt") }.isFailure)
            check(runCatching { sandbox("echo denied > nested/result.txt") }.isFailure)
            check(shell("cat $publicPath/nested/result.txt") == if (workspaceOnly) "new fixture" else "Workspace agent result")
            check(targetContext.contentResolver.persistedUriPermissions.none { it.uri == grant })
        } finally {
            bindings.detach(id)
            runOnMainSync { activity.finish() }
            shell("rm -f $publicPath/nested/source.txt $publicPath/nested/result.txt $publicPath/nested/delete-fixture.txt $publicPath/nested/sandbox.txt $publicPath/nested/moved.txt $publicPath/nested/copy.txt")
            shell("rmdir $publicPath/nested/renamed")
            shell("rmdir $publicPath/empty $publicPath/renamed")
            shell("rmdir $publicPath/nested $publicPath")
        }
    }

    private fun clickSystemButton(vararg labels: String): Boolean {
        val root = uiAutomation.rootInActiveWindow ?: return false
        return labels.asSequence().flatMap { root.findAccessibilityNodeInfosByText(it).asSequence() }
            .filter { node -> node.isEnabled && labels.any { it.equals(node.text?.toString(), ignoreCase = true) } }
            .any { node ->
                val button = generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
                button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
    }

    private fun screenLabels(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        return listOfNotNull(node.text, node.contentDescription).joinToString(" ") +
            (0 until node.childCount).joinToString(" ") { screenLabels(node.getChild(it)) }
    }

    private fun verify(activity: Activity, workspace: String, storage: WorkspaceStorage) {
        URL.setURLStreamHandlerFactory { scheme ->
            if (scheme != "https") null else object : URLStreamHandler() {
                override fun openConnection(url: URL): HttpURLConnection {
                    check(url.host == "fixture.pocketdsh.test")
                    return FixtureConnection(url)
                }
            }
        }
        WorkspaceFiles.writeText(storage, "nested/delete-fixture.txt", "Disposable fixture")
        if (workspaceOnly) {
            verifyCompletion(activity, workspace)
            return
        }
        val context = targetContext
        val requestId = UUID.randomUUID().toString()
        storage.deleteFile("nested/result.txt")
        WorkspaceFiles.writeText(storage, "nested/source.txt", "original fixture content\n" +
            "discard this middle\n".repeat(900) + "\nend of fixture")
        val power = context.getSystemService(PowerManager::class.java)
        try {
            check(power.isInteractive) { "Start verification with the emulator screen on." }
            val request = JSONObject().put("id", requestId).put("url", "https://fixture.pocketdsh.test/anthropic/v1/messages")
                .put("method", "POST").put("headers", JSONObject()).put("foreground", true)
                .put("workspace", JSONObject().put("id", workspace).put("openAI", false)
                    .put("compaction", JSONObject().put("window", 20_000).put("threshold", 6500)
                        .put("retain", 1200).put("summaryLimit", 1024)))
                .put("body", JSONObject()
                    .put("model", "deepseek-flash")
                    .put("thinking", JSONObject().put("type", "disabled"))
                    .put("tools", JSONArray().put(serverTool("deepseek_web_search")).put(serverTool("deepseek_read_url")))
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Read the local source and check the public reference"))).toString())
            StreamRequests.start(activity, request)
            check(firstRequest.await(10, TimeUnit.SECONDS)) { "The foreground request did not start." }
            shell("input keyevent 223")
            check(awaitState { !power.isInteractive }) { "The emulator screen did not switch off." }
            continueWhileLocked.countDown()

            val events = verifyStream(requestId, finishMessages, "Workspace agent", " finished", "message_stop")
            check(!power.isInteractive) { "The request unexpectedly turned the screen on." }
            check(WorkspaceFiles.readText(storage, "nested/result.txt") == "Workspace agent result")
            val steps = File(context.filesDir, "workspace-runs/$requestId.jsonl").readLines().map(::JSONObject)
            check(steps.map { it.getString("tool") } == listOf("web_search", "web_fetch", "glob", "read", "grep", "write"))
            check(steps.all { it.getBoolean("ok") })
            verifyToolEvents(events, steps.map { it.getString("tool") })
            verifyCompletion(activity, workspace)
        } finally {
            continueWhileLocked.countDown()
            finishMessages.countDown()
            StreamRequests.release(requestId)
            shell("input keyevent 224")
            File(context.filesDir, "workspace-runs/$requestId.jsonl").delete()
        }
    }

    private fun verifyCompletion(activity: Activity, workspace: String) {
        val id = UUID.randomUUID().toString()
        val request = JSONObject().put("id", id).put("url", "https://fixture.pocketdsh.test/chat/completions")
            .put("method", "POST").put("headers", JSONObject())
            .put("workspace", JSONObject().put("id", workspace).put("openAI", true)
                .put("compaction", JSONObject().put("window", 20_000).put("threshold", 6500)
                    .put("retain", 1200).put("summaryLimit", 1024)))
            .put("body", JSONObject().put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", "Fixture system"))
                .put(JSONObject().put("role", "user").put("content", "Old request " + "history ".repeat(250)))
                .put(JSONObject().put("role", "assistant").put("content", "Old response"))
                .put(JSONObject().put("role", "user").put("content", "Delete nested/delete-fixture.txt"))).toString())
        if (workspaceOnly) {
            request.getJSONObject("workspace").remove("compaction")
            request.put("body", """{"messages":[{"role":"system","content":"Fixture system"},{"role":"user","content":"Delete nested/delete-fixture.txt"}]}""")
        }
        try {
            StreamRequests.start(activity, request)
            val events = verifyStream(id, finishCompletion, "Completion first", "Completion last", "[DONE]")
            verifyToolEvents(events, listOf("delete_workspace_file"))
        } finally {
            finishCompletion.countDown()
            StreamRequests.release(id)
            File(targetContext.filesDir, "workspace-runs/$id.jsonl").delete()
        }
    }

    private fun verifyToolEvents(stream: String, names: List<String>) {
        val events = stream.lineSequence().filter { it.startsWith("data:") && it.contains("\"pocketdsh_tool\"") }
            .map { JSONObject(it.substringAfter("data:").trim()) }.toList()
        check(events.size == names.size * 2)
        events.chunked(2).zip(names).forEach { (pair, name) ->
            check(pair.map { it.getString("status") } == listOf("wip", "done"))
            check(pair.all { it.getString("name") == name && it.has("input") })
            check(pair.last().getLong("durationMs") >= 0)
            check(pair.first().getString("id") == pair.last().getString("id"))
        }
    }

    private fun verifyStream(id: String, finish: CountDownLatch, first: String, last: String, terminal: String): String {
        var offset = 0L
        val output = ByteArrayOutputStream()
        fun poll(): Boolean {
            val data = try {
                StreamRequests.poll(id, offset)
            } catch (error: Exception) {
                throw fixtureFailure.get() ?: error
            }
            val bytes = Base64.decode(data.getString("chunk"), Base64.NO_WRAP)
            output.write(bytes)
            offset += bytes.size
            return data.getBoolean("done")
        }
        check(awaitState {
            check(!poll()) { fixtureFailure.get()?.stackTraceToString() ?: "The stream ended before the provider sent the final part." }
            output.toString(Charsets.UTF_8.name()).contains(first)
        }) { "The first delta was buffered instead of being published." }
        val partial = output.toString(Charsets.UTF_8.name())
        check(!partial.contains(last) && !partial.contains(terminal))
        finish.countDown()
        check(awaitState { poll() }) { "The native stream did not finish." }
        val complete = output.toString(Charsets.UTF_8.name())
        check(complete.contains(last) && complete.contains(terminal) &&
            !complete.contains("\"error\"") && !complete.contains("private test checkpoint")) {
            fixtureFailure.get()?.stackTraceToString() ?: complete
        }
        return complete
    }

    internal fun awaitState(timeout: Long = 10_000, check: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check()) return true
            SystemClock.sleep(100)
        }
        return false
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command)).use { it.bufferedReader().readText() }

    private fun serverTool(name: String) = JSONObject().put("type", name).put("name", name)

    private inner class FixtureConnection(url: URL) : HttpURLConnection(url) {
        private val body = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getOutputStream() = body
        override fun getResponseCode(): Int = 200
        override fun getContentType(): String = getRequestProperty("Accept")

        override fun getInputStream(): InputStream = try {
            if (url.path.endsWith("/completions")) completionResponse() else fixtureResponse()
        } catch (error: Throwable) {
            fixtureFailure.compareAndSet(null, error)
            throw error
        }

        private fun fixtureResponse(): InputStream {
            val input = JSONObject(body.toString(Charsets.UTF_8.name()))
            val messages = input.getJSONArray("messages")
            val definitions = input.getJSONArray("tools")
            check(input.getJSONObject("thinking").getString("type") == "disabled")
            val sourceUrl = "https://example.org/reference"
            val serverTool = definitions.getJSONObject(0).optString("type")
            if (serverTool.isNotEmpty()) {
                check(contentType == "application/json")
                check(definitions.length() == 1 && messages.length() == 1 && !input.getBoolean("stream"))
                val prompt = messages.getJSONObject(0).getString("content")
                val block = when (serverTool) {
                    "deepseek_web_search" -> {
                        check(prompt.endsWith("public fixture") && !prompt.contains("local source"))
                        JSONObject().put("type", "web_search_tool_result")
                            .put("content", JSONArray().put(JSONObject().put("type", "web_search_result")
                                .put("url", sourceUrl).put("title", "Public reference").put("snippet", "Verified public result")))
                    }
                    "deepseek_read_url" -> {
                        check(prompt.endsWith(sourceUrl))
                        JSONObject().put("type", "web_fetch_tool_result")
                            .put("content", JSONObject().put("type", "web_fetch_result").put("url", sourceUrl))
                    }
                    else -> error("Unexpected server tool")
                }
                return response(JSONArray().put(block).put(JSONObject().put("type", "text").put("text", "Reference summary")), "end_turn")
            }
            check(input.getBoolean("stream") && contentType == "text/event-stream")
            val tools = (0 until definitions.length()).map(definitions::getJSONObject)
            check(tools.none { it.has("type") })
            check(tools.map { it.getString("name") }.containsAll(listOf("web_search", "web_fetch", "glob")))
            val results = (0 until messages.length()).map(messages::getJSONObject).mapNotNull { message ->
                message.optJSONArray("content")?.optJSONObject(0)?.takeIf { it.optString("type") == "tool_result" }
            }.map { result ->
                check(!result.getBoolean("is_error")) { result.getString("content") }
                result.getString("content")
            }
            val question = messages.getJSONObject(0).getString("content")
            if (messages.optJSONObject(messages.length() - 1)?.optString("content")
                    ?.startsWith("Condense the preceding conversation") == true) {
                check(question.contains("Read the local source and check the public reference"))
                check(results.size == 5 && results[3].contains("tool result middle pruned"))
                check(!targetContext.getSystemService(PowerManager::class.java).isInteractive)
                return ByteArrayInputStream((
                    frame(JSONObject("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"private test checkpoint"}}""")) +
                    frame(JSONObject("""{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""")) +
                    frame(JSONObject("""{"type":"message_stop"}"""))
                ).toByteArray())
            }
            if ("private test checkpoint" in question) {
                check(question.contains("Read the local source") && results.single().contains("Created file"))
                check(messages.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("id") ==
                    messages.getJSONObject(2).getJSONArray("content").getJSONObject(0).getString("tool_use_id"))
                return messagesStream(JSONObject().put("type", "text").put("text", "Workspace agent finished"))
            }
            val block = when (results.size) {
                0 -> {
                    firstRequest.countDown()
                    check(continueWhileLocked.await(10, TimeUnit.SECONDS))
                    tool("web_search", JSONObject().put("query", "public fixture"))
                }
                1 -> {
                    val result = JSONObject(results[0]).getJSONArray("sources").getJSONObject(0)
                    check(result.getString("excerpt") == "Verified public result" && result.getString("url") == sourceUrl)
                    tool("web_fetch", JSONObject().put("url", sourceUrl))
                }
                2 -> {
                    check(results[1].contains("Reference summary"))
                    tool("glob", JSONObject().put("pattern", "**/*"))
                }
                3 -> {
                    check(results[2].contains("source.txt"))
                    tool("read", JSONObject().put("file_path", "nested/source.txt"))
                }
                4 -> {
                    check(results[3].contains("original fixture content") && results[3].contains("end of fixture"))
                    check(results[3].contains("tool result middle pruned") && results[3].length < 5300)
                    tool("grep", JSONObject().put("pattern", "fixture"))
                }
                5 -> {
                    check(results[4].contains("source.txt\nLine 1:"))
                    tool("write", JSONObject().put("file_path", "nested/result.txt").put("content", "Workspace agent result"))
                }
                6 -> {
                    check(results[5].contains("Created file"))
                    return ByteArrayInputStream(frame(JSONObject(
                        """{"error":{"code":"context_length_exceeded","message":"Context window exceeded"}}"""
                    )).toByteArray())
                }
                else -> error("Unexpected tool loop")
            }
            return messagesStream(block)
        }

        private fun tool(name: String, args: JSONObject) =
            JSONObject().put("type", "tool_use").put("id", name).put("name", name).put("input", args)

        private fun response(blocks: JSONArray, reason: String) =
            ByteArrayInputStream(JSONObject().put("content", blocks).put("stop_reason", reason).toString().toByteArray())

        private fun messagesStream(block: JSONObject): InputStream {
            val type = block.getString("type")
            fun event(name: String) = JSONObject().put("type", name).put("index", 0)
            fun delta(value: JSONObject) = frame(event("content_block_delta").put("delta", value))
            fun finish(reason: String) = frame(event("content_block_stop")) +
                frame(JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", reason))) +
                frame(JSONObject().put("type", "message_stop"))
            if (type == "text") {
                val start = frame(event("content_block_start").put("content_block", block.put("text", "")))
                val first = delta(JSONObject().put("type", "text_delta").put("text", "Workspace agent"))
                val last = delta(JSONObject().put("type", "text_delta").put("text", " finished"))
                return delayedStream(start + first, last + finish("end_turn"), finishMessages)
            }
            val args = block.getJSONObject("input").toString()
            val start = frame(event("content_block_start").put("content_block", block.put("input", JSONObject())))
            val parts = listOf(args.take(args.length / 2), args.drop(args.length / 2)).joinToString("") {
                delta(JSONObject().put("type", "input_json_delta").put("partial_json", it))
            }
            return ByteArrayInputStream((start + parts + finish("tool_use")).toByteArray())
        }

        private fun completionResponse(): InputStream {
            val input = JSONObject(body.toString(Charsets.UTF_8.name()))
            check(input.getBoolean("stream") && contentType == "text/event-stream")
            val messages = input.getJSONArray("messages")
            fun choice(value: JSONObject) = frame(JSONObject().put("choices", JSONArray().put(value)))
            fun delta(value: JSONObject) = choice(JSONObject().put("delta", value))
            fun finish(reason: String) = choice(JSONObject().put("finish_reason", reason)) + "data: [DONE]\r\n\r\n"
            val last = messages.getJSONObject(messages.length() - 1)
            check(messages.getJSONObject(0).getString("content") == "Fixture system")
            if (last.optString("content").startsWith("Condense the preceding conversation")) {
                check(messages.length() == 4 && messages.getJSONObject(1).getString("content").startsWith("Old request"))
                return ByteArrayInputStream((delta(JSONObject().put("content", "private test checkpoint")) + finish("stop")).toByteArray())
            }
            if (last.optString("role") != "tool" && messages.objects().any {
                it.optString("content").startsWith("Delete nested/delete-fixture.txt")
            }) {
                val tools = input.getJSONArray("tools")
                check((0 until tools.length()).any {
                    tools.getJSONObject(it).getJSONObject("function").getString("name") == "delete_workspace_file"
                })
                fun part(arguments: String, first: Boolean): String {
                    val function = JSONObject().put("arguments", arguments)
                    val call = JSONObject().put("index", 0).put("function", function)
                    if (first) {
                        call.put("id", "delete-fixture").put("type", "function")
                        function.put("name", "delete_workspace_file")
                    }
                    return delta(JSONObject().put("tool_calls", JSONArray().put(call)))
                }
                val stream = delta(JSONObject().put("reasoning_content", "Deleting requested file")) +
                    part("{\"name\":", true) + part("\"nested/delete-fixture.txt\"}", false) + finish("tool_calls")
                return ByteArrayInputStream(stream.toByteArray())
            }
            check(last.getString("content") == "Deleted nested/delete-fixture.txt.")
            val assistant = messages.getJSONObject(messages.length() - 2)
            check(assistant.getString("reasoning_content") == "Deleting requested file")
            check(assistant.getJSONArray("tool_calls").getJSONObject(0).getString("id") == last.getString("tool_call_id"))
            if (!workspaceOnly && messages.getJSONObject(1).getString("content").startsWith("Old request")) {
                return ByteArrayInputStream(frame(JSONObject(
                    """{"error":{"code":"context_window_exceeded","message":"Context window exceeded"}}"""
                )).toByteArray())
            }
            if (!workspaceOnly) {
                check(messages.length() == 4 && messages.getJSONObject(1).getString("content").contains("private test checkpoint"))
            }
            return delayedStream(
                delta(JSONObject().put("content", "Completion first")),
                delta(JSONObject().put("content", "Completion last")) + finish("stop"),
                finishCompletion,
            )
        }

        private fun frame(payload: JSONObject) = "data: $payload\r\n\r\n"

        private fun delayedStream(first: String, last: String, finish: CountDownLatch): InputStream =
            SequenceInputStream(ByteArrayInputStream(first.toByteArray()), object : ByteArrayInputStream(last.toByteArray()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    check(finish.await(10, TimeUnit.SECONDS)) { "The client never received the first delta." }
                    return super.read(buffer, offset, length)
                }
            })
    }
}
