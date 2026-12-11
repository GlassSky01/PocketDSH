package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Oversized output can be read only through references present in the active branch. */
internal class WorkspaceToolOutputs(private val directory: File, refs: JSONArray?) {
    private val allowed = mutableSetOf<String>()
    val available get() = allowed.isNotEmpty()

    init {
        for (index in 0 until (refs?.length() ?: 0)) {
            val id = refs?.optString(index).orEmpty()
            if (pattern.matches(id)) allowed.add(id)
        }
    }

    data class Preview(val text: String, val ref: String? = null) {
        fun inline(original: String): String {
            if (ref == null) return text
            val head = utf8Prefix(original, 32_000)
            return if (head.length == original.length) original else head + notice(ref)
        }
    }

    fun keep(text: String, budget: Int): Preview {
        if (text.toByteArray().size <= budget) {
            return Preview(text)
        }
        val id = UUID.randomUUID().toString()
        val file = File(directory, id)
        return try {
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
            file.writeText(text)
            allowed.add(id)
            Preview(utf8Prefix(text, budget) + notice(id), id)
        } catch (_: Exception) {
            file.delete()
            Preview(utf8Prefix(text, budget) + "\n[Output truncated; full output could not be saved.]")
        }
    }

    fun read(args: JSONObject): String {
        val id = args.getString("reference")
        require(id in allowed) { "The output reference is not in this conversation branch." }
        val file = File(directory, id)
        check(file.isFile) { "The full output is unavailable on this device." }
        val text = file.readText()
        val offset = args.getString("offset").toIntOrNull() ?: error("Provide a numeric offset.")
        require(offset in 0..text.length && (offset == text.length || !text[offset].isLowSurrogate())) {
            "Invalid offset. Use 0 or the previous page's nextOffset."
        }
        val page = utf8Prefix(text.substring(offset), 4096)
        return JSONObject().put("text", page).put("nextOffset",
            (offset + page.length).takeIf { it < text.length } ?: JSONObject.NULL).toString()
    }

    fun expire(now: Long = System.currentTimeMillis()) {
        directory.listFiles()?.forEach {
            if (pattern.matches(it.name) && it.name !in allowed && it.lastModified() < now - 7 * 86_400_000L) {
                it.delete()
            }
        }
    }

    companion object {
        private val pattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private fun notice(id: String) = "\n[Full output available via read_tool_output; reference: $id]"
    }
}
