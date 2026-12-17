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

    data class Preview(val text: String, val ref: String? = null, val modelText: String? = null) {
        fun inline(original: String): String {
            modelText?.let { return it }
            if (ref == null) return text
            val head = utf8Prefix(original, 32_000)
            return if (head.length == original.length) original else head + notice(ref)
        }
    }

    fun keep(text: String, budget: Int): Preview {
        if (text.length <= budget && text.toByteArray().size <= budget) {
            return Preview(text)
        }
        val id = UUID.randomUUID().toString()
        val file = File(directory, id)
        return try {
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
            file.bufferedWriter().use { it.write(text) }
            allowed.add(id)
            Preview(utf8Prefix(text.take(budget + 1), budget) + notice(id), id)
        } catch (_: Exception) {
            file.delete()
            Preview(utf8Prefix(text.take(budget + 1), budget) + "\n[Output truncated; full output could not be saved.]")
        }
    }

    /** Keep the job status visible even when the output body goes into a reference. */
    fun job(text: String): Preview {
        val saved = keep(text, 8192)
        if (saved.text == text) return saved
        val status = text.substringAfterLast("\n[status: ", "")
        if (status.isEmpty()) return saved
        val suffix = "\n[status: $status"
        val model = saved.inline(text)
        return Preview(saved.text + suffix, saved.ref, if (model == text) model else model + suffix)
    }

    /** Save the sorted, unsampled result before applying either display budget. */
    fun search(tool: String, full: String, path: String, sample: Boolean): Preview {
        val incomplete = full.endsWith(INCOMPLETE_SEARCH)
        val results = if (incomplete) full.substringBeforeLast("\n\n[Skipped ") else full
        val partial = results.endsWith("[Results limited. Narrow the search path.]")
        val page = if (tool == "glob") globPage(results, path, sample, partial) else grepPage(results)
        if (page == null) {
            val saved = keep(full, 8192)
            if (!incomplete || saved.text == full) return saved
            val suffix = "\n\n$INCOMPLETE_SEARCH"
            val model = saved.inline(full)
            return Preview(saved.text + suffix, saved.ref, if (model == full) model else model + suffix)
        }
        val saved = keep(full, 0)
        val hint = saved.ref?.let { notice(it) }
            ?: "\n[The complete result could not be saved. Narrow the search.]"
        val warning = if (incomplete) "\n\n$INCOMPLETE_SEARCH" else if (partial) "\n[Search incomplete. Narrow the search path.]" else ""
        fun display(limit: Int) = utf8Prefix(page, limit) + warning + hint
        return Preview(display(8192), saved.ref, display(32000))
    }

    private fun globPage(full: String, path: String, sample: Boolean, partial: Boolean): String? {
        val count = full.count { it == '\n' } + if (partial) 0 else 1
        if (count <= 100) return null
        val prefix = path.removePrefix("./").trimEnd('/').takeUnless { it.isEmpty() || it == "." }
            ?.plus("/") ?: if (full.startsWith("~/.dsh/")) "~/.dsh/" else ""
        val paths = full.lineSequence().take(count)
        if (!sample) return paths.take(100).joinToString("\n") + "\n\n(Showing 100 of $count paths.)"
        val groups = linkedMapOf<String, MutableList<String>>()
        for (item in paths) {
            val key = item.removePrefix(prefix).substringBefore('/')
            if (groups.size == 100 && key !in groups) break
            val group = groups.getOrPut(key) { mutableListOf() }
            if (group.size < 100) group.add(item)
        }
        val selected = groups.values.map { mutableListOf<String>() }
        var remaining = 100
        for (index in 0 until 100) {
            groups.values.forEachIndexed { i, group ->
                if (remaining > 0 && index < group.size) {
                    selected[i].add(group[index])
                    remaining--
                }
            }
            if (remaining == 0) break
        }
        return selected.flatten().joinToString("\n") + "\n\n(Showing 100 of $count paths sampled across top-level entries.)"
    }

    private fun grepPage(full: String): String? {
        val count = full.substringBefore('\n').removePrefix("Found ").substringBefore(' ').toIntOrNull() ?: return null
        if (count <= 250) return null
        return buildString {
            appendLine("Found 250 of $count matches")
            var kept = 0
            var header = true
            for (line in full.lineSequence().drop(1)) {
                appendLine(line)
                if (line.isEmpty()) header = true
                else if (header) header = false
                else if (++kept == 250) break
            }
        }.trimEnd()
    }

    fun read(args: JSONObject): String {
        val id = args.getString("reference")
        require(id in allowed) { "The output reference is not in this conversation branch." }
        val file = File(directory, id)
        check(file.isFile) { "The full output is unavailable on this device." }
        val offset = args.getString("offset").toIntOrNull() ?: error("Provide a numeric offset.")
        require(offset >= 0 && offset <= file.length()) { "Invalid offset." }
        return file.bufferedReader().use { reader ->
            var left = offset.toLong()
            while (left > 0) {
                val skipped = reader.skip(left)
                require(skipped > 0) { "Invalid offset." }
                left -= skipped
            }
            val buffer = CharArray(4097)
            var size = 0
            while (size < buffer.size) {
                val n = reader.read(buffer, size, buffer.size - size)
                if (n < 0) break
                size += n
            }
            require(size == 0 || !buffer[0].isLowSurrogate()) { "Invalid offset. Use the previous nextOffset." }
            val page = utf8Prefix(String(buffer, 0, size), 4096)
            JSONObject().put("text", page).put("nextOffset",
                if (page.length < size) offset + page.length else JSONObject.NULL).toString()
        }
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
