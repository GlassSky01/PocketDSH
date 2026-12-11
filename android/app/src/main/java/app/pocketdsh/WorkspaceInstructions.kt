package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** Reconciles the instruction state attached to the active conversation branch. */
internal class WorkspaceInstructions(
    private val storage: WorkspaceStorage?,
    private val workspace: String,
    private val homes: List<Home>,
    private val legacyGlobal: String,
    prior: JSONObject?,
    private val baselineVisible: Boolean,
    workingDirectory: String = ".",
) {
    data class Home(val label: String, val identity: String, val storage: WorkspaceStorage?)
    data class Note(val id: String, val text: String, val source: JSONObject) {
        fun json() = JSONObject().put("id", id).put("text", text)
    }
    private data class File(val path: String, val scope: String, val global: Boolean, val content: String) {
        val digest = fingerprint(content)
    }
    private data class Candidate(val path: String, val scope: String, val global: Boolean, val read: () -> String?)
    private data class Change(val file: File, val action: String)
    private data class Rendered(
        val text: String,
        val represented: List<Change>,
        val sections: List<String> = emptyList(),
        val omitted: List<Change> = emptyList(),
        val truncated: String = "",
        val intro: String? = null,
    )

    private val cwd = if (workingDirectory == ".") emptyList() else workspacePath(workingDirectory)
    private val projectRoot = if (storage == null) cwd else (cwd.size downTo 0).map { cwd.take(it) }.firstOrNull { path ->
        storage.exists((path + ".git").joinToString("/"))
    } ?: cwd
    private val identity = fingerprint(listOf(workspace, storage?.instructionIdentity(), homes.map { it.identity },
        cwd, projectRoot).toString())
    private val compatible = prior?.optString("identity") == identity
    private val baselineDirectories = (projectRoot.size..cwd.size).map { cwd.take(it).joinToString("/") }
    private val directories = baselineDirectories.toCollection(linkedSetOf())
    private val tracked = baselineDirectories.toMutableSet()
    private val visible = linkedMapOf<String, String>()
    private val excluded = mutableSetOf<String>()
    private var baseline = if (compatible) prior?.optString("baseline").orEmpty() else ""
    private var last = if (compatible) prior?.optString("last").orEmpty() else ""

    init {
        if (compatible || prior != null && prior.optString("workspace") == workspace && !prior.has("identity")) {
            val previous = prior?.optJSONArray("directories")
            for (i in 0 until (previous?.length() ?: 0)) {
                val path = previous?.optString(i).orEmpty()
                if (path.isNotEmpty() && runCatching { workspacePath(path) }.isSuccess) directories.add(path)
            }
            prior?.optJSONArray("tracked")?.let { known ->
                for (index in 0 until known.length()) {
                    val path = known.getString(index)
                    if (path in directories) tracked.add(path)
                }
            }
        }
        if (compatible) {
            prior?.optJSONObject("files")?.let { files ->
                for (path in files.keys()) visible[path] = files.getString(path)
            }
            prior?.optJSONArray("excluded")?.let { paths ->
                for (index in 0 until paths.length()) excluded.add(paths.getString(index))
            }
        }
    }

    /** Only successful, structured file reads and writes discover new scopes. */
    fun touch(path: String) {
        val parts = workspacePath(path).dropLast(1)
        if (parts.take(cwd.size) != cwd) return
        for (index in cwd.size until parts.size) directories.add(parts.take(index + 1).joinToString("/"))
    }

    fun start(): Note? {
        if (compatible && baselineVisible && baseline.isNotEmpty()) return reconcile()
        return rebuild(replacement = hadPriorBaseline)
    }

    private val hadPriorBaseline = !prior?.optString("baseline").isNullOrEmpty()

    fun rebuild(replacement: Boolean = true): Note {
        visible.clear()
        excluded.clear()
        val groups = candidates()
        val observed = groups.map { group -> group.mapNotNull { candidate -> runCatching { candidate.load() }.getOrNull() } }
        val candidates = observed.map { group -> group.groupBy { it.content.trim() }.values }
        val files = candidates.flatMap { group -> group.map { it.first() } }
        val intro = when {
            !replacement -> guidance
            files.isEmpty() -> "$replacementIntro No workspace instructions are currently active."
            else -> "$replacementIntro $guidance"
        }
        val rendered = if (files.isEmpty() && !replacement) Rendered("", emptyList())
            else render(files.map { Change(it, "baseline") }, intro)
        remember(rendered.represented)
        excluded.addAll(candidates.flatten().filter { it.first().path !in visible }.flatten().map { it.path })
        directories.retainAll(tracked)
        return note(rendered, true).also { baseline = it.id }
    }

    fun reconcile(): Note? {
        val changes = candidates().flatMap { group ->
            // Absence is different from a provider/read failure. Keep the group's last state on failure.
            val present = runCatching {
                group.filterNot { it.path in excluded }.mapNotNull { it.load() }.distinctBy { it.content.trim() }
            }.getOrNull() ?: return@flatMap emptyList()
            val byPath = present.associateBy { it.path }
            group.mapNotNull { candidate ->
                val file = byPath[candidate.path]
                val old = visible[candidate.path]
                when {
                    file == null && old != null -> Change(File(candidate.path, candidate.scope, candidate.global, ""), "remove")
                    file == null || old == file.digest -> null
                    old != null -> Change(file, "replace")
                    else -> Change(file, "set")
                }
            }
        }
        if (changes.isEmpty()) {
            directories.retainAll(tracked)
            return null
        }
        val rendered = render(changes, "")
        if (rendered.represented.isEmpty()) return null
        remember(rendered.represented)
        directories.retainAll(tracked)
        return note(rendered, false)
    }

    fun state() = JSONObject().put("workspace", workspace).put("identity", identity).put("baseline", baseline)
        .put("last", last).put("directories", JSONArray(directories.filter { it.isNotEmpty() }))
        .put("tracked", JSONArray(tracked.filter { it.isNotEmpty() }))
        .put("files", JSONObject(visible)).put("excluded", JSONArray(excluded.toList()))

    private fun note(rendered: Rendered, baseline: Boolean): Note {
        val changes = rendered.represented.map { (file, action) ->
            JSONObject().put("path", file.path).put("action", if (action == "baseline") "set" else action)
                .put("digest", file.digest)
        }
        val source = JSONObject().put("kind", "agent-instructions").put("form", "instructions")
            .put("baseline", baseline).put("changes", JSONArray(changes))
        return Note(UUID.randomUUID().toString(), rendered.text, source).also { last = it.id }
    }

    private fun remember(changes: List<Change>) {
        for ((file, action) in changes) {
            if (action == "remove") visible.remove(file.path) else visible[file.path] = file.digest
            if (!file.global) {
                val suffix = file.scope.removePrefix("./").takeUnless { it == "." || it.isEmpty() }
                tracked.add((projectRoot + listOfNotNull(suffix)).joinToString("/"))
            }
        }
    }

    private fun candidates(): List<List<Candidate>> = buildList {
        add(homes.map { home ->
            Candidate("${home.label}/AGENTS.md", "", true) {
                val source = home.storage
                if (source == null && home.identity.isNotEmpty()) error("Instruction folder is unavailable")
                val text = source?.readInstruction("AGENTS.md")
                text ?: legacyGlobal.takeIf { home.label == "~/.dsh" && home.identity.isEmpty() && it.isNotBlank() }
            }
        })
        if (storage != null) {
            for (directory in directories) {
                add(names.map { name ->
                    val relative = if (directory.isEmpty()) name else "$directory/$name"
                    val rooted = if (projectRoot.isEmpty()) relative else relative.removePrefix(projectRoot.joinToString("/") + "/")
                    val display = if (rooted.substringBefore('/') in reservedScopes) "./$rooted" else rooted
                    Candidate(display, display.substringBeforeLast('/', "."), false) { storage.readInstruction(relative) }
                })
            }
        }
    }

    private fun Candidate.load() = read()?.let { File(path, scope, global, it) }

    private fun render(changes: List<Change>, intro: String): Rendered {
        val whole = renderChain(changes, intro)
        val global = changes.filter { it.file.global }
        val project = changes.filterNot { it.file.global }
        if ((whole.omitted.isEmpty() && whole.truncated.isEmpty()) || global.isEmpty() || project.isEmpty()) return whole
        val parts = listOf(renderChain(global, intro), renderChain(project, intro))
        val marker = budgetNotice(parts.flatMap { it.omitted }, parts.map { it.truncated }
            .filter(String::isNotEmpty).joinToString(", ").replace(", truncated ", ", "))
        val mergedIntro = if (parts.any { it.intro == intro }) intro else parts.firstNotNullOfOrNull { it.intro }.orEmpty()
        val merged = frame(mergedIntro, parts.flatMap { it.sections }, marker)
        return if (byteLength(merged) <= 2 * budget) Rendered(merged, parts.flatMap { it.represented }) else whole
    }

    private fun renderChain(changes: List<Change>, intro: String): Rendered {
        for (start in changes.indices) {
            val kept = changes.drop(start)
            val notice = budgetNotice(changes.take(start), "")
            val text = frame(intro, kept.map(::section), notice)
            if (byteLength(text) <= budget) return Rendered(text, kept, kept.map(::section), changes.take(start), intro = intro)
        }
        if (changes.isEmpty()) return Rendered(frame(intro, emptyList()), emptyList())
        val last = changes.last()
        val file = last.file
        val originalBytes = byteLength(file.content)
        val omitted = changes.dropLast(1)
        for (heading in listOf(intro, compactIntro)) {
            var low = 0
            var high = minOf(originalBytes, budget)
            var best: Rendered? = null
            while (low <= high) {
                val count = (low + high) / 2
                val text = utf8Prefix(file.content, count)
                val truncation = "truncated ${file.path} from $originalBytes to ${byteLength(text)} bytes"
                val partial = last.copy(file = file.copy(content = text))
                val section = section(partial)
                val rendered = frame(heading, listOf(section), budgetNotice(omitted, truncation))
                if (byteLength(rendered) <= budget) {
                    best = Rendered(rendered, if (text.isNotEmpty() || originalBytes == 0) listOf(last) else emptyList(),
                        listOf(section), omitted, truncation, heading)
                    low = count + 1
                } else high = count - 1
            }
            if (best != null) return best
        }
        val truncation = "truncated ${file.path} from $originalBytes to 0 bytes"
        val notice = budgetNotice(omitted, truncation)
        val section = section(last.copy(file = file.copy(content = "")))
        val headingOnly = escape("$notice\n\n$section")
        if (byteLength(headingOnly) <= budget) {
            return Rendered(headingOnly, if (originalBytes == 0) listOf(last) else emptyList(),
                listOf(section), omitted, truncation)
        }
        return Rendered(utf8Prefix(escape(notice), budget), emptyList(), omitted = omitted, truncated = truncation)
    }

    private fun budgetNotice(omitted: List<Change>, truncated: String): String {
        val omittedText = if (omitted.isEmpty()) "" else "omitted " + omitted.joinToString(", ") { it.file.path }
        val details = listOf(omittedText, truncated).filter(String::isNotEmpty).joinToString("; ")
        return if (details.isEmpty()) "" else "Workspace instruction budget $budget bytes: $details"
    }

    private fun section(change: Change): String {
        val (file, action) = change
        val scope = if (file.global) "These user-global instructions apply to all work." else
            "These instructions apply to work under `${file.scope}`."
        return when (action) {
            "set" -> "Additional instructions from: ${file.path}\n\n$scope Use them as guidance when relevant; more specific instructions take precedence. $priority\n\n${file.content}"
            "replace" -> "Updated instructions from: ${file.path}\n\nThis file changed after it was loaded. Use the following content instead of the previously loaded instructions from this file.\n\n${file.content}"
            "remove" -> "Instructions removed: ${file.path}\n\nThe previously loaded instructions from this file no longer apply."
            else -> "Instructions from: ${file.path}\n\n${file.content}"
        }
    }

    private fun frame(intro: String, sections: List<String>, notice: String = "") =
        "<system-reminder>\n" + escape((listOf(notice, intro) + sections).filter(String::isNotEmpty).joinToString("\n\n")) +
            "\n</system-reminder>"

    companion object {
        const val DSH_HOME = "instruction-home-dsh"
        const val AGENTS_HOME = "instruction-home-agents"
        private const val budget = 65_536
        private const val priority = "They do not override system, developer, or direct user instructions."
        private const val guidance = "The following workspace instructions may be relevant to your work. " +
            "Use them as guidance when applicable. More specific instructions take precedence over broader ones. " + priority
        private const val replacementIntro = "This complete workspace instruction baseline replaces all earlier workspace instruction baselines."
        private const val compactIntro = "Workspace instructions were omitted or truncated to fit the configured byte budget."
        private val names = listOf("AGENTS.md", "CLAUDE.md", "AGENTS.local.md", "CLAUDE.local.md")
        private val reservedScopes = setOf("user-global", "agents-global")
        private fun byteLength(text: String) = text.toByteArray(Charsets.UTF_8).size
        private fun escape(text: String) = text.replace("</system-reminder>", "<\\/system-reminder>")
        private fun fingerprint(text: String) = MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}

internal fun utf8Prefix(text: String, maxBytes: Int): String {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return text
    var end = maxBytes.coerceAtLeast(0)
    while (end > 0 && (bytes[end].toInt() and 0xc0) == 0x80) end--
    return String(bytes, 0, end, Charsets.UTF_8)
}
