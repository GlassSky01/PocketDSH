package app.pocketdsh

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.io.InputStream

// A provider may block even after cancellation. Never queue more work behind a stuck search.
private val readerSlots = Semaphore(18)
private val searches = ToolDeadline("search", "SEARCH_BUSY: previous searches are still stopping. Try a narrower path later.")

internal fun vcsNames(glob: Boolean) = if (glob) setOf(".git", ".hg", ".svn", ".bzr", ".jj", ".sl")
    else setOf(".git", ".hg", ".svn")

internal fun searchFiles(root: WorkspaceStorage, base: String, global: Boolean, tool: String,
                         args: JSONObject, active: () -> Unit, timeoutMs: Long = 30_000): String {
    validateSearch(tool, args)
    val resources = SearchResources()
    return searches.run(active, timeoutMs, resources::cancel) { checkActive ->
        val glob = tool == "glob"
        searchPattern(tool) { NativeSearch.run(root, base, global, args, glob) }?.let { return@run it }
        checkActive()
        val source = if (root is DocumentWorkspaceStorage) root.searchView(resources) else root
        val view = object : WorkspaceStorage by source {
            override fun open(path: String) = resources.track(source.open(path))
        }
        searchPattern(tool) {
            NativeSearch.provider(args.getString("pattern"), args.optString("include"), glob)
        }.use { provider ->
            try {
                scanFiles(view, base, global, tool, args, checkActive, provider)
            } finally {
                resources.cancel()
            }
        }
    }
}

internal fun boundedSearch(active: () -> Unit, timeoutMs: Long = 10_000,
                           search: (() -> Unit) -> String): String {
    return searches.run(active, timeoutMs, work = search)
}

/** Horspool scan with overlap between blocks. Only matching files need line decoding. */
private class LiteralProbe(pattern: String) {
    private val needle = pattern.toByteArray()
    private val shift = IntArray(256) { needle.size }.apply {
        for (i in 0 until needle.lastIndex) this[needle[i].toInt() and 255] = needle.lastIndex - i
    }
    private val buffers = object : ThreadLocal<ByteArray>() {
        override fun initialValue() = ByteArray(65536 + needle.size)
    }

