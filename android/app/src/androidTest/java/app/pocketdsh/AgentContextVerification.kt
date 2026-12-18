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

private fun verifyUserQuestions() {
    val questions = UserQuestions()
    val args = JSONObject("""{"questions":[
        {"id":"a","question":"Pick","options":[{"label":"A"},{"label":"B"}]},
        {"id":"b","question":"Why?"},
        {"id":"c","question":"Multiple","multi_select":true,"options":[{"label":"A"},{"label":"B"}]},
        {"id":"d","question":"Skip?"}
    ]}""")
    check(runCatching { questions.ask(JSONObject("""{"questions":[]}""")) }.isFailure)
    val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    fun token(): String {
        repeat(200) {
            questions.snapshot()?.let { return it.getString("token") }
            Thread.sleep(5)
        }
        error("Question did not appear")
    }
    try {
        val waiting = worker.submit<String> { questions.ask(args) }
        val id = token()
        val answers = JSONArray("""[{"id":"a","selected":["A"]},{"id":"b","selected":[],"custom":" text "},
            {"id":"c","selected":["A","B"]},{"id":"d","selected":[]}]""")
        check(runCatching { questions.answer("stale", answers) }.isFailure)
        val invalid = JSONArray(answers.toString())
        invalid.getJSONObject(0).getJSONArray("selected").put("B")
        check(runCatching { questions.answer(id, invalid) }.isFailure)
        questions.answer(id, answers)
        val result = JSONObject(waiting.get(2, java.util.concurrent.TimeUnit.SECONDS)).getJSONArray("answers")
        check(result.getJSONObject(1).getString("custom") == "text")
        check(result.getJSONObject(2).getJSONArray("selected").length() == 2)
        check(!result.getJSONObject(3).has("custom"))
        check(questions.snapshot() == null)
        val next = worker.submit<String> { questions.ask(args) }
        check(token() != id)
        questions.close()
        check(runCatching { next.get(2, java.util.concurrent.TimeUnit.SECONDS) }.exceptionOrNull() is java.util.concurrent.ExecutionException)
    } finally {
        questions.close()
        worker.shutdownNow()
    }
}

