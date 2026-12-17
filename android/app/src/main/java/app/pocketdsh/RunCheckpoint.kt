package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64

/** The local event stream is the recovery log. Never persist HTTP headers or API keys. */
internal object RunCheckpoint {
    private val id = Regex("[A-Za-z0-9_-]{1,128}")

    fun file(directory: File, session: String, reply: String, openAI: Boolean, runId: String = ""): File {
        require(id.matches(session) && id.matches(reply) && (runId.isEmpty() || id.matches(runId)))
        val attempt = if (runId.isEmpty()) "" else "$runId."
        val name = "$session.$reply.$attempt" + if (openAI) "chat" else "messages"
        require(name.length <= 255)
        return File(directory, name)
    }

    fun list(directory: File): JSONArray {
        val result = JSONArray()
        for (file in directory.listFiles().orEmpty()) {
            val parts = file.name.split('.')
            if (!file.isFile || parts.size !in 3..4 || !parts.dropLast(1).all(id::matches) ||
                parts.last() !in setOf("chat", "messages")) continue
            result.put(JSONObject().put("session", parts[0]).put("reply", parts[1])
                .put("runId", parts[2].takeIf { parts.size == 4 })
                .put("openAI", parts.last() == "chat").put("at", file.lastModified()))
        }
        return result
    }

    fun read(file: File, offset: Long): JSONObject = RandomAccessFile(file, "r").use { input ->
        require(offset in 0..input.length())
        input.seek(offset)
        val chunk = ByteArray(minOf(65536L, input.length() - offset).toInt())
        input.readFully(chunk)
        JSONObject().put("chunk", Base64.getEncoder().encodeToString(chunk)).put("done", input.filePointer == input.length())
    }

    fun sync(file: File) {
        RandomAccessFile(file, "rw").use { it.fd.sync() }
    }
}
