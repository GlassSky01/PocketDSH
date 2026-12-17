package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifySessionTools(app: Context): String {
    val root = File(app.cacheDir, "session-tools-" + UUID.randomUUID()).apply { check(mkdir()) }
    val library = SessionLibrary(File(root, "staged"))
    val box = File(root, "inbox")
    val inbox = PendingTurns(box)
    val scope = AgentScope("main", "workspace")
    val plugins = AgentPlugins(scope)
    val members = JSONArray()
    fun add(id: String, title: String, workspace: String = "workspace", parent: String? = null,
            archived: Boolean = false): JSONObject {
        val rev = UUID.randomUUID().toString()
        val meta = JSONObject().put("id", id).put("revision", rev).put("title", title).put("parent", parent)
            .put("live", id == "main").put("createdAt", 1).put("archived", archived)
        val events = JSONArray()
        for ((i, text) in listOf("Start $title", "same keyword $title", "New result $title").withIndex()) {
            events.put(JSONObject().put("time", 100L + i).put("type", if (i == 0) "user/message" else "assistant/message")
                .put("seq", i).put("surface", if (i == 1) "shadowed" else "current")
                .put("text", text).put("previous", if (i == 0) null else 0))
        }
        library.store(JSONObject().put("id", id).put("revision", rev).put("events", events).put("workspace", workspace))
        members.put(meta)
        return meta
    }
    try {
        add("main", "Root")
        add("a", "Peer")
        add("b", "Nested", parent = "a")
        add("c", "Last", parent = "b")
        add("archived", "Old", archived = true)
        // Even a stale or incorrectly supplied index must not expose cross-workspace content.
        add("other", "Unrelated", "private")
        val current = SessionTools(members, library, inbox, scope) {}
        current.use {
            it.install(plugins, true)
            check(plugins.declarations(false).size == 6)
            fun call(name: String, args: String = "{}") = plugins.call(name, JSONObject(args))
            val all = call("session_search", """{"query":"KEYword"}""")
            check("Peer" in all && "Last" in all && "Unrelated" !in all && "Root" !in all) { all }
            val filtered = call("session_search", """{"query":"keyword","event_seq_from":1,"event_time_to":"2026-01-01T00:00:00Z","parent_session_ids":["a"],"event_surfaces":["shadowed"]}""")
            check("Nested" in filtered && "Peer" !in filtered && "Last" !in filtered)
            check("No prior" in call("session_search", """{"query":"keyword","event_surfaces":["current"]}"""))
            val self = call("session_event_search", """{"query":"keyword"}""")
            check("Root" in self && "seq 1" in self && "Peer" !in self)
            val trace = call("session_trace", """{"session_id":"b"}""")
            check("Peer" in trace && "Last" in trace && "Unrelated" !in trace)
            val event = call("session_event_read", """{"seq":1,"before":1,"after":1}""")
            check("Start Root" in event && "same keyword Root" in event && "New result Root" in event)
            check("1, 2" in call("session_event_trace", """{"seq":0}"""))
            check(runCatching { call("session_event_read", """{"seq":1,"session_id":"other"}""") }.isFailure)
            check(runCatching { call("session_event_search", """{"query":"x","seq_from":9,"seq_to":1}""") }.isFailure)
            fun deliver(id: String, accept: Boolean) = plugins.call("session_send_message",
                JSONObject().put("session_id", id).put("message", "test message")) { request ->
                check(request.getString("title") == "Peer")
                accept
            }
            for (id in listOf("a", "main", "c", "other", "absent", "archived")) {
                check(runCatching { deliver(id, false) }.isFailure)
            }
            check(inbox.list().length() == 0)
            val id = JSONObject(deliver("a", true)).getString("message_id")
            val ticket = PendingTurns(box).list().objects().single()
            check(ticket.getString("id") == id && ticket.getString("session") == "a" &&
                ticket.getString("content").contains("test message"))
            inbox.enqueue("a", scope.workspace, "duplicate", "relay", "main", id)
            check(inbox.list().length() == 1)
            inbox.ack(id)
            inbox.ack(id)
            check(inbox.list().length() == 0)
            deliver("a", true)
            inbox.cancel("main")
            check(inbox.list().length() == 0)
            library.clear("a")
            check(runCatching { deliver("a", true) }.isFailure)
        }
        SessionTools(members, library, inbox, scope) {}.use {
            val restricted = AgentPlugins(scope)
            it.install(restricted, false)
            check(!restricted.contains("session_send_message"))
        }
    } finally {
        root.deleteRecursively()
    }
    return "PASS: workspace-scoped session searches, history filters, lineage, branch events, relay approvals and durable deduplication.\n"
}
