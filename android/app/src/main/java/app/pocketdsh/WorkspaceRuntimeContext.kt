package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The last durable runtime snapshot and the Android facts available for the next request. */
internal class WorkspaceRuntimeContext(
    private val workspace: WorkspaceStorage?,
    private val sharedReadable: () -> Boolean,
    previous: JSONObject?,
    private val home: WorkspaceStorage? = null,
    private val filePolicy: String = "workspace-write",
    private val extensions: () -> List<Pair<String, String>> = { emptyList() },
) {
    private data class Section(val name: String, val text: String)

    private var seen = previous != null
    private var sections = previous?.optJSONArray("sections")?.objects()?.map {
        Section(it.optString("name"), it.optString("text"))
    }
    private var retainedText = previous?.takeIf { it.optBoolean("retained") }?.optString("text")

    fun refresh(context: WorkspaceCompaction, emit: (String) -> Unit) {
        val current = collect()
        if (!seen && current.isEmpty()) return
        if (current == sections && retainedText?.let(context::containsRetainedContext) == true) return

        val intro = if (seen) {
            "The following information describes your current session. It replaces earlier versions of this context, including any retained in conversation summaries."
        } else "The following information describes your current session:"
        val body = current.joinToString("\n\n") { it.text }.replace(Regex("</system-reminder\\s*>", RegexOption.IGNORE_CASE)) {
            "<\\" + it.value.substring(1)
        }
        val text = if (current.isEmpty()) {
            "<system-reminder>\nCurrent runtime context: none. Earlier runtime-context snapshots no longer apply.\n</system-reminder>"
        } else "<system-reminder>\n$intro\n\n$body\n</system-reminder>"

        context.appendStepContext(text)
        seen = true
        sections = current
        retainedText = text
        emit(JSONObject().put("type", "pocketdsh_context").put("context", JSONObject()
            .put("id", UUID.randomUUID().toString()).put("at", System.currentTimeMillis()).put("text", text)
            .put("source", JSONObject().put("kind", "runtime-context").put("form", "snapshot")
                .put("platform", "pocketdsh").put("sections", JSONArray(current.map {
                    JSONObject().put("name", it.name).put("text", it.text)
                })))).toString())
    }

    private fun collect(): List<Section> = buildList {
        val directory = workspace?.runtimeDirectory()
        val shared = sharedReadable()
        if (directory != null) {
            val label = JSONObject.quote(directory)
            add(Section("working-directory:current", "Current workspace directory: $label. Use . for the workspace root and relative paths for its contents."))
        }
        val available = home?.runtimeDirectory() != null
        val description = if (home == null || !available) "DSH home directory: unavailable. Do not use ~/.dsh paths."
        else "DSH home directory: ${JSONObject.quote(home.homePath()).replace("\\/", "/")}. Use ~/.dsh/ paths with file tools, independently of the workspace. " +
            "Global instructions: ~/.dsh/AGENTS.md. Skills: ~/.dsh/skills/. Plugins: ~/.dsh/plugins/. " +
            if (filePolicy !in setOf("read-only", "request-write") && home.canWriteWorkspace()) "Global access is read-write. Only make changes requested by the user." else "Global access is read-only."
        add(Section("dsh-home:current", description))
        if (directory != null || shared) {
            val workspacePolicy = when {
                filePolicy == "request-write" -> "Workspace file policy: read-only with one-time approval requests."
                filePolicy == "read-only" -> "Workspace file policy: read-only. File changes are disabled."
                directory == null -> "Workspace file policy: read-only. No workspace is selected."
                workspace?.canWriteWorkspace() == true ->
                    "Workspace file policy: workspace-write. Relative paths use the selected workspace."
                else -> "Workspace file policy: read-only. The selected workspace directory has a read-only Android grant."
            }
            val sharedPolicy = if (shared) " Shared storage search and read tools can access primary shared storage. Shared storage access is read-only." else ""
            add(Section("sandbox:policy", workspacePolicy + sharedPolicy))
        }
        if (filePolicy == "request-write") add(Section("file-approval:policy",
            "The workspace and DSH home are read-only by default. For each mutation request sandbox_permissions=workspace-write and justification. This does not expand Android folder grants."))
        if (filePolicy == "ask") add(Section("file-approval:policy",
            "Each built-in file mutation requires explicit one-time approval. The app asks automatically. Do not bypass a rejection."))
        extensions().forEach { (id, value) -> add(Section(id, value)) }
    }
}