internal fun verifyAgentContext(cache: File) {
    for (url in listOf("http://192.168.1.2:8080/v1/models", "http://localhost:11434/v1/chat/completions",
        "https://example.org/v1/messages")) StreamRequests.validateModelEndpoint(java.net.URI(url))
    for (url in listOf("file:///tmp/model", "http://user@localhost", "http://APPASSETS.androidplatform.net./",
        "https://appassets.androidplatform.net/", "http:///missing-host")) {
        check(runCatching { StreamRequests.validateModelEndpoint(java.net.URI(url)) }.isFailure)
    }
    verifyUserQuestions()
    verifyApprovals(cache)
    verifyGoalsAndCheckpoints(cache)
    verifyShell(cache)
    verifySkills(cache)
    verifyDeliverables(cache)
    for (openAI in listOf(true, false)) {
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "old".repeat(300)))
        if (openAI) {
            messages.put(JSONObject("""{"role":"assistant","tool_calls":[{"id":"pair"}]}"""))
            messages.put(JSONObject("""{"role":"tool","tool_call_id":"pair","content":"answer"}"""))
        } else {
            messages.put(JSONObject("""{"role":"assistant","content":[{"type":"tool_use","id":"pair"}]}"""))
            messages.put(JSONObject("""{"role":"user","content":[{"type":"tool_result","tool_use_id":"pair","content":"answer"}]}"""))
        }
        messages.put(JSONObject("""{"role":"assistant","content":"finished"}"""))
        messages.put(JSONObject("""{"role":"user","content":"current"}"""))
        val request = JSONObject().put("messages", messages)
        var inspected = false
        val context = WorkspaceCompaction(request, openAI,
            JSONObject("""{"threshold":1,"window":8192,"summaryLimit":256,"retain":100}"""), {}) { body, _ ->
            val old = JSONObject(body).getJSONArray("messages")
            check(old.length() == 5 && "answer" in old.toString() && "current" !in old.toString())
            inspected = true
            WorkspaceAgent.AgentResponse(400, "", "")
        }
        context.prepare()
        check(inspected && request.getJSONArray("messages").length() == 5)
    }
    val budgets = mutableListOf<Long>()
    val web = WorkspaceWeb({}, { call ->
        budgets.add(call.timeoutMs)
        error("fixture network failure")
    })
    check(runCatching { web.search("test") }.exceptionOrNull()?.message == "fixture network failure")
    check(runCatching { web.fetch("https://example.org/") }.exceptionOrNull()?.message == "fixture network failure")
    check(budgets == listOf(60_000L, 30_000L))
    val disconnected = java.util.concurrent.CountDownLatch(1)
    val slow = object : HttpURLConnection(URL("https://example.invalid/")) {
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() = disconnected.countDown()
    }
    val timedOut = runCatching {
        WebCall("stalled response", 500).execute({}) { request ->
            request.attach(slow)
            val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (disconnected.count > 0 && System.nanoTime() < until) {
                try { disconnected.await(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { /* Model a response that only stops on disconnect. */ }
            }
        }
    }.exceptionOrNull()
    check(timedOut is ToolTimeoutError && timedOut.code == "TOOL_TIMEOUT")
    check(disconnected.await(3, java.util.concurrent.TimeUnit.SECONDS))
    val lookup = WorkspaceWeb({}, {
        WorkspaceAgent.AgentResponse(200, "application/json",
            """{"content":[{"type":"web_search_tool_result","content":[]}]}""")
    })
    check(JSONObject(lookup.search("after timeout")).getJSONArray("sources").length() == 0)
    val timer = ToolDeadline("fixture", "busy")
    var aborted = false
    val expired = runCatching {
        timer.run({}, 50, { aborted = true }) { Thread.sleep(5000) }
    }.exceptionOrNull()
    check(aborted && expired is ToolTimeoutError && expired.message == "tool call timed out after 50ms")
    fun update(vararg items: String) = TodoWrite.execute(JSONObject().put("todos", JSONArray(items.toList().map {
        JSONObject().put("content", it.substringBefore(":")).put("status", it.substringAfter(":"))
    })))
    check(update() == "Updated todo list: 0 pending, 0 in progress, 0 completed.")
    check(update("a:in_progress", "b:in_progress", "c:completed", "d:pending") ==
        "Updated todo list: 1 pending, 2 in progress, 1 completed.")
    check(runCatching { update(" a:pending", "a:completed") }.isFailure)
    check(runCatching { update(" :pending") }.isFailure)
    check(runCatching { update("x:invalid") }.isFailure)
    val files = mutableMapOf(
        "AGENTS.md" to "root-guidance",
        "CLAUDE.md" to "root-guidance",
        "sub/AGENTS.local.md" to "nested-guidance",
        "sub/test.txt" to ("fixture-result\n" + "xxxxxxxxx\n".repeat(1200)),
        "obsolete.txt" to "disposable fixture",
    )
    val storage = object : WorkspaceStorage {
        override fun list() = files.keys.toList()
        override fun exists(path: String) = path in files
        override fun open(path: String) = files.getValue(path).byteInputStream()
        override fun write(path: String, writer: (OutputStream) -> Unit) = error("Fixture is read-only")
        override fun deleteFolder(path: String, recursive: Boolean) = error("Unexpected folder deletion")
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
    var catalogChanged = false
    var mcpExpired = false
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
                    if (requestMethod == "GET") return 405
                    val rpc = JSONObject(sent.toString(Charsets.UTF_8.name()))
                    val method = rpc.getString("method")
                    if (method != "initialize") {
                        check(getRequestProperty("Mcp-Session-Id") == "fixture-session")
                        check(getRequestProperty("MCP-Protocol-Version") == "2025-06-18")
                    }
                    calls.add(method)
                    if (mcpExpired && method == "tools/call") {
                        mcpExpired = false
                        return 404
                    }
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
                    if (catalogChanged && rpc.getString("method") == "tools/list") {
                        result.getJSONArray("tools").getJSONObject(0).put("name", "replacement")
                    }
                    val notify = if (catalogChanged && rpc.getString("method") == "tools/call")
                        "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n" else ""
                    val response = JSONObject().put("jsonrpc", "2.0").put("id", rpc.getInt("id")).put("result", result)
                    return (notify + "data: $response\n\n").byteInputStream()
                }
            }
        }
    }
    val root = File(cache, "agent-fixture-${UUID.randomUUID()}").apply { check(mkdir()) }
    try {
        val source = LocalHomeStorage(File(root, ".dsh").apply { check(mkdir()) })
        WorkspaceFiles.writeText(source, "AGENTS.md", "global-guidance")
        verifyTextTools(root)
        verifyBinaryAgent(root)
        verifyToolLoop(root, source)
        verifyHomeTools(source)
        verifyHomeOnlyAgent(root, source)
        val options = JSONObject("""{"openAI":false,"id":"fixture","clock":{"turn":1,"firstStep":1,"refreshIntervalMs":0,"browserTimeZones":["Asia/Shanghai"]},"mcpServers":[{"name":"test","url":"https://fixture.pocketdsh.test/mcp","token":"fixture-mcp-token"}]}""")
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
                        check(tools.containsAll(listOf("mcp__test__lookup", "read_mcp_resource", "todo_write")))
                        tool("read", """{"file_path":"sub/test.txt"}""")
                    }
                    1 -> {
                        val result = messages.getJSONObject(messages.length() - 1).getJSONArray("content")
                        check(result.getJSONObject(0).getString("content").contains("fixture-result"))
                        check(result.getJSONObject(1).getString("text").contains("nested-guidance"))
                        check(result.getJSONObject(2).getString("text").contains("turn 1, step 2:"))
                        check(body.contains("preceding step context:"))
                        catalogChanged = true
                        tool("mcp__test__lookup", """{"q":"demo"}""")
                    }
                    2 -> {
                        val result = messages.getJSONObject(messages.length() - 1).getJSONArray("content").getJSONObject(0)
                        check(result.getBoolean("is_error") && result.getString("content") == "fixture-tool-error")
                        val names = request.getJSONArray("tools").objects().map { it.getString("name") }
                        check("mcp__test__replacement" in names && "mcp__test__lookup" !in names)
                        catalogChanged = false
                        JSONObject().put("type", "text").put("text", "Finished")
                    }
                    else -> error("Unexpected model step")
                }
                val reason = if (message.getString("type") == "tool_use") "tool_use" else "end_turn"
                consume(JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", message).toString())
                consume(JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", reason)).toString())
                consume("""{"type":"message_stop"}""")
                null
            }, source)
        check(agent.run("""{"system":"Fixture","messages":[{"role":"user","content":"Run fixture."}]}""") { events.add(JSONObject(it)) } == null)
        check(calls == listOf("initialize", "notifications/initialized", "tools/list", "tools/call", "tools/list"))
        val injections = events.filter { it.optString("type") == "pocketdsh_context" }.map { it.getJSONObject("context") }
        check(injections.map { it.getJSONObject("source").getString("kind") } ==
            listOf("agent-instructions", "runtime-context", "time-context", "agent-instructions", "time-context", "mcp", "time-context"))
        check(injections.single { it.getJSONObject("source").getString("kind") == "mcp" }
            .getJSONObject("source").getJSONArray("blocks").objects().map { it.getString("type") } ==
            listOf("tool-removal", "tool-addition"))
        check(injections.filter { it.has("clockStep") }.map { it.getInt("clockStep") } == listOf(1, 2, 3))
        val config = options.getJSONArray("mcpServers")
        val mcpBaseline = calls.size
        WorkspaceMcpTools("reuse").use { it.connect(config) {} }
        WorkspaceMcpTools("reuse").use { connection ->
            connection.connect(config) {}
            check(calls.drop(mcpBaseline).count { it == "initialize" } == 1)
            mcpExpired = true
            check(runCatching { connection.call("mcp__test__lookup", JSONObject().put("q", "demo")) }.isFailure)
            connection.refresh()
            check(calls.drop(mcpBaseline).count { it == "tools/call" } == 1)
            check(calls.drop(mcpBaseline).count { it == "initialize" } == 2)
            catalogChanged = true
            connection.call("mcp__test__lookup", JSONObject().put("q", "demo"))
            connection.refresh()
            check(connection.contains("mcp__test__replacement") && !connection.contains("mcp__test__lookup"))
            check(McpConnections.status().getJSONObject("test").getInt("count") == 1)
            catalogChanged = false
        }
        McpConnections.reset("test")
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
        verifyWorkspaceChanges(File(root, "diff-test"))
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
        check(page.getString("text").contains("1: fixture-result") && page.getInt("nextOffset") == 4096)
        check(runCatching { WorkspaceToolOutputs(File(root, "outputs"), null)
            .read(JSONObject().put("reference", ref).put("offset", "0")) }.isFailure)
        val state = events.last { it.optString("type") == "pocketdsh_instructions" }.getJSONObject("state")
        check(state.getJSONArray("directories").getString(0) == "sub")
        val resumed = WorkspaceInstructions(storage, "fixture", source, state, true)
        check(resumed.start() == null) { "An unchanged baseline must be reused." }
        files["sub/AGENTS.local.md"] = "updated-guidance"
        val changed = checkNotNull(resumed.reconcile())
        check(changed.text.contains("Updated instructions from: sub/AGENTS.local.md"))
        check(!changed.text.contains("root-guidance"))
        files.remove("sub/AGENTS.local.md")
        check(checkNotNull(resumed.reconcile()).text.contains("Instructions removed: sub/AGENTS.local.md"))
        val rebuilt = WorkspaceInstructions(storage, "fixture", source, resumed.state(), false)
        check(checkNotNull(rebuilt.start()).text.contains("replaces all earlier workspace instruction baselines"))
        check(rebuilt.state().getString("baseline") != state.getString("baseline"))

        fun home(contents: String) = object : WorkspaceStorage by storage {
            override fun readInstruction(path: String) = contents.takeIf { path == "AGENTS.md" }
        }
        files["repo/.git"] = "marker"
        files["repo/AGENTS.md"] = "repo-guidance"
        files["repo/sub/AGENTS.md"] = "sub </system-reminder> guidance"
        files["repo/sub/deep/AGENTS.md"] = "deep-guidance"
        val scoped = WorkspaceInstructions(storage, "fixture",
            home("shared guidance"), null, false, "repo/sub")
        val baseline = checkNotNull(scoped.start()).text
        check(baseline.contains("Instructions from: ~/.dsh/AGENTS.md"))
        check(baseline.contains("Instructions from: AGENTS.md\n\nrepo-guidance"))
        check(!baseline.contains("root-guidance") && !baseline.contains("deep-guidance"))
        check(baseline.contains("<\\/system-reminder>"))
        scoped.touch("repo/sub/deep/source.txt")
        check(checkNotNull(scoped.reconcile()).text.contains("Additional instructions from: sub/deep/AGENTS.md"))
        check(scoped.reconcile() == null)

        files["AGENTS.md"] = "project-first\n" + "项".repeat(23_000) + "\nproject-last"
        files.remove("CLAUDE.md")
        val rated = WorkspaceInstructions(storage, "fixture",
            home("global-first\n" + "g".repeat(63_000) + "\nglobal-last"),
            null, false)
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

