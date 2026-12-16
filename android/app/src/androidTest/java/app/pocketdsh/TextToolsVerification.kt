package app.pocketdsh

import java.io.File
import org.json.JSONObject

internal fun verifyTextTools(cache: File) {
    val directory = File(cache, "tools").apply { check(mkdir()) }
    val root = LocalHomeStorage(directory)
    val tools = TextTools(root, null) {}
    val changed = mutableListOf<String>()
    fun call(name: String, vararg fields: Pair<String, Any>): String =
        tools.call(name, JSONObject(mapOf(*fields)), {}, { path, _, _ -> changed.add(path) })
    fun read(path: String) = call("read", "file_path" to path)
    fun patch(text: String) = call("apply_patch", "input" to "*** Begin Patch\n$text\n*** End Patch")
    fun rejected(reason: String, action: () -> Unit) {
        val error = runCatching(action).exceptionOrNull()
        check(error?.message?.contains(reason) == true) { "Expected $reason, got $error" }
    }
    check(tools.declarations(true).size == 6 && tools.declarations(false).size == 6)
    val file = File(directory, "a.txt").apply { writeText("one\ntwo\ntwo\n") }
    rejected("FS_NOT_READ") { call("write", "file_path" to "a.txt", "content" to "wrong") }
    val page = call("read", "file_path" to "a.txt", "offset" to 2, "limit" to 1)
    check(page.contains("2: two") && page.contains("offset=3") && !page.contains("1: one"))
    file.appendText("three\n")
    rejected("FS_CHANGED") { call("write", "file_path" to "a.txt", "content" to "wrong") }
    read("a.txt")
    fun edit(all: Boolean) = call("edit", "file_path" to "a.txt", "old_string" to "two",
        "new_string" to "2", "replace_all" to all)
    rejected("FS_MULTIPLE_MATCHES") { edit(false) }
    edit(true)
    check(file.readText() == "one\n2\n2\nthree\n")
    rejected("PATCH_INVALID") { patch("*** Add File: b.txt\n+hello\n*** Update File: a.txt\n@@\n-missing\n+changed") }
    check(!File(directory, "b.txt").exists())
    changed.clear()
    patch("*** Add File: b.txt\n+hello\n*** Update File: a.txt\n@@\n-one\n+first\n@@\n-three\n+last\n*** End of File")
    check(changed == listOf("b.txt", "a.txt") && file.readText() == "first\n2\n2\nlast\n")
    patch("*** Update File: a.txt\n*** Move to: c.txt\n*** Delete File: b.txt")
    check(!file.exists() && !File(directory, "b.txt").exists())
    root.createFolder("src")
    call("write", "file_path" to "src/test.kt", "content" to "val answer = 42")
    check(call("glob", "pattern" to "src/**/*.kt") == "src/test.kt")
    check(call("glob", "pattern" to "**/*.{kt,txt}").lines().toSet() == setOf("c.txt", "src/test.kt"))
    check(call("grep", "pattern" to "answer = [0-9]+", "include" to "*.kt").contains("src/test.kt\nLine 1:"))
    check(call("grep", "pattern" to "last", "path" to "c.txt").contains("c.txt\nLine 4:"))
    val sentence = "Metadata 对象会在解析过程中被填充。提前设置文件名可以帮助解析器做更准确的判断。"
    check(call("grep", "pattern" to sentence) == "No matches found")
    val nativeArgs = JSONObject().put("pattern", sentence)
    if (NativeSearch.run(root, ".", false, nativeArgs) != null) {
        val ignore = File(directory, ".ignore").apply { writeText("excluded.md\n") }
        val excluded = File(directory, "excluded.md").apply { writeText(sentence) }
        val hidden = File(directory, ".hidden.md").apply { writeText(sentence) }
        fun nativeGlob(pattern: String, base: String = ".") = checkNotNull(
            NativeSearch.run(root, base, false, JSONObject().put("pattern", pattern), glob = true))
        check(excluded.setLastModified(hidden.lastModified() - 60_000))
        check(nativeGlob("**/*.md") == "excluded.md\n.hidden.md")
        val fallback = object : WorkspaceStorage by root {}
        check(searchFiles(fallback, ".", false, "glob", JSONObject().put("pattern", "*.md"), {}) ==
            "excluded.md\n.hidden.md")
        check(nativeGlob("src/*.kt") == "src/test.kt")
        check(nativeGlob("*.kt", "src") == "src/test.kt")
        val sample = File(directory, "sample").apply { check(mkdir()) }
        val metadata = File(sample, ".jj").apply { check(mkdir()) }
        File(metadata, "skip.txt").writeText("ignored")
        repeat(105) { File(sample, "$it.txt").writeText("match\nmatch\nmatch") }
        val page = nativeGlob("**/*.txt", "sample")
        check(page.substringBefore("\n\n").lines().size == 100 && page.contains("Showing 100 of 105 paths"))
        check(searchFiles(fallback, "sample", false, "glob", JSONObject().put("pattern", "*.txt"), {})
            .contains("Showing 100 of 105 paths"))
        val many = checkNotNull(NativeSearch.run(root, "sample", false, JSONObject().put("pattern", "match")))
        check(many.startsWith("Found 250 matches") && many.lines().count { it.startsWith("Line ") } == 250)
        check(sample.deleteRecursively())
        check(NativeSearch.run(root, ".", false, nativeArgs) == "No matches found")
        check(NativeSearch.run(root, "excluded.md", true, nativeArgs)
            ?.contains("~/.dsh/excluded.md\nLine 1: $sentence") == true)
        check(ignore.delete() && excluded.delete() && hidden.delete())
    } else {
        check(!java.lang.Boolean.getBoolean("pdsh.requireNative")) { "JNI search unavailable" }
    }
    val note = File(directory, "012.md")
    note.writeText("intro\n$sentence")
    check(call("grep", "pattern" to sentence).contains("012.md\nLine 2: $sentence"))
    val opens = java.util.concurrent.atomic.AtomicInteger()
    val counted = object : WorkspaceStorage by root {
        override fun open(path: String): java.io.InputStream {
            opens.incrementAndGet()
            return root.open(path)
        }
    }
    check(searchFiles(counted, "012.md", false, "grep", JSONObject().put("pattern", sentence), {})
        .contains("Line 2: $sentence"))
    check(opens.get() == 1)
    note.writeText("x".repeat(65534) + sentence)
    check(call("grep", "pattern" to sentence).contains("012.md"))
    repeat(24) { index -> File(directory, "note-$index.txt").writeText("first\n$sentence") }
    val parallel = call("grep", "pattern" to sentence)
    check(parallel.startsWith("Found 25 matches") && parallel.indexOf("note-1.txt") < parallel.indexOf("note-2.txt"))
    repeat(24) { index -> check(File(directory, "note-$index.txt").delete()) }
    note.writeText("different")
    check(call("grep", "pattern" to sentence) == "No matches found")
    val slow = object : WorkspaceStorage by root {
        override fun listFolder(path: String): List<String> {
            Thread.sleep(5000)
            return emptyList()
        }
    }
    rejected("SEARCH_TIMEOUT") {
        searchFiles(slow, ".", false, "grep", JSONObject().put("pattern", sentence), {}, 50)
    }
    val polls = java.util.concurrent.atomic.AtomicInteger()
    rejected("stop search") {
        searchFiles(slow, ".", false, "grep", JSONObject().put("pattern", sentence), {
            if (polls.incrementAndGet() > 2) error("stop search")
        })
    }
    check(runCatching { read("../outside") }.isFailure)
    File(directory, "large.txt").writeText("0123456789\n".repeat(30000))
    check(call("read", "file_path" to "large.txt", "offset" to 30000).contains("30000: 0123456789"))
}
