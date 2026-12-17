package app.pocketdsh

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** The session database stays in IndexedDB. Search uses immutable, explicitly
 * selected projections, never the entire directory or raw request payloads. */
internal class SessionLibrary(private val directory: File) {
    constructor(context: Context) : this(File(context.cacheDir, "session-projections"))

    private fun key(id: String) = UUID.nameUUIDFromBytes(id.toByteArray()).toString()
    private fun file(id: String, revision: String): File {
        require(revision.length == 36 && UUID.fromString(revision).toString() == revision)
        return File(directory, key(id) + "." + revision + ".gz")
    }

    fun store(input: JSONObject): JSONObject {
        val id = input.getString("id")
        val workspace = input.getString("workspace")
        val revision = input.getString("revision")
        val events = input.getJSONArray("events")
        val output = file(id, revision)
        synchronized(lock) {
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
            val tmp = File.createTempFile("stage-", ".tmp", directory)
            try {
                GZIPOutputStream(tmp.outputStream()).bufferedWriter().use { writer ->
                    writer.appendLine(JSONObject().put("id", id).put("workspace", workspace).toString())
                    for (i in 0 until events.length()) {
                        val event = events.getJSONObject(i)
                        check(event.getInt("seq") == i)
                        writer.appendLine(event.toString())
                    }
                }
                check(!output.exists() && tmp.renameTo(output))
                // Existing runs keep their own frozen revision until they finish.
                val prefix = key(id) + "."
                val old = directory.listFiles { _, name -> name.startsWith(prefix) && name.endsWith(".gz") }
                for (entry in old.orEmpty()) {
                    if (entry != output && !leases.containsKey(entry) && System.currentTimeMillis() - entry.lastModified() > 60_000) entry.delete()
                }
            } finally {
                tmp.delete()
            }
        }
        return JSONObject()
    }

    fun lease(members: Collection<JSONObject>): AutoCloseable {
        val files = members.map { file(it.getString("id"), it.getString("revision")) }
        synchronized(lock) {
            for (entry in files) leases[entry] = (leases[entry] ?: 0) + 1
        }
        return AutoCloseable {
            synchronized(lock) {
                for (entry in files) {
                    val count = (leases[entry] ?: 0) - 1
                    if (count > 0) leases[entry] = count else leases.remove(entry)
                }
            }
        }
    }

    fun visit(workspace: String, item: JSONObject, active: () -> Unit, each: (JSONObject) -> Boolean) {
        val id = item.getString("id")
        val source = file(id, item.getString("revision"))
        if (!source.isFile) error("Session unavailable. Refresh the workspace history.")
        GZIPInputStream(source.inputStream()).bufferedReader().use { reader ->
            val header = JSONObject(reader.readLine())
            check(header.getString("workspace") == workspace && header.getString("id") == id) { "Session unavailable." }
            while (true) {
                active()
                val line = reader.readLine() ?: break
                if (!each(JSONObject(line))) break
            }
        }
    }

    fun clear(id: String? = null) = synchronized(lock) {
        val prefix = id?.let { key(it) + "." }
        directory.listFiles()?.forEach { if (prefix == null || it.name.startsWith(prefix)) it.delete() }
        JSONObject()
    }

    companion object {
        private val lock = Any()
        private val leases = mutableMapOf<File, Int>()
    }
}

/** Durable one-way handoff to the owning conversation. Only the UI can start
 * a fresh model request. Ack follows a durable message or checkpoint write. */
internal class PendingTurns(private val directory: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "session-inbox"))

    private fun file(id: String): File {
        require(id.length == 36 && UUID.fromString(id).toString() == id)
        return File(directory, "$id.json")
    }

    private fun records() = directory.listFiles().orEmpty().filter { it.extension == "json" }
        .sortedBy { it.lastModified() }.mapNotNull { entry ->
            runCatching { JSONObject(entry.readText()) }.getOrNull()
        }

    fun enqueue(session: String, workspace: String, content: String, origin: String, source: String,
                id: String = UUID.randomUUID().toString()): String {
        require(content.isNotBlank() && content.length <= 32_768 && origin in setOf("relay", "schedule"))
        synchronized(lock) {
            val destination = file(id)
            if (destination.isFile) return id
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
            check(directory.listFiles().orEmpty().count { it.extension == "json" } < 64) { "Session inbox is full." }
            val record = JSONObject().put("id", id).put("session", session).put("workspace", workspace)
                .put("createdAt", System.currentTimeMillis()).put("origin", origin)
                .put("source", source).put("content", content)
            val temp = File.createTempFile("delivery-", ".tmp", directory)
            try {
                temp.outputStream().use { stream -> stream.write(record.toString().toByteArray()); stream.fd.sync() }
                check(temp.renameTo(destination))
            } finally {
                temp.delete()
            }
        }
        Handler(Looper.getMainLooper()).post { MainActivity.pendingTurnsChanged() }
        return id
    }

    fun list() = synchronized(lock) { JSONArray(records()) }

    fun ack(id: String) = synchronized(lock) {
        val target = file(id)
        check(!target.exists() || target.delete())
        JSONObject()
    }

    fun cancel(session: String? = null, origin: String? = null, source: String? = null) = synchronized(lock) {
        for (entry in records()) {
            if ((session == null || entry.optString("session") == session ||
                    entry.optString("origin") == "relay" && entry.optString("source") == session) &&
                (origin == null || entry.optString("origin") == origin) &&
                (source == null || entry.optString("source") == source)) ack(entry.getString("id"))
        }
        JSONObject()
    }

    companion object { private val lock = Any() }
}
