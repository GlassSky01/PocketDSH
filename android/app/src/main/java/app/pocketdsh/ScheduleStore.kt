package app.pocketdsh

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Commit the calendar and pending messages in one atomic file. An alert or
 * a UI callback can be lost without losing an already advanced occurrence. */
internal class ScheduleStore(
    private val file: File,
    private val clock: () -> Long,
    private val wake: (Long?) -> Unit,
    private val changed: (List<String>) -> Unit,
) {
    companion object { private val lock = Any() }

    private fun <T> access(preview: Boolean = false, refresh: Boolean = false, block: (ScheduleBook) -> T): T =
        synchronized(lock) {
            val atomic = AtomicFile(file)
            val state = if (!file.exists() && !File(file.path + ".bak").exists()) JSONObject()
                else JSONObject(atomic.readFully().toString(Charsets.UTF_8))
            val book = ScheduleBook(state, clock())
            val hadPending = state.getJSONArray("outbox").length() != 0
            val ready = if (refresh) book.collect() else emptyList()
            val result = block(book)
            if (!preview) {
                if (book.dirty) {
                    val stream = atomic.startWrite()
                    try {
                        stream.write(state.toString().toByteArray())
                        atomic.finishWrite(stream)
                    } catch (error: Throwable) {
                        atomic.failWrite(stream)
                        throw error
                    }
                }
                if (book.dirty || refresh && book.nextWake() != null) wake(book.nextWake())
                if (ready.isNotEmpty() || hadPending && state.getJSONArray("outbox").length() == 0) changed(ready)
            }
            result
        }

    fun perform(method: String, args: JSONObject, scope: AgentScope, settings: JSONObject, preview: Boolean = false) =
        access(preview) { it.perform(method, args, scope, settings) }

    fun pending(other: JSONArray): JSONObject = access(refresh = true) { book ->
        val entries = (other.objects() + book.pending()).sortedBy { it.getLong("createdAt") }
        JSONObject().put("entries", JSONArray(entries)).put("nextWake", book.nextWake())
    }

    fun refresh() = access(refresh = true) {}
    fun ack(id: String, delivered: Boolean = true) = access { it.ack(id, delivered) }
    fun detach(workspace: String) = access { require(workspace.isNotBlank()); it.clear(workspace = workspace) }
    fun clear(session: String?) = access { it.clear(session) }
}
