package app.pocketdsh

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Forces the stream path, even on devices that also grant file access. */
internal fun verifyProviderSearch(cache: File) {
    val dir = File(cache, "provider-" + UUID.randomUUID()).apply { check(mkdir()) }
    val local = LocalHomeStorage(dir)
    val provider = object : WorkspaceStorage by local {}
    fun write(path: String, text: String) {
        File(dir, path).apply { parentFile!!.mkdirs(); writeText(text) }
    }
    fun grep(storage: WorkspaceStorage, pattern: String, base: String = ".", include: String? = null, ms: Long = 5000) =
        searchFiles(storage, base, false, "grep", JSONObject().put("pattern", pattern).put("include", include), {}, ms)
    try {
        write("sub/.ignore", "ignored.md\n")
        write(".ignore", "sub/drop.*\n")
        write(".rgignore", "!sub/drop.keep\n")
        write(".git/info/exclude", "*.bak\n")
        write(".gitignore", "sub/git.log\n")
        write("sub/ignored.md", "value")
        write("sub/drop.txt", "value")
        write("sub/sample.bak", "value")
        write("sub/git.log", "value")
        write("sub/.hidden", "value")
        write("sub/drop.keep", "value")
        write("sub/code.txt", "first\nvalue  \r\n")
        write("sub/no.bin", "\u0000value")
        val response = grep(provider, "value", "sub")
        check(response.startsWith("Found 2 matches") && "sub/code.txt\nLine 2: value  " in response &&
            "sub/drop.keep" in response) { response }
        check(grep(provider, "value", "sub/ignored.md").startsWith("Found 1 match"))
        check(grep(provider, "(?i)^VAL\\w+", "sub", "**/*.{txt,md}").startsWith("Found 3 matches"))
        val files = searchFiles(provider, ".", false, "glob", JSONObject().put("pattern", "sub/**"), {})
        check("sub/.hidden" in files && "sub/ignored.md" in files && ".git/info" !in files) { files }
        for (bad in listOf("!*.md", "  ", "*.md,*.txt")) {
            check((runCatching { grep(provider, "value", include = bad) }.exceptionOrNull() as? SearchFailure)?.code == "INVALID_ARGS")
        }
        check((runCatching { grep(provider, "[") }.exceptionOrNull() as? SearchFailure)?.code == "SEARCH_INVALID_PATTERN")
        write("long.txt", "🚀".repeat(501))
        check(grep(provider, "🚀", "long.txt").endsWith("🚀".repeat(500) + " (line truncated)"))
        val unreadable = object : WorkspaceStorage by provider {
            override fun open(path: String): InputStream =
                if (path.endsWith("code.txt")) throw IOException("Unavailable fixture") else provider.open(path)
        }
        val partial = grep(unreadable, "value", "sub")
        check(partial.startsWith("Found 1 match") && partial.endsWith(INCOMPLETE_SEARCH)) { partial }
        check((runCatching { grep(unreadable, "missing", "sub") }.exceptionOrNull() as? SearchFailure)?.code == "SEARCH_FAILED")

        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val blocked = object : WorkspaceStorage by provider {
            override fun open(path: String): InputStream = object : InputStream() {
                override fun read(): Int {
                    opened.countDown()
                    val end = System.nanoTime() + 5_000_000_000L
                    while (System.nanoTime() < end) {
                        try {
                            if (closed.await(100, TimeUnit.MILLISECONDS)) return -1
                        } catch (_: InterruptedException) {
                            // A remote provider can ignore Java thread interruption.
                        }
                    }
                    error("Stream did not close")
                }
                override fun close() = closed.countDown()
            }
        }
        val aborted = runCatching { grep(blocked, "value", "sub/code.txt", ms = 400) }.exceptionOrNull()
        check(aborted is ToolTimeoutError && opened.count == 0L && closed.await(2, TimeUnit.SECONDS)) { "$aborted" }
        check(grep(provider, "value", "sub/code.txt").startsWith("Found 1 match"))
    } finally {
        dir.deleteRecursively()
    }
}