private fun verifyWorkspaceChanges(dir: File) {
    fun JSONObject.hunks(page: Int = 0) = DiffPages.read(dir, getString("diffRef"), page)
    val changes = WorkspaceChanges(dir)
    fun text(content: String) = WorkspaceChanges.Version.Text(content)
    val start = text("same\nold\nanchor\nkeep\n")
    val intermediate = text("same\nfirst\nanchor\nkeep\n")
    val final = text("same\nsecond\nanchor\nextra\nkeep\n")
    val first = changes.record("notes.txt", start, intermediate)
    val latest = changes.record("notes.txt", intermediate, final)
    check(first.getInt("added") == 1 && first.getInt("deleted") == 1)
    check(latest.getInt("added") == 2 && latest.getInt("deleted") == 1)
    val hunk = latest.hunks().getJSONObject(0)
    check(hunk.getInt("oldStart") == 1 && hunk.getInt("newStart") == 1)
    check(hunk.getInt("oldLines") == 4 && hunk.getInt("newLines") == 5)
    check(hunk.getJSONArray("lines").toString() == """[" same","-old","+second"," anchor","+extra"," keep"]""")
    val original = (1..30).map { "line$it" }
    val modified = original.toMutableList().apply { set(4, "A"); set(24, "B") }
    val separated = changes.record("long", text(original.joinToString("\n")), text(modified.joinToString("\n")))
        .hunks()
    check(separated.length() == 2 && separated.getJSONObject(0).getInt("oldStart") == 2)
    check(separated.getJSONObject(1).getInt("newStart") == 22)
    check(changes.record("huge", text(""), text("x".repeat(70000))).getBoolean("diffClipped"))
    val big = changes.record("many", text(""), text((1..1001).joinToString("\n") { "line$it" }))
    check(!big.has("hunks") && big.getInt("diffPages") == 5)
    check(big.hunks(4).getJSONObject(0).getInt("newStart") == 961)
    check(big.hunks(4).getJSONObject(0).getJSONArray("lines").getString(40) == "+line1001")
    check(big.hunks().getJSONObject(0).getJSONArray("lines").length() == 240)
    check(runCatching { big.hunks(5) }.isFailure && runCatching { big.hunks(-1) }.isFailure)
    check(runCatching { DiffPages.read(dir, "../invalid", 0) }.isFailure)
    check(File(dir, big.getString("diffRef")).delete())
    check(runCatching { big.hunks() }.isFailure)
    val random = kotlin.random.Random(2026)
    repeat(200) {
        fun sample() = List(random.nextInt(32)) { random.nextInt(5).toString() }
        val old = sample()
        val new = sample()
        if (old == new) return@repeat
        val result = WorkspaceChanges(dir).record("random", text(old.joinToString("\n")), text(new.joinToString("\n")))
        val chunks = result.hunks()
        val rebuilt = old.toMutableList()
        var added = 0
        var removed = 0
        for (index in chunks.length() - 1 downTo 0) {
            val chunk = chunks.getJSONObject(index)
            val rows = chunk.getJSONArray("lines")
            val body = List(rows.length()) { rows.getString(it) }
            added += body.count { it.startsWith("+") }
            removed += body.count { it.startsWith("-") }
            val x = chunk.getInt("oldStart") - 1
            val y = chunk.getInt("newStart") - 1
            val segment = rebuilt.subList(x, x + chunk.getInt("oldLines"))
            check(segment == body.filterNot { it.startsWith("+") }.map { it.drop(1) })
            val replacement = body.filterNot { it.startsWith("-") }.map { it.drop(1) }
            check(replacement == new.subList(y, y + chunk.getInt("newLines")))
            segment.clear()
            rebuilt.addAll(x, replacement)
        }
        check(rebuilt == new && added == result.getInt("added") && removed == result.getInt("deleted"))
    }
    check(changes.record("notes.txt", final, start).getString("state") == "unchanged")
    val missing = WorkspaceChanges.Version.Missing
    check(changes.record("new.txt", missing, text("one\ntwo\n")).getInt("added") == 2)
    check(changes.record("new.txt", text("one\ntwo\n"), missing).getString("state") == "unchanged")
    val binary = WorkspaceChanges.version(byteArrayOf(0, -1))
    val other = WorkspaceChanges.version(byteArrayOf(0, -2))
    check(changes.record("image.png", binary, missing).getString("state") == "binary")
    check(changes.record("image.png", missing, other).getString("state") == "binary")
    check(changes.record("image.png", other, WorkspaceChanges.version(byteArrayOf(0, -1))).getString("state") == "unchanged")
    check(WorkspaceChanges.version(byteArrayOf(-1)) is WorkspaceChanges.Version.Binary)
    check(WorkspaceChanges.version(ByteArray(FILTER_LIMIT + 1)) is WorkspaceChanges.Version.Binary)
    val large = WorkspaceChanges.version(ByteArray(FILTER_LIMIT + 1) { 65 })
    check(changes.record("large", large, missing).getString("state") == "oversized")
    check(changes.record("large", missing, large).getString("state") == "unchanged")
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
    check(journal.last().getString("text").contains("DSH home directory: unavailable"))
    directory = "/home/.dsh"
    WorkspaceRuntimeContext(null, { false }, null, workspace).refresh(context(user("New chat")), emit)
    check(journal.size == 5 && journal.last().getString("text").contains("/home/.dsh"))
    check(journal.last().getString("text").contains("~/.dsh/skills/"))
}

