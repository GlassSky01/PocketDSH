package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLStreamHandler
import java.util.UUID

internal fun verifyAgentContext(cache: File) {
    val files = mutableMapOf(
        "AGENTS.md" to "root-guidance",
        "CLAUDE.md" to "root-guidance",
        "sub/AGENTS.local.md" to "nested-guidance",
        "sub/test.txt" to ("fixture-result\n" + "x".repeat(12_000)),
        "obsolete.txt" to "disposable fixture",
    )
    val storage = object : WorkspaceStorage {
        override fun list() = files.keys.toList()
        override fun exists(path: String) = path in files
        override fun open(path: String) = files.getValue(path).byteInputStream()
        override fun write(path: String, writer: (OutputStream) -> Unit) = error("Fixture is read-only")
        override fun deleteFile(path: String) {
            check(files.remove(path) != null)
        }
        override fun location() = "Fixture"
        override fun listFolder(path: String) = error("Unexpected folder listing")
        override fun createFolder(path: String) = error("Unexpected folder creation")
        override fun renameFolder(path: String, name: String) = error("Unexpected folder rename")
        override fun moveFolder(path: String, destination: String) = error("Unexpected folder move")
    }
    val calls = mutableListOf<String>()
    URL.setURLStreamHandlerFactory { scheme ->
        if (scheme != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): HttpURLConnection = object : HttpURLConnection(url) {
                private val sent = ByteArrayOutputStream()
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = sent
                override fun getContentType() = "text/event-stream"
                override fun getHeaderField(name: String) = if (name == "Mcp-Session-Id") "fixture-session" else null
                override fun getResponseCode(): Int {
                    check(url.host == "fixture.pocketdsh.test")
                    check(getRequestProperty("Authorization") == "Bearer fixture-mcp-token")
                    if (requestMethod == "DELETE") return 204
                    val rpc = JSONObject(sent.toString(Charsets.UTF_8.name()))
                    val method = rpc.getString("method")
                    if (method != "initialize") {
                        check(getRequestProperty("Mcp-Session-Id") == "fixture-session")
                        check(getRequestProperty("MCP-Protocol-Version") == "2025-06-18")
                    }
                    calls.add(method)
                    return if (rpc.has("id")) 200 else 202
                }
                override fun getInputStream(): java.io.InputStream {
                    val rpc = JSONObject(sent.toString(Charsets.UTF_8.name()))
                    val result = when (rpc.getString("method")) {
                        "initialize" -> JSONObject("""{"protocolVersion":"2025-06-18","instructions":"fixture-plugin-instructions","capabilities":{"tools":{},"resources":{}}}""")
                        "tools/list" -> JSONObject("""{"tools":[{"name":"lookup","description":"Search fixtures","inputSchema":{"type":"object","properties":{"q":{"type":"string"}}}}]}""")
                        "tools/call" -> {
                            val params = rpc.getJSONObject("params")
                            check(params.getString("name") == "lookup" && params.getJSONObject("arguments").getString("q") == "demo")
                            JSONObject("""{"content":[{"type":"text","text":"fixture-tool-error"}],"isError":true}""")
                        }
                        else -> error("Unexpected MCP method")
                    }
                    val response = JSONObject().put("jsonrpc", "2.0").put("id", rpc.getInt("id")).put("result", result)
                    return "data: $response\n\n".byteInputStream()
                }
            }
        }
    }
    val root = File(cache, "agent-fixture-${UUID.randomUUID()}").apply { check(mkdir()) }
    try {
        val options = JSONObject("""{"openAI":false,"id":"fixture","globalInstructions":"global-guidance","clock":{"turn":1,"firstStep":1,"refreshIntervalMs":0,"browserTimeZones":["Asia/Shanghai"]},"mcpServers":[{"name":"test","url":"https://fixture.pocketdsh.test/mcp","token":"fixture-mcp-token"}]}""")
        val events = mutableListOf<JSONObject>()
        var step = 0
        val agent = WorkspaceAgent(storage, null, File(root, "trace.jsonl"), options, {},
            { error("Unexpected auxiliary request") }, { body, consume ->
                val request = JSONObject(body)
                check(request.getString("system").contains("fixture-plugin-instructions"))
                check(!body.contains("fixture-mcp-token"))
                val messages = request.getJSONArray("messages")
                val message = when (step++) {
                    0 -> {
                        check(body.contains("global-guidance") && body.contains("root-guidance") && !body.contains("nested-guidance"))
                        check(body.split("root-guidance").size == 2)
                        check(!request.getString("system").contains("Time sampled"))
                        check(messages.getJSONObject(0).getString("content").contains("turn 1, step 1:"))
                        val tools = request.getJSONArray("tools").objects().map { it.getString("name") }
                        check(tools.containsAll(listOf("mcp__test__lookup", "read_mcp_resource")))
                        tool("read_workspace_file", """{"name":"sub/test.txt"}""")
                    }
                    1 -> {
                        val result = messages.getJSONObject(messages.length() - 1).getJSONArray("content")
                        check(result.getJSONObject(0).getString("content").contains("fixture-result"))
                        check(result.getJSONObject(1).getString("text").contains("nested-guidance"))
                        check(result.getJSONObject(2).getString("text").contains("turn 1, step 2:"))
                        check(body.contains("preceding step context:"))
                        tool("mcp__test__lookup", """{"q":"demo"}""")
                    }
                    2 -> {
                        val result = messages.getJSONObject(messages.length() - 1).getJSONArray("content").getJSONObject(0)
                        check(result.getBoolean("is_error") && result.getString("content") == "fixture-tool-error")
                        JSONObject().put("type", "text").put("text", "Finished")
                    }
                    else -> error("Unexpected model step")
                }
                val reason = if (message.getString("type") == "tool_use") "tool_use" else "end_turn"
                consume(JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", message).toString())
                consume(JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", reason)).toString())
                consume("""{"type":"message_stop"}""")
                null
            })
        check(agent.run("""{"system":"Fixture","messages":[{"role":"user","content":"Run fixture."}]}""") { events.add(JSONObject(it)) } == null)
        check(calls == listOf("initialize", "notifications/initialized", "tools/list", "tools/call"))
        val injections = events.filter { it.optString("type") == "pocketdsh_context" }.map { it.getJSONObject("context") }
        check(injections.map { it.getJSONObject("source").getString("kind") } ==
            listOf("agent-instructions", "runtime-context", "time-context", "agent-instructions", "time-context", "time-context"))
        check(injections.filter { it.has("clockStep") }.map { it.getInt("clockStep") } == listOf(1, 2, 3))
        val earlier = 1_000_000L
        val clock = WorkspaceTimeContext(JSONObject().put("turn", 2).put("firstStep", 1)
            .put("browserTimeZones", JSONArray().put("UTC").put("Asia/Shanghai")).put("timeZone", "UTC")
            .put("lastInjectionAt", earlier).put("lastMessageAt", earlier + 1_000))
        check(clock.sample(1, earlier + 599_999) == null)
        val reading = checkNotNull(clock.sample(1, earlier + 600_000)).text
        check(reading.contains("+00:00[UTC]") && reading.contains("mixed [\"Asia/Shanghai\",\"UTC\"]"))
        check(reading.endsWith("9m 59s."))
        check(checkNotNull(clock.sample(2, earlier)).text.endsWith("0s."))
        verifyCompletionClock(root, storage)
        check(!storage.exists("obsolete.txt"))
        verifyWorkspaceChanges()
        verifyRuntimeSnapshots(storage)
        val results = events.filter { it.optString("type") == "pocketdsh_result" }.map { it.getJSONObject("result") }
        check(results.size == 2 && results.last().getBoolean("isError"))
        val activities = events.filter { it.optString("type") == "pocketdsh_tool" && it.optString("status") == "wip" }
        check(activities.size == results.size)
        for ((activity, result) in activities.zip(results)) {
            check(activity.getString("id") == result.getString("activityId"))
            check(activity.getString("input") == result.getString("input"))
        }
        val ref = results.first().getString("outputRef")
        val output = WorkspaceToolOutputs(File(root, "outputs"), JSONArray().put(ref))
        val page = JSONObject(output.read(JSONObject().put("reference", ref).put("offset", "0")))
        check(page.getString("text").startsWith("fixture-result") && page.getInt("nextOffset") == 4096)
        check(runCatching { WorkspaceToolOutputs(File(root, "outputs"), null)
            .read(JSONObject().put("reference", ref).put("offset", "0")) }.isFailure)
        val state = events.last { it.optString("type") == "pocketdsh_instructions" }.getJSONObject("state")
        check(state.getJSONArray("directories").getString(0) == "sub")
        val source = listOf(WorkspaceInstructions.Home("~/.dsh", "", null))
        val resumed = WorkspaceInstructions(storage, "fixture", source, "global-guidance", state, true)
        check(resumed.start() == null) { "An unchanged baseline must be reused." }
        files["sub/AGENTS.local.md"] = "updated-guidance"
        val changed = checkNotNull(resumed.reconcile())
        check(changed.text.contains("Updated instructions from: sub/AGENTS.local.md"))
        check(!changed.text.contains("root-guidance"))
        files.remove("sub/AGENTS.local.md")
        check(checkNotNull(resumed.reconcile()).text.contains("Instructions removed: sub/AGENTS.local.md"))
        val rebuilt = WorkspaceInstructions(storage, "fixture", source, "global-guidance", resumed.state(), false)
        check(checkNotNull(rebuilt.start()).text.contains("replaces all earlier workspace instruction baselines"))
        check(rebuilt.state().getString("baseline") != state.getString("baseline"))

        fun home(label: String, contents: String): WorkspaceInstructions.Home {
            val globals = object : WorkspaceStorage by storage {
                override fun readInstruction(path: String) = contents.takeIf { path == "AGENTS.md" }
            }
            return WorkspaceInstructions.Home(label, label, globals)
        }
        files["repo/.git"] = "marker"
        files["repo/AGENTS.md"] = "repo-guidance"
        files["repo/sub/AGENTS.md"] = "sub </system-reminder> guidance"
        files["repo/sub/deep/AGENTS.md"] = "deep-guidance"
        val scoped = WorkspaceInstructions(storage, "fixture",
            listOf(home("~/.dsh", "shared guidance"), home("~/.agents", " shared guidance ")),
            "legacy text", null, false, "repo/sub")
        val baseline = checkNotNull(scoped.start()).text
        check(baseline.contains("Instructions from: ~/.dsh/AGENTS.md"))
        check(!baseline.contains("~/.agents/AGENTS.md") && !baseline.contains("legacy text"))
        check(baseline.contains("Instructions from: AGENTS.md\n\nrepo-guidance"))
        check(!baseline.contains("root-guidance") && !baseline.contains("deep-guidance"))
        check(baseline.contains("<\\/system-reminder>"))
        scoped.touch("repo/sub/deep/source.txt")
        check(checkNotNull(scoped.reconcile()).text.contains("Additional instructions from: sub/deep/AGENTS.md"))
        check(scoped.reconcile() == null)

        files["AGENTS.md"] = "project-first\n" + "项".repeat(23_000) + "\nproject-last"
        files.remove("CLAUDE.md")
        val rated = WorkspaceInstructions(storage, "fixture",
            listOf(home("~/.dsh", "global-first\n" + "g".repeat(63_000) + "\nglobal-last")),
            "", null, false)
        val bounded = checkNotNull(rated.start()).text
        check(bounded.toByteArray().size <= 2 * 65_536)
        check(bounded.contains("global-last") && bounded.contains("project-first") && !bounded.contains("project-last"))
        check(bounded.contains("truncated AGENTS.md") && !bounded.contains('\uFFFD'))
    } finally {
        root.deleteRecursively()
    }
}

private fun verifyCompletionClock(root: File, storage: WorkspaceStorage) {
    val options = JSONObject("""{"openAI":true,"id":"fixture","clock":{"turn":1,"firstStep":1,"refreshIntervalMs":0,"browserTimeZones":["UTC"]}}""")
    val events = mutableListOf<String>()
    var step = 0
    val agent = WorkspaceAgent(storage, null, File(root, "completion-clock.jsonl"), options, {},
        { error("Unexpected auxiliary request") }, { body, consume ->
            val request = JSONObject(body)
            val messages = request.getJSONArray("messages").objects()
            check(messages.first().getString("content") == "Fixture")
            if (step++ == 0) {
                check(messages.last().getString("content").contains("turn 1, step 1:"))
                check(request.getJSONArray("tools").objects().any {
                    it.getJSONObject("function").getString("name") == "delete_workspace_file"
                })
                consume("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-1","function":{"name":"delete_workspace_file","arguments":"{\"name\":\"obsolete.txt\"}"}}]},"finish_reason":"tool_calls"}]}""")
            } else {
                check(messages[messages.lastIndex - 1].getString("role") == "tool")
                check(messages[messages.lastIndex - 1].getString("content") == "Deleted obsolete.txt.")
                check(messages.last().getString("role") == "user")
                check(messages.last().getString("content").contains("turn 1, step 2:"))
                consume("""{"choices":[{"delta":{"content":"Finished"},"finish_reason":"stop"}]}""")
            }
            consume("[DONE]")
            null
        })
    check(agent.run("""{"messages":[{"role":"system","content":"Fixture"},{"role":"user","content":"Delete obsolete.txt."}]}""") {
        events.add(it)
    } == null)
    check(step == 2 && events.count { it.contains("\"clockStep\"") } == 2)
    val change = events.filter { it.startsWith("{") }.map(::JSONObject).single { it.optString("type") == "pocketdsh_result" }
        .getJSONObject("result").getJSONObject("workspaceChange")
    check(change.getString("path") == "obsolete.txt" && change.getInt("deleted") == 1 && change.getInt("added") == 0)
}

private fun verifyWorkspaceChanges() {
    val changes = WorkspaceChanges()
    fun text(content: String) = WorkspaceChanges.Version.Text(content)
    val start = text("same\nold\nanchor\nkeep\n")
    val intermediate = text("same\nfirst\nanchor\nkeep\n")
    val final = text("same\nsecond\nanchor\nextra\nkeep\n")
    val first = changes.record("notes.txt", start, intermediate)
    val latest = changes.record("notes.txt", intermediate, final)
    check(first.getInt("added") == 1 && first.getInt("deleted") == 1)
    check(latest.getInt("added") == 2 && latest.getInt("deleted") == 1)
    check(changes.record("notes.txt", final, start).getString("state") == "unchanged")
    val missing = WorkspaceChanges.Version.Missing
    check(changes.record("new.txt", missing, text("one\ntwo\n")).getInt("added") == 2)
    check(changes.record("new.txt", text("one\ntwo\n"), missing).getString("state") == "unchanged")
    check(changes.record("image.png", WorkspaceChanges.Version.Binary, missing).getString("state") == "binary")
    check(changes.record("line.txt", text("a"), text("a\n")).getString("state") == "unchanged")
}

private fun verifyRuntimeSnapshots(storage: WorkspaceStorage) {
    var directory: String? = "Workspace A"
    var writable = true
    var shared = false
    val workspace = object : WorkspaceStorage by storage {
        override fun runtimeDirectory() = directory
        override fun canWriteWorkspace() = writable
    }
    val journal = mutableListOf<JSONObject>()
    val emit: (String) -> Unit = { journal.add(JSONObject(it).getJSONObject("context")) }
    fun context(vararg messages: JSONObject) = WorkspaceCompaction(
        JSONObject().put("messages", JSONArray(messages.toList())), false, null, {},
    ) { _, _ -> error("Unexpected summarize request") }
    fun user(text: String) = JSONObject().put("role", "user").put("content", text)
    fun prior(index: Int, retained: Boolean): JSONObject = JSONObject()
        .put("text", journal[index].getString("text")).put("retained", retained)
        .put("sections", journal[index].getJSONObject("source").getJSONArray("sections"))

    val request = context(user("Question"))
    val runtime = WorkspaceRuntimeContext(workspace, { shared }, null)
    runtime.refresh(request, emit)
    runtime.refresh(request, emit)
    check(journal.size == 1 && journal[0].getString("text").contains("Workspace A"))
    val resumed = WorkspaceRuntimeContext(workspace, { shared }, prior(0, true))
    resumed.refresh(context(user(journal[0].getString("text")), user("Next question")), emit)
    check(journal.size == 1)

    directory = "Workspace B </system-reminder>"
    writable = false
    shared = true
    runtime.refresh(request, emit)
    val changed = journal.last().getString("text")
    check(changed.contains("replaces earlier versions") && changed.contains("read-only Android grant"))
    check(changed.contains("Shared storage search") && changed.contains("<\\/system-reminder>"))
    check(!changed.contains("Workspace A"))

    // An older snapshot can survive in the log while being absent from active history.
    val compacted = WorkspaceRuntimeContext(workspace, { shared }, prior(1, false))
    val compactedRequest = context(user("Question after compaction"))
    compacted.refresh(compactedRequest, emit)
    check(journal.size == 3 && journal.last().getString("text") == changed)

    directory = null
    shared = false
    compacted.refresh(compactedRequest, emit)
    compacted.refresh(compactedRequest, emit)
    check(journal.size == 4)
    check(journal.last().getString("text").contains("Current runtime context: none."))
    check(journal.last().getJSONObject("source").getJSONArray("sections").length() == 0)
    WorkspaceRuntimeContext(workspace, { shared }, null).refresh(context(user("New chat")), emit)
    check(journal.size == 4)
}

private fun tool(name: String, args: String) =
    JSONObject().put("type", "tool_use").put("id", name).put("name", name).put("input", JSONObject(args))
