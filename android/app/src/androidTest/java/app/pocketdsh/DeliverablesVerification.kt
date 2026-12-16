package app.pocketdsh

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifyDeliverables(cache: File) {
    val dir = File(cache, "delivery-${UUID.randomUUID()}").apply { check(mkdir()) }
    try {
        val project = LocalHomeStorage(dir)
        val home = LocalHomeStorage(File(dir, "home").apply { check(mkdir()) })
        File(dir, "report.pdf").writeText("report")
        File(dir, "home/notes.md").writeText("notes")
        fun present(vararg paths: String) = Deliverables.present(project, home, JSONObject().put("files",
            JSONArray(paths.map { JSONObject().put("path", it).put("description", "test") })))
        val refs = present("./report.pdf", "~/.dsh/notes.md").objects()
        check(refs.map { it.getString("path") } == listOf("report.pdf", "~/.dsh/notes.md"))
        check(refs[0].getString("binding") != refs[1].getString("binding"))
        check(refs.all { it.getString("description") == "test" })
        check(runCatching { present() }.isFailure)
        check(runCatching { present(*Array(5) { "report.pdf" }) }.isFailure)
        for (bad in listOf("", "../escape", "home", "~/.dsh/../report.pdf", "missing.pdf")) {
            check(runCatching { present("report.pdf", bad) }.isFailure)
        }
        val data = "A".repeat(50_000)
        val image = ToolImage("image summary", "image/png", data)
        check(image.messagesContent().getJSONObject(1).getJSONObject("source").getString("data") == data)
        check(image.chatContent().getJSONObject("image_url").getString("url") == "data:image/png;base64,$data")
        check(WorkspaceCompaction.tokens(image.messagesContent()) in 2048..2200)
        check(WorkspaceCompaction.tokens(image.chatContent()) == 2048)

        val directory = File(dir, "images")
        val images = ToolImageStore(directory)
        val ref = checkNotNull(images.save(image))
        val refsForTurn = JSONArray().put(JSONObject().put("id", "img").put("ref", ref))
        val messages = JSONObject("""{"messages":[{"role":"user","content":[{"type":"tool_result","tool_use_id":"img","content":"summary"}]}]}""")
        val missing = JSONObject(messages.toString())
        ToolImageStore(directory).restore(messages, false, refsForTurn)
        val parts = messages.getJSONArray("messages").getJSONObject(0).getJSONArray("content").getJSONObject(0).getJSONArray("content")
        check(parts.getJSONObject(0).getString("text") == "summary")
        check(parts.getJSONObject(1).getJSONObject("source").getString("data") == data)
        val chat = JSONObject("""{"messages":[{"role":"tool","tool_call_id":"img","content":"summary"},
            {"role":"tool","tool_call_id":"other","content":"text"},{"role":"user","content":"next"}]}""")
        images.restore(chat, true, refsForTurn)
        val replay = chat.getJSONArray("messages").objects()
        check(replay.map { it.getString("role") } == listOf("tool", "tool", "user", "user"))
        check(replay[2].getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url").endsWith(data))
        check(!chat.toString().contains(ref))
        check(File(directory, ref).delete())
        images.restore(missing, false, refsForTurn)
        check("Earlier image unavailable" in missing.toString())
        var step = 0
        val events = mutableListOf<JSONObject>()
        val agent = WorkspaceAgent(project, null, File(dir, "journal"), JSONObject().put("openAI", false),
            {}, { error("Unexpected exchange") }, { body, consume ->
                val tools = JSONObject(body).getJSONArray("tools").objects().map { it.getString("name") }
                check("present" in tools && "read_image" !in tools)
                val first = ++step == 1
                check(step <= 2)
                if (!first) check("Presented report.pdf" in body && refs[0].getString("binding") !in body)
                val block = if (first) """{"type":"tool_use","id":"call","name":"present","input":{"files":[{"path":"report.pdf"}]}}"""
                    else """{"type":"text","text":"Done"}"""
                consume("""{"type":"content_block_start","index":0,"content_block":$block}""")
                val reason = if (first) "tool_use" else "end_turn"
                consume("""{"type":"message_delta","delta":{"stop_reason":"$reason"}}""")
                consume("""{"type":"message_stop"}""")
                null
            })
        check(agent.run("""{"system":"test","messages":[{"role":"user","content":"deliver"}]}""") {
            events.add(JSONObject(it))
        } == null)
        val result = events.single { it.optString("type") == "pocketdsh_result" }.getJSONObject("result")
        check(result.getJSONArray("presented").getJSONObject(0).getString("binding") == refs[0].getString("binding"))
    } finally {
        dir.deleteRecursively()
    }
}

internal fun verifyAndroidImages(cache: File) {
    val dir = File(cache, "images-${UUID.randomUUID()}").apply { check(mkdir()) }
    try {
        val root = LocalHomeStorage(dir)
        val bitmap = Bitmap.createBitmap(3200, 800, Bitmap.Config.ARGB_8888)
        try {
            File(dir, "large.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        val image = ToolImage.read(ToolFile.resolve(root, null, "large.png"))
        check("1568x392" in image.summary && "3200x800" in image.summary && image.data.isNotBlank())
        File(dir, "bad.png").writeText("not an image")
        check(runCatching { ToolImage.read(ToolFile.resolve(root, null, "bad.png")) }.isFailure)
    } finally {
        dir.deleteRecursively()
    }
}