private fun tool(name: String, args: String) =
    JSONObject().put("type", "tool_use").put("id", name).put("name", name).put("input", JSONObject(args))

private fun verifyHomeTools(home: WorkspaceStorage) {
    fun route(path: String): String {
        val args = JSONObject().put("name", path).put("content", "updated")
        val route = FileRoute.resolve(null, home, "write_workspace_file", args)
        val name = args.getString("name")
        WorkspaceFiles.writeText(route.root, name, "updated")
        return route.display(name)
    }
    for (path in listOf("~/.dsh", "~/.dsh/", "~/.dsh/.", "~/.dsh/../outside", ".", "../outside")) {
        val args = JSONObject().put("path", path)
        check(runCatching { FileRoute.resolve(home, home, "delete_workspace_folder", args) }.isFailure)
    }
    home.createFolder("remove")
    home.createFolder("remove/sub")
    val nested = LocalHomeStorage(File(home.location(), "remove/sub"))
    val parent = JSONObject().put("path", "~/.dsh/remove")
    check(runCatching { FileRoute.resolve(nested, home, "delete_workspace_folder", parent) }.isFailure)
    WorkspaceFiles.writeText(home, "remove/sub/file.txt", "temporary")
    check(runCatching { home.deleteFolder("remove", false) }.isFailure)
    check(runCatching { home.deleteFolder("AGENTS.md", true) }.isFailure)
    check(runCatching { route("~/.dsh/../outside.txt") }.isFailure)
    check(runCatching { route("local.txt") }.isFailure)
    check(home.readInstruction("AGENTS.md") == "global-guidance")
    check(route("~/.dsh/approved.txt") == "~/.dsh/approved.txt")
    check(home.readInstruction("approved.txt") == "updated")
    val move = JSONObject().put("path", "~/.dsh/skills").put("destination", ".")
    check(runCatching { FileRoute.resolve(home, home, "move_workspace_folder", move) }.isFailure)
}

