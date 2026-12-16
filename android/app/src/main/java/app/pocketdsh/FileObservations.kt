package app.pocketdsh

import org.json.JSONObject
import java.util.Collections

/** In-memory snapshots. A missing key is unobserved, a null value is observed absent. */
internal object FileObservations {
    private data class Key(val session: String, val reply: String, val workspace: String?, val home: String?)

    private class Recent<K, V>(private val capacity: Int) : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > capacity
    }

    private val replies = Recent<Key, MutableMap<String, ByteArray?>>(128)

    @Synchronized
    fun open(context: JSONObject?, workspace: WorkspaceStorage?, home: WorkspaceStorage?): MutableMap<String, ByteArray?> {
        val versions = Collections.synchronizedMap(Recent<String, ByteArray?>(256))
        val session = context?.optString("session") ?: return versions
        val reply = context.optString("reply")
        if (session.isBlank() || reply.isBlank()) return versions
        val key = Key(session, reply, workspace?.instructionIdentity(), home?.instructionIdentity())
        // A retry/continuation may have already executed tools under this reply ID.
        replies[key]?.let { return it }
        val parent = context.optString("parent")
        if (parent.isNotBlank()) {
            replies[key.copy(reply = parent)]?.let { prior ->
                synchronized(prior) { versions.putAll(prior) }
            }
        }
        replies[key] = versions
        return versions
    }
}
