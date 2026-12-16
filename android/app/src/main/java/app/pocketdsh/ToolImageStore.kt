package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID

/** Immutable snapshots of the exact bytes sent by read_image. Never reopen a historical path. */
internal class ToolImageStore(private val directory: File) {
    companion object {
        private val valid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(png|jpg)")
        const val INLINE_LIMIT = 6_000_000
        private const val MISSING = "\n[Earlier image unavailable. Use read_image again if needed.]"
    }

    fun save(image: ToolImage): String? = runCatching {
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val name = UUID.randomUUID().toString() + if (image.media == "image/png") ".png" else ".jpg"
        val file = File(directory, name)
        try {
            file.writeBytes(Base64.getDecoder().decode(image.data))
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        var size = file.length()
        directory.listFiles()?.filter { it != file && valid.matches(it.name) && it.isFile }
            ?.sortedByDescending { it.lastModified() }?.forEach {
                size += it.length()
                if (size > 128L * 1024 * 1024) it.delete()
            }
        name
    }.getOrNull()

    fun restore(request: JSONObject, openAI: Boolean, refs: JSONArray?) {
        if (refs == null || refs.length() == 0) return
        val byId = refs.objects().associate { it.optString("id") to it.optString("ref") }
        var remaining = INLINE_LIMIT
        var slots = 20
        fun load(id: String, result: JSONObject): ToolImage? {
            val ref = byId[id] ?: return null
            val text = result.opt("content") as? String ?: return null
            val image = runCatching {
                require(valid.matches(ref) && slots > 0)
                val file = File(directory, ref)
                require(file.length() in 1..(remaining / 4 * 3).toLong())
                val data = Base64.getEncoder().encodeToString(file.readBytes())
                require(data.length <= remaining)
                remaining -= data.length
                slots--
                file.setLastModified(System.currentTimeMillis())
                ToolImage(text, if (ref.endsWith(".png")) "image/png" else "image/jpeg", data)
            }.getOrNull()
            if (image == null) result.put("content", text + MISSING)
            return image
        }
        val messages = request.getJSONArray("messages").objects()
        if (!openAI) {
            for (message in messages.asReversed()) {
                if (message.optString("role") != "user") continue
                for (part in message.optJSONArray("content")?.objects()?.asReversed().orEmpty()) {
                    if (part.optString("type") != "tool_result" || part.optBoolean("is_error")) continue
                    load(part.optString("tool_use_id"), part)?.let { part.put("content", it.messagesContent()) }
                }
            }
            return
        }
        // Chat Completions requires all tool replies before the next user image message.
        val additions = mutableMapOf<Int, JSONArray>()
        var end = messages.lastIndex
        while (end >= 0) {
            if (messages[end].optString("role") != "tool") { end--; continue }
            val last = end
            val batch = mutableListOf<Pair<String, ToolImage>>()
            while (end >= 0 && messages[end].optString("role") == "tool") {
                val result = messages[end--]
                val id = result.optString("tool_call_id")
                load(id, result)?.let { batch.add(id to it) }
            }
            if (batch.isNotEmpty()) {
                val parts = JSONArray()
                for ((id, image) in batch.asReversed()) {
                    parts.put(JSONObject().put("type", "text").put("text", "Image for tool call $id:"))
                    parts.put(image.chatContent())
                }
                additions[last] = parts
            }
        }
        if (additions.isNotEmpty()) {
            val restored = JSONArray()
            messages.forEachIndexed { i, message ->
                restored.put(message)
                additions[i]?.let { restored.put(JSONObject().put("role", "user").put("content", it)) }
            }
            request.put("messages", restored)
        }
    }
}