private fun verifyHomeOnlyAgent(root: File, home: WorkspaceStorage) {
    var step = 0
    val options = JSONObject().put("openAI", false).put("fileObservation", JSONObject()
        .put("session", "home-only").put("reply", "home-history"))
    val agent = WorkspaceAgent(null, null, File(root, "home-only.jsonl"), options,
        {}, { error("Unexpected auxiliary request") }, { body, consume ->
            val request = JSONObject(body)
            val messages = request.getJSONArray("messages")
            val message = when (step++) {
                0 -> {
                    val first = messages.getJSONObject(0).getString("content")
                    check(first.contains(JSONObject.quote(home.location()).replace("\\/", "/")) && first.contains("global-guidance")) { first }
                    val names = request.getJSONArray("tools").objects().map { it.getString("name") }
                    check("delete_workspace_folder" in names && "read" in names && "get_workspace_location" !in names)
                    tool("read", """{"file_path":"~/.dsh/approved.txt"}""")
                }
                1 -> {
                    check(messages.toString().contains("updated"))
                    tool("delete_workspace_file", """{"name":"~/.dsh/approved.txt"}""")
                }
                2 -> {
                    check(!home.exists("approved.txt"))
                    tool("delete_workspace_folder", """{"path":"~/.dsh/remove/","recursive":true}""")
                }
                3 -> {
                    check(!home.exists("remove") && home.exists("AGENTS.md"))
                    val patch = "*** Begin Patch\n*** Add File: ~/.dsh/a.txt\n+A\n*** Add File: ~/.dsh/b.txt\n+B\n*** End Patch"
                    tool("apply_patch", JSONObject().put("input", patch).toString())
                }
                4 -> {
                    check(home.exists("a.txt") && home.exists("b.txt"))
                    JSONObject().put("type", "text").put("text", "Finished")
                }
                else -> error("Unexpected model step")
            }
            val reason = if (message.getString("type") == "tool_use") "tool_use" else "end_turn"
            consume(JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", message).toString())
            consume(JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", reason)).toString())
            consume("""{"type":"message_stop"}""")
            null
        }, home)
    val events = mutableListOf<String>()
    check(agent.run("""{"system":"Fixture","messages":[{"role":"user","content":"Read global file."}]}""") { events.add(it) } == null)
    check(step == 5)
    val changes = events.filter { it.startsWith("{") }.map(::JSONObject)
        .mapNotNull { it.optJSONObject("result")?.optJSONArray("workspaceChanges") }.single()
    check(changes.objects().map { it.getString("path") } == listOf("~/.dsh/a.txt", "~/.dsh/b.txt"))
    val history = WorkspaceHistory(File(root, "transactions"))
    val owner = checkNotNull(options.historyOwner())
    check(history.trash(null, home).map { it.path }.toSet() == setOf("~/.dsh/remove/", "~/.dsh/approved.txt"))
    val review = history.review(owner)
    check(review.items.all { it.path.startsWith("~/.dsh/") })
    history.undo(null, home, owner, review.revision)
    check(!home.exists("a.txt") && !home.exists("b.txt") && home.exists("remove"))
    check(WorkspaceFiles.readText(home, "approved.txt") == "updated")
}

private fun verifyToolLoop(root: File, storage: WorkspaceStorage) {
    val gate = java.util.concurrent.CountDownLatch(2)
    val order = mutableListOf<String>()
    val calls = listOf("first", "second", "write", "third")
    runToolBatches(calls, { it != "write" }, { it }, { name ->
        when (name) {
            "first", "second" -> {
                gate.countDown()
                check(gate.await(3, java.util.concurrent.TimeUnit.SECONDS))
            }
            "write" -> check(order == calls.take(2))
            "third" -> check(order == calls.take(3))
        }
        name
    }, {}) { _, _, result -> order.add(result) }
    check(order == calls)

    val reminder = ToolRepeats()
    for (n in 1..10) {
        val input = if (n % 2 == 0) """{"a":1,"b":2}""" else """{"b":2,"a":1}"""
        check((reminder.observe("read", JSONObject(input)) != null) == (n in setOf(3, 5, 8)))
    }
    check(reminder.observe("read", JSONObject().put("a", 2)) == null)
    val checks = java.util.concurrent.atomic.AtomicInteger()
    val cancelled = runCatching {
        runToolBatches(calls, { it != "write" }, { it }, {
            Thread.sleep(2500)
        }, { check(checks.incrementAndGet() < 5) { "cancelled" } }) { _, _, _ -> error("Published after cancel") }
    }
    check(cancelled.exceptionOrNull()?.message == "cancelled")

    var step = 0
    val events = mutableListOf<JSONObject>()
    val agent = WorkspaceAgent(storage, null, File(root, "long.jsonl"), JSONObject().put("openAI", false),
        {}, { error("Unexpected request") }, { body, consume ->
            step++
            check(step <= 14)
            if (step == 14) {
                check("consecutive_calls: 5" in body && "consecutive_calls: 8" in body)
            }
            val blocks = when (step) {
                1 -> listOf(tool("read", """{"file_path":"AGENTS.md"}"""), tool("glob", """{"pattern":"*.md"}"""))
                14 -> listOf(JSONObject().put("type", "text").put("text", "Finished"))
                else -> listOf(tool("read", """{"file_path":"AGENTS.md"}""").put("id", "read-$step"))
            }
            blocks.forEachIndexed { index, block ->
                consume(JSONObject().put("type", "content_block_start").put("index", index).put("content_block", block).toString())
            }
            consume(JSONObject().put("type", "message_delta").put("delta", JSONObject()
                .put("stop_reason", if (step == 14) "end_turn" else "tool_use")).toString())
            consume("""{"type":"message_stop"}""")
            null
        })
    check(agent.run("""{"system":"Fixture","messages":[{"role":"user","content":"Run."}]}""") {
        events.add(JSONObject(it))
    } == null)
    check(step == 14)
    val states = events.filter { it.optString("type") == "pocketdsh_tool" }.take(4)
    check(states.map { it.getString("status") } == listOf("wip", "wip", "done", "done"))
    check(states.map { it.getString("name") } == listOf("read", "glob", "read", "glob"))
}