    // Keep the first block available for decoding, avoiding a second provider call for small files.
    fun matchingInput(input: InputStream, reopen: () -> InputStream, active: () -> Unit): InputStream? {
        try {
            return probe(input, reopen, active)
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }

    private fun probe(input: InputStream, reopen: () -> InputStream, active: () -> Unit): InputStream? {
        var first = true
        val data = checkNotNull(buffers.get())
        var tail = 0
        while (true) {
            active()
            val read = input.read(data, tail, data.size - tail)
            if (read < 0) {
                input.close()
                return null
            }
            val end = tail + read
            var pos = needle.lastIndex
            while (pos < end) {
                var j = needle.lastIndex
                while (j >= 0 && data[pos - needle.lastIndex + j] == needle[j]) j--
                if (j < 0) {
                    if (first) return java.io.SequenceInputStream(ByteArrayInputStream(data, 0, end), input)
                    input.close()
                    return reopen()
                }
                pos += shift[data[pos].toInt() and 255]
            }
            first = false
            tail = minOf(end, needle.lastIndex)
            data.copyInto(data, 0, end - tail, end)
        }
    }
}

private data class Hits(val text: String = "", val count: Int = 0, val skipped: Boolean = false)

private fun scanFiles(root: WorkspaceStorage, base: String, global: Boolean, tool: String,
                      args: JSONObject, active: () -> Unit, native: NativeSearch.Provider?): String {
    val pattern = args.getString("pattern")
    val grep = tool == "grep"
    val regex = if (native == null && grep && pattern.any { it in "\\.^$|?*+()[]{}" })
        searchPattern(tool) { Regex(pattern) } else null
    val selection = SearchSelection(root, base, !grep, pattern, args.optString("include"), active, native)
    val output = StringBuilder()
    val remaining = java.util.concurrent.atomic.AtomicInteger(20_000_000)
    fun account(text: String) {
        check(remaining.addAndGet(-text.toByteArray().size - 1) >= 0) {
            "SEARCH_RAW_OUTPUT_OVERFLOW: narrow the search path or pattern."
        }
    }
    var visited = 0
    var limited = false
    var skipped = 0
    var matches = 0
    val vcs = vcsNames(!grep)
    val globPaths = mutableListOf<Pair<Long, String>>()
    val probe = if (native == null && grep && regex == null && pattern.length in 4..8192) LiteralProbe(pattern) else null
    val pool = Executors.newFixedThreadPool(6) { task ->
        Thread(task, "PocketDSH-grep").apply { isDaemon = true }
    }
    val pending = java.util.ArrayDeque<Future<Hits>>()
    fun checkWorker() {
        check(!Thread.currentThread().isInterrupted) { "Search cancelled" }
        active()
    }
    fun scan(path: String, label: String): Hits {
        checkWorker()
        val lines = StringBuilder()
        var count = 0
        try {
            if (native != null) {
                val result = root.open(path).use(native::grep)
                val found = result.substringBefore('\n').toInt()
                if (found == 0) return Hits()
                val text = label + "\n" + result.substringAfter('\n')
                account(text)
                return Hits(text, found)
            }
            val stream = if (probe == null) root.open(path)
                else probe.matchingInput(root.open(path), { root.open(path) }, ::checkWorker) ?: return Hits()
            InputStreamReader(stream, Charsets.UTF_8.newDecoder()).buffered().use { input ->
                var number = 0
                while (true) {
                    checkWorker()
                    val line = input.readLine() ?: break
                    number++
                    if ('\u0000' in line) break
                    if (regex?.containsMatchIn(line) ?: line.contains(pattern)) {
                        if (count++ == 0) { account(label); lines.appendLine(label) }
                        val prefix = utf8Prefix(line.take(2000), 2000)
                        val preview = "Line $number: $prefix" + if (line.length > prefix.length) " (line truncated)" else ""
                        account(preview)
                        lines.appendLine(preview)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is java.io.IOException || e is SecurityException ||
                e is IllegalArgumentException && e.message.orEmpty().startsWith("SEARCH_FAILED:")) return Hits(skipped = true)
            throw e
        }
        return Hits(lines.toString(), count)
    }
    fun collect() {
        val hits = try { pending.removeFirst().get() } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
        if (hits.skipped) skipped++
        if (hits.count == 0) return
        if (output.isNotEmpty()) output.appendLine()
        output.append(hits.text)
        matches += hits.count
    }
    fun inspect(path: String) {
        active()
        val label = if (global) "~/.dsh/$path" else path
        if (!grep) {
            account(label)
            globPaths.add((root.modifiedAt(path) ?: Long.MAX_VALUE) to label)
            return
        }
        pending.addLast(pool.submit<Hits> {
            // A timed-out provider can ignore interrupts; bound those outstanding reads across searches.
            check(readerSlots.tryAcquire()) { "SEARCH_BUSY: previous reads are still stopping." }
            try { scan(path, label) } finally { readerSlots.release() }
        })
        if (pending.size >= 12) collect()
    }
    fun visit(dir: String, entries: List<String>) {
        val stack = java.util.ArrayDeque<Pair<String, Iterator<String>>>()
        selection.parents()
        fun push(name: String, items: List<String>) {
            val take = (100_000 - visited).coerceAtLeast(0)
            if (items.size > take) limited = true
            visited += minOf(items.size, take)
            if (take > 0) stack.push(name to selection.accept(name, items.take(take)).iterator())
        }
        push(dir, entries)
        while (stack.isNotEmpty()) {
            active()
            val (parent, iterator) = stack.peek()
            if (!iterator.hasNext()) {
                stack.pop()
                continue
            }
            val entry = iterator.next()
            val name = entry.removeSuffix("/")
            if (!validPathPart(name) || name in vcs) continue
            val path = if (parent == ".") name else "$parent/$name"
            if (entry.endsWith("/")) {
                if (visited >= 100_000 || path.length > 4096) {
                    limited = true
                    continue
                }
                val items = try { root.listFolder(path) } catch (error: Exception) {
                    if (error !is java.io.IOException && error !is SecurityException && error !is IllegalArgumentException) throw error
                    skipped++
                    continue
                }
                push(path, items)
            } else inspect(path)
        }
    }
    try {
        if (base.split('/').none { it in vcs }) {
            val entries = try { root.listFolder(base) } catch (error: Exception) {
                if (error is InterruptedException || error is ToolTimeoutError || error is java.util.concurrent.CancellationException) throw error
                if (!grep || base == "." || !root.exists(base)) throw error
                null
            }
            if (entries == null) inspect(base) else visit(base, entries)
        }
        while (pending.isNotEmpty()) collect()
    } finally {
        pool.shutdownNow()
    }
    if (!grep) {
        globPaths.sortWith(compareBy({ it.first }, { it.second }))
        globPaths.forEach { output.appendLine(it.second) }
    }
    skipped += selection.warnings
    if (skipped > 0 && matches == 0 && globPaths.isEmpty()) throw SearchFailure("SEARCH_FAILED",
        "$tool search failed: $skipped paths could not be read.")
    if (limited) output.appendLine("[Results limited. Narrow the search path.]")
    if (skipped > 0) output.appendLine().appendLine("[Skipped $skipped unreadable paths.]").appendLine(INCOMPLETE_SEARCH)
    val body = output.toString().trimEnd('\n')
    if (!grep) return body.ifEmpty { "No files found" }
    if (matches == 0) return if (body.isEmpty()) "No matches found" else "Search incomplete.\n$body"
    val noun = if (matches == 1) "match" else "matches"
    return "Found $matches $noun\n\n$body"
}
