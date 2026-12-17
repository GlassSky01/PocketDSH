package app.pocketdsh

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Independent atomic records. A partially written answer never makes a child
 * appear finished. No provider headers, model credentials or private reasoning. */
internal class AgentJournal(private val base: File, val scope: AgentScope) {
    constructor(app: Context, scope: AgentScope) : this(root(app), scope)

    private val directory = File(base, key(scope.session) + "." + key(scope.workspace))
    private val board = File(directory, "board.json")
    private val agents = File(directory, "agents")
    private val workflows = File(directory, "workflows")
    private val summaries = mutableMapOf<String, String>()

    private fun write(file: File, text: String) = synchronized(lock) {
        val parent = checkNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs() || parent.isDirectory)
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(text.toByteArray())
            atomic.finishWrite(stream)
        } catch (error: Throwable) {
            atomic.failWrite(stream)
            throw error
        }
    }

    private fun read(file: File) = AtomicFile(file).readFully().toString(Charsets.UTF_8)

    private fun list(dir: File) = synchronized(lock) {
        dir.listFiles().orEmpty().filter { it.name.endsWith(".json") }.map { JSONObject(read(it)) }
            .sortedBy { it.optLong("createdAt") }
    }

    fun tasks() = synchronized(lock) { if (board.isFile) JSONArray(read(board)) else JSONArray() }
    fun saveTasks(tasks: JSONArray) = write(board, tasks.toString())
    fun records() = list(agents)

    private fun agent(name: String) = File(agents, key(name) + ".json")
    fun turns(name: String) = synchronized(lock) { JSONObject(read(agent(name))).getJSONArray("turns") }

    // Keep inactive transcripts on disk. Polling a busy group reads only the
    // selected member's detailed transcript, irrespective of its sibling count.
    fun members(selected: String? = null, restore: Boolean = false): List<JSONObject> = synchronized(lock) {
        val detail = selected?.let { agent(it).name }
        agents.listFiles().orEmpty().filter { it.name.endsWith(".json") }.map { file ->
            if (file.name == detail) return@map JSONObject(read(file))
            summaries[file.name]?.let { return@map JSONObject(it) }
            val record = JSONObject(read(file))
            if (restore && record.optString("status") == "running") {
                record.put("status", "interrupted")
                record.getJSONArray("turns").objects().filter { it.optString("status") == "running" }
                    .forEach { it.put("status", "interrupted") }
                save(record)
            }
            record.remove("turns")
            summaries[file.name] = record.toString()
            record
        }.sortedBy { it.optLong("createdAt") }
    }

    fun save(record: JSONObject) = synchronized(lock) {
        val file = agent(record.getString("name"))
        val turns = record.getJSONArray("turns")
        var text = record.toString()
        if (text.length > 1_048_576 && turns.length() > 1) {
            var size = text.length
            while (size > 1_048_576 && turns.length() > 1) size -= turns.remove(0).toString().length
            text = record.toString()
        }
        write(file, text)
        val projection = JSONObject()
        record.keys().forEach { if (it != "turns") projection.put(it, record.get(it)) }
        summaries[file.name] = projection.toString()
    }
    fun workflows() = list(workflows)
    private fun runFile(id: String) = File(workflows, key(id) + ".json")
    fun restoreWorkflows() = synchronized(lock) {
        for (record in workflows()) if (record.optString("status") == "running") {
            saveWorkflow(record.put("status", "interrupted").put("endedAt", System.currentTimeMillis()))
        }
    }

    fun saveWorkflow(record: JSONObject) = synchronized(lock) {
        val file = runFile(record.getString("id"))
        if (!file.exists()) {
            // Retain recent workflow diagnostics separately from continuable
            // team members. One workflow can produce up to 64 one-shot children.
            workflows().dropLast(31).forEach { AtomicFile(runFile(it.getString("id"))).delete() }
            members().filter { it.optString("role") == "workflow" && it.optString("status") != "running" }
                .dropLast(192).forEach {
                    val expired = agent(it.getString("name"))
                    AtomicFile(expired).delete()
                    summaries.remove(expired.name)
                }
        }
        write(file, record.toString())
    }

    fun snapshot(active: Boolean = false, selected: String? = null): JSONObject {
        val entries = members(selected).map { record ->
            if (!active && record.optString("status") == "running") record.put("status", "interrupted")
            if (selected != record.getString("name")) record.remove("turns")
            else if (!active) record.optJSONArray("turns")?.objects()?.forEach { turn ->
                if (turn.optString("status") == "running") turn.put("status", "interrupted")
            }
            record.remove("schema")
            record
        }
        val tasks = TeamBoard(tasks(), { false }) {}.snapshot()
        val runs = workflows().map {
            if (!active && it.optString("status") == "running") it.put("status", "interrupted")
            it
        }
        return JSONObject().put("active", active).put("agents", JSONArray(entries))
            .put("tasks", tasks).put("workflows", JSONArray(runs))
    }

    companion object {
        private fun root(app: Context) = File(app.noBackupFilesDir, "agent-teams")
        private val lock = Any()
        private fun key(value: String) = UUID.nameUUIDFromBytes(value.toByteArray()).toString()
        fun remove(app: Context, session: String? = null) = synchronized(lock) {
            val prefix = session?.let { key(it) + "." }
            root(app).listFiles()?.filter { prefix == null || it.name.startsWith(prefix) }?.forEach { it.deleteRecursively() }
        }
    }
}

internal class AgentNotice(
    val text: String, val kind: String, val sender: String, val id: String = UUID.randomUUID().toString(),
    val changes: JSONArray? = null,
) {
    fun event(): String {
        val source = JSONObject().put("kind", kind).put("sender", sender).put("platform", "pocketdsh")
            .put("form", if (kind == "agent-message") "relay" else "notice")
        val injection = JSONObject().put("id", id).put("at", System.currentTimeMillis()).put("text", text)
            .put("source", source).put("workspaceChanges", changes?.takeIf { it.length() > 0 })
        return JSONObject().put("type", "pocketdsh_context").put("context", injection).toString()
    }
}

internal interface AgentHooks {
    fun beforeStep(request: JSONObject): List<AgentNotice>
    /** Called only when the provider wants to end the turn. */
    fun continueAfter(answer: String?, usage: JSONObject): Boolean
    fun observe(result: JSONObject)
}
