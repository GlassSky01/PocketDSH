package app.pocketdsh

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.nio.file.FileSystems
import java.nio.file.Paths
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.io.InputStream
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// A provider may block even after cancellation. Never queue more work behind a stuck search.
private val readerSlots = Semaphore(18)
private val searches = ThreadPoolExecutor(0, 3, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
    Thread(task, "PocketDSH-search").apply { isDaemon = true }
}

internal fun vcsNames(glob: Boolean) = if (glob) setOf(".git", ".hg", ".svn", ".bzr", ".jj", ".sl")
    else setOf(".git", ".hg", ".svn")

internal fun searchFiles(root: WorkspaceStorage, base: String, global: Boolean, tool: String,
                         args: JSONObject, active: () -> Unit, timeoutMs: Long = 30_000): String {
    return boundedSearch(active, timeoutMs) { checkActive ->
        NativeSearch.run(root, base, global, args, tool == "glob")?.let { return@boundedSearch it }
        checkActive()
        val view = if (root is DocumentWorkspaceStorage) root.searchView() else root
        scanFiles(view, base, global, tool, args, checkActive)
    }
}

internal fun boundedSearch(active: () -> Unit, timeoutMs: Long = 10_000,
                           search: (() -> Unit) -> String): String {
    active()
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    val task = try {
        searches.submit<String> {
            search {
                check(!Thread.currentThread().isInterrupted) { "Search cancelled" }
                active()
            }
        }
    } catch (_: RejectedExecutionException) {
        error("SEARCH_BUSY: previous searches are still stopping. Try a narrower path later.")
    }
    try {
        while (true) {
            active()
            val remaining = deadline - System.nanoTime()
            check(remaining > 0) { "SEARCH_TIMEOUT: incomplete search. Narrow the search to a specific file or subdirectory." }
            try {
                return task.get(minOf(remaining, 100_000_000L), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                // Check request cancellation while waiting for provider I/O.
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
        }
    } finally {
        task.cancel(true)
    }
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

private data class Hits(val text: String = "", val count: Int = 0, val skipped: Boolean = false, val limited: Boolean = false)

private fun scanFiles(root: WorkspaceStorage, base: String, global: Boolean, tool: String,
                         args: JSONObject, active: () -> Unit): String {
    val pattern = args.getString("pattern")
    require(pattern.isNotEmpty()) { "INVALID_ARGUMENT: pattern is required." }
    val grep = tool == "grep"
    val regex = if (grep && pattern.any { it in "\\.^$|?*+()[]{}" }) Regex(pattern) else null
    val glob = if (!grep) pattern else args.optString("include")
    val matchers = if (glob.isEmpty()) emptyList() else {
        val normalized = glob.removePrefix("./")
        val patterns = mutableSetOf(normalized)
        for (index in normalized.indices.reversed()) {
            if (normalized.startsWith("**/", index) && (index == 0 || normalized[index - 1] == '/')) {
                require(patterns.size <= 32) { "Too many globstar segments." }
                patterns.addAll(patterns.map { it.removeRange(index, index + 3) })
            }
        }
        patterns.map {
            FileSystems.getDefault().getPathMatcher("glob:$it")
        }
    }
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
    val probe = if (grep && regex == null && pattern.length in 4..8192) LiteralProbe(pattern) else null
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
                        val preview = "Line $number: " + utf8Prefix(line.take(2000), 2000)
                        account(preview)
                        lines.appendLine(preview)
                    }
                }
            }
        } catch (_: java.io.IOException) { return Hits(skipped = true) }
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
        if (matchers.isNotEmpty()) {
            val relative = if (base == ".") path else path.removePrefix("$base/")
            val candidate = Paths.get(if ('/' in glob) relative else relative.substringAfterLast('/'))
            if (matchers.none { it.matches(candidate) }) return
        }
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
        stack.push(dir to entries.iterator())
        while (stack.isNotEmpty()) {
            active()
            val (parent, iterator) = stack.peek()
            if (!iterator.hasNext()) {
                stack.pop()
                continue
            }
            if (++visited > 5000) {
                limited = true
                return
            }
            val entry = iterator.next()
            val name = entry.removeSuffix("/")
            if (!validPathPart(name) || name in vcs) continue
            val path = if (parent == ".") name else "$parent/$name"
            if (entry.endsWith("/")) stack.push(path to root.listFolder(path).iterator()) else inspect(path)
        }
    }
    try {
        if (base.split('/').none { it in vcs }) {
            val entries = try { root.listFolder(base) } catch (error: Exception) {
                if (!grep || base == "." || !root.exists(base)) throw error
                null
            }
            if (entries == null) inspect(base) else visit(base, entries)
        }
        while (pending.isNotEmpty()) collect()
        if (pending.isNotEmpty()) limited = true
    } finally {
        pool.shutdownNow()
    }
    if (!grep) {
        globPaths.sortWith(compareBy({ it.first }, { it.second }))
        globPaths.forEach { output.appendLine(it.second) }
    }
    if (limited) output.appendLine("[Results limited. Narrow the search path.]")
    if (skipped > 0) output.appendLine("[Skipped $skipped unreadable files.]")
    val body = output.toString().trimEnd()
    if (!grep) return body.ifEmpty { "No files found" }
    if (matches == 0) return if (body.isEmpty()) "No matches found" else "Search incomplete.\n$body"
    val noun = if (matches == 1) "match" else "matches"
    return "Found $matches $noun\n\n$body"
}
