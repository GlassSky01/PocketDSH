package app.pocketdsh

import java.io.File
import org.json.JSONObject

internal fun verifyTextTools(cache: File) {
    verifyProviderSearch(cache)
    val directory = File(cache, "tools").apply { check(mkdir()) }
    val root = LocalHomeStorage(directory)
    val recovery = File(cache, "test-transactions")
    val tools = TextTools(root, null, recovery) {}
    val changed = mutableListOf<String>()
    fun call(name: String, vararg fields: Pair<String, Any>): String =
        tools.call(name, JSONObject(mapOf(*fields)), {}, { path, _, _ -> changed.add(path) })
    fun read(path: String) = call("read", "file_path" to path)
    fun patch(text: String) = call("apply_patch", "input" to "*** Begin Patch\n$text\n*** End Patch")
    fun rejected(reason: String, action: () -> Unit) {
        val error = runCatching(action).exceptionOrNull()
        check(error?.message?.contains(reason) == true) { "Expected $reason, got $error" }
    }
    check(tools.declarations(true).size == 8 && tools.declarations(false).size == 8)
    check(tools.declarations(true, false).map { it.getJSONObject("function").getString("name") }.toSet() ==
        setOf("read", "read_binary", "glob", "grep"))
    val binary = File(directory, "test.bin").apply { writeBytes(byteArrayOf(-1, 0, 3, 5, 6)) }
    val raw = "file_path" to binary.name
    rejected("FS_NOT_READ") { call("write_binary", raw, "data" to "") }
    rejected("INVALID_ARGUMENT") { call("read_binary", raw, "offset" to 0.1) }
    rejected("INVALID_ARGUMENT") { call("read_binary", raw, "limit" to -1) }
    rejected("INVALID_ARGUMENT") { call("read_binary", raw, "limit" to 4097) }
    rejected("INVALID_ARGUMENT") { call("read_binary", raw, "offset" to 6) }
    val binaryWindow = JSONObject(call("read_binary", raw, "limit" to 2, "offset" to 1))
    check(binaryWindow.getString("data") == "AAM=" && binaryWindow.getInt("nextOffset") == 3)
    check(binaryWindow.getInt("size") == 5 && binaryWindow.getString("sha256") == WorkspaceTransaction.digest(binary.readBytes()).gitHex())
    binary.writeBytes(byteArrayOf(-1, 0, 3, 5, 7))
    rejected("FS_CHANGED") { call("write_binary", raw, "data" to "") }
    val metadata = JSONObject(call("read_binary", raw, "limit" to 0))
    check(metadata.getString("data").isEmpty() && metadata.isNull("nextOffset") && metadata.getInt("length") == 0)
    rejected("INVALID_ARGUMENT") { call("write_binary", raw, "data" to "!!") }
    rejected("INVALID_ARGUMENT") { call("write_binary", raw, "data" to "Cg==", "offset" to 8) }
    call("write_binary", raw, "data" to "Cg==", "offset" to 2)
    call("write_binary", raw, "data" to "AA==", "offset" to 5)
    check(binary.readBytes().contentEquals(byteArrayOf(-1, 0, 10, 5, 7, 0)))
    call("write_binary", raw, "data" to "")
    check(binary.isFile && binary.length() == 0L)
    check(changed == listOf(binary.name, binary.name, binary.name))
    check(binary.delete())
    rejected("FS_CHANGED") { call("write_binary", raw, "data" to "") }
    rejected("FS_NOT_FOUND") { call("read_binary", raw) }
    binary.writeBytes(byteArrayOf(1))
    rejected("FS_CHANGED") { call("write_binary", raw, "data" to "") }
    check(binary.delete())
    changed.clear()
    val file = File(directory, "a.txt").apply { writeText("one\ntwo\ntwo\n") }
    rejected("FS_NOT_READ") { call("write", "file_path" to "a.txt", "content" to "wrong") }
    val page = call("read", "file_path" to "a.txt", "offset" to 2, "limit" to 1)
    check(page.contains("2: two") && page.contains("offset=3") && !page.contains("1: one"))
    file.appendText("three\n")
    rejected("FS_CHANGED") { call("write", "file_path" to "a.txt", "content" to "wrong") }
    read("a.txt")
    fun edit(all: Boolean) = call("edit", "file_path" to "a.txt", "old_string" to "two",
        "new_string" to "2", "replace_all" to all)
    rejected("FS_AMBIGUOUS_EDIT") { edit(false) }
    edit(true)
    check(file.readText() == "one\n2\n2\nthree\n")
    rejected("FS_PATCH_MISMATCH") { patch("*** Add File: b.txt\n+hello\n*** Update File: a.txt\n@@\n-missing\n+changed") }
    check(!File(directory, "b.txt").exists())
    changed.clear()
    patch("*** Add File: b.txt\n+hello\n*** Update File: a.txt\n@@\n-one\n+first\n@@\n-three\n+last\n*** End of File")
    check(changed == listOf("b.txt", "a.txt") && file.readText() == "first\n2\n2\nlast\n")
    patch("*** Update File: a.txt\n*** Move to: c.txt\n@@\n first\n*** Delete File: b.txt")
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
        val saved = WorkspaceToolOutputs(File(cache, "search-results"), null)
        fun verifySaved(tool: String, full: String): String {
            val preview = saved.search(tool, full, "sample", false)
            val ref = checkNotNull(preview.ref)
            check(preview.inline(full).contains(ref))
            var offset = 0
            val recovered = StringBuilder()
            while (true) {
                val result = JSONObject(saved.read(JSONObject().put("reference", ref).put("offset", offset.toString())))
                recovered.append(result.getString("text"))
                if (result.isNull("nextOffset")) break
                offset = result.getInt("nextOffset")
            }
            check(recovered.toString() == full)
            return preview.text
        }
        check(page.lines().size == 105)
        check(verifySaved("glob", page).contains("Showing 100 of 105 paths"))
        val sampled = saved.search("glob", page + "\nother/new.txt", ".", true)
        check(sampled.text.contains("other/new.txt"))
        val fallbackPage = searchFiles(fallback, "sample", false, "glob", JSONObject().put("pattern", "*.txt"), {})
        check(verifySaved("glob", fallbackPage).contains("Showing 100 of 105 paths"))
        val many = checkNotNull(NativeSearch.run(root, "sample", false, JSONObject().put("pattern", "match")))
        check(many.startsWith("Found 315 matches") && many.lines().count { it.startsWith("Line ") } == 315)
        val shown = verifySaved("grep", many)
        check(shown.startsWith("Found 250 of 315 matches") && shown.lines().count { it.startsWith("Line ") } == 250)
        val nested = File(sample, "deep").apply { check(mkdir()) }
        File(sample, ".ignore").writeText("deep/ignored.txt\n")
        File(nested, "ignored.txt").writeText(sentence)
        val deep = File(nested, "x/".repeat(16) + "found.txt")
        check(deep.parentFile!!.mkdirs())
        deep.writeText(sentence)
        val result = checkNotNull(NativeSearch.run(root, "sample/deep", false, nativeArgs))
        check(result.contains("found.txt") && !result.contains("ignored.txt")) { result }
        check(read(deep.relativeTo(directory).invariantSeparatorsPath).contains(sentence))
        val large = File(sample, "large.txt")
        large.writeText(("测试😀".repeat(80) + "\n").repeat(300))
        val largeArgs = JSONObject().put("pattern", "测试")
        val largeFull = searchFiles(fallback, "sample/large.txt", false, "grep", largeArgs, {})
        check(largeFull.startsWith("Found 300 matches"))
        verifySaved("grep", largeFull)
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
    fun turn(id: String, parent: String = "", session: String = "one", storage: WorkspaceStorage = root) =
        TextTools(storage, null, recovery, observation = JSONObject().put("session", session).put("reply", id)
            .put("parent", parent)) {}
    fun TextTools.invokeTool(name: String, path: String, content: String? = null) =
        call(name, JSONObject().put("file_path", path).put("content", content), {}, { _, _, _ -> })
    val tracked = File(directory, "tracked.txt").apply { writeText("before") }
    turn("first").invokeTool("read", tracked.name)
    rejected("FS_NOT_READ") { turn("second", "first", "other").invokeTool("write", tracked.name, "bad") }
    rejected("FS_NOT_READ") { turn("sibling").invokeTool("write", tracked.name, "bad") }
    val alternate = File(cache, "alternate").apply { mkdirs() }
    File(alternate, tracked.name).writeText("before")
    rejected("FS_NOT_READ") {
        turn("second", "first", storage = LocalHomeStorage(alternate)).invokeTool("write", tracked.name, "bad")
    }
    turn("second", "first").invokeTool("write", tracked.name, "after")
    rejected("FS_CHANGED") { turn("fork", "first").invokeTool("write", tracked.name, "bad") }
    turn("third", "second").invokeTool("write", tracked.name, "updated")
    tracked.writeText("external")
    val fourth = turn("fourth", "third")
    rejected("FS_CHANGED") { fourth.invokeTool("write", tracked.name, "bad") }
    check(tracked.readText() == "external")
    fourth.invokeTool("read", tracked.name)
    turn("fifth", "fourth").invokeTool("write", tracked.name, "fresh")
    check(tracked.delete())
    val sixth = turn("sixth", "fifth")
    rejected("FS_CHANGED") { sixth.invokeTool("write", tracked.name, "bad") }
    rejected("FS_NOT_FOUND") { sixth.invokeTool("read", tracked.name) }
    turn("seventh", "sixth").invokeTool("write", tracked.name, "recreated")
    check(tracked.readText() == "recreated")
    turn("eighth", "seventh").call("edit", JSONObject().put("file_path", tracked.name)
        .put("old_string", "recreated").put("new_string", "edited"), {}, { _, _, _ -> })
    turn("ninth", "eighth").call("apply_patch", JSONObject().put("input",
        "*** Begin Patch\n*** Update File: tracked.txt\n@@\n-edited\n+patched\n*** End Patch"), {}, { _, _, _ -> })
    check(tracked.readText() == "patched\n")
    fun apply(before: String, changes: String): String = checkNotNull(planPatch(
        "*** Begin Patch\n*** Update File: item\n$changes\n*** End Patch") { before }.single().changes.single().after)
    check(apply("  x\nx\nx", "@@\n-x\n+y") == "  x\ny\nx\n")
    check(apply("  x\nx  \n", "-x\n+y") == "  x\ny\n")
    check(apply("  x  \r\nend", "@@\n-x\n+y") == "y\r\nend\r\n")
    check(apply("“title”\na—b\u00a0c", "@@ \"title\"\n-a-b c\n+ok") == "“title”\nok\n")
    check(apply("x\nx", "@@\n-x\n+y\n*** End of File") == "x\ny\n")
    check(apply("x", "@@\n-x\n+y\n ") == "y\n")
    check(apply("x\n\n", "@@\n+y\n@@\n+z") == "x\ny\nz\n")
    check(apply("only", "@@\n-only") == "")
    rejected("patch line 3 (context)") { apply("x", "@@ missing\n-x\n+y") }
    rejected("PATCH_SYNTAX") { apply("x", "*** Move to: other") }
    var reads = 0
    val syntax = runCatching {
        planPatch("\n*** Begin Patch\n*** Delete File: a\n*** Add File: x\nwrong\n*** End Patch") { reads++; null }
    }.exceptionOrNull() as PatchFailure
    check(reads == 0 && syntax.code == "PATCH_SYNTAX" && syntax.diagnostics.getJSONObject(0).getInt("patchLine") == 5)
    check(planPatch("<<'EOF'\n*** Begin Patch\n*** Update File: item\n-x\n+y\n*** End Patch\nEOF") {
        "x"
    }.single().changes.single().after == "y\n")
    val sequence = patch("*** Add File: chain.txt\n+hello\n*** Update File: ./chain.txt\n@@\n-hello\n+world\n" +
        "*** Update File: chain.txt\n@@\n-world\n+finished")
    check(sequence.lines().drop(1) == listOf("A chain.txt", "M chain.txt", "M chain.txt"))
    val chain = File(directory, "chain.txt")
    check(chain.readText() == "finished\n")
    val failure = runCatching {
        patch("*** Add File: untouched.txt\n+new\n*** Update File: chain.txt\n@@\n-absent\n+bad\n" +
            "*** Delete File: missing.txt\n*** Update File: chain.txt\n@@\n-finished\n+ok")
    }.exceptionOrNull() as PatchFailure
    val problems = failure.message.orEmpty()
    check(failure.diagnostics.getJSONObject(0).getInt("hunkLine") == 5)
    check(failure.diagnostics.getJSONObject(0).getString("stage") == "oldLines")
    check(failure.diagnostics.getJSONObject(1).getString("code") == "FS_NOT_FOUND")
    check("2 problems" in problems && "operation 2" in problems && "operation 3" in problems &&
        "operation 4" !in problems && "FS_PATCH_MISMATCH" in problems && "missing.txt" in problems) { problems }
    check(!File(directory, "untouched.txt").exists() && chain.readText() == "finished\n")
    patch("*** Delete File: chain.txt\n*** Add File: chain.txt\n+again")
    check(chain.readText() == "again\n")
    val broken = object : WorkspaceStorage by root {
        override fun deleteFile(path: String) {
            if (path == "chain.txt") error("fixture deletion failed")
            root.deleteFile(path)
        }
    }
    val mover = TextTools(broken, null, recovery) {}
    mover.invokeTool("read", "chain.txt")
    val committed = mutableListOf<String>()
    val report = runCatching {
        mover.call("apply_patch", JSONObject().put("input",
            "*** Begin Patch\n*** Add File: done.txt\n+done\n*** Update File: chain.txt\n*** Move to: moved.txt\n" +
            "@@\n again\n*** Add File: skipped.txt\n+later\n*** End Patch"), {}, { path, _, _ -> committed.add(path) })
    }.exceptionOrNull() as PatchFailure
    check(report.diagnostics.getJSONObject(0).getString("status") == "rolled_back")
    check(report.diagnostics.getJSONObject(1).getString("status") == "failed")
    check(report.diagnostics.getJSONObject(2).getString("status") == "skipped")
    check("No patch changes retained" in report.message.orEmpty())
    check(committed.isEmpty() && chain.readText() == "again\n" &&
        listOf("done.txt", "moved.txt", "skipped.txt").none { File(directory, it).exists() })
    val window = File(directory, "window.txt")
    window.writeText("")
    check(read(window.name).contains("<content>\n(End of file - total 0 lines)"))
    rejected("FS_NOT_FOUND") { call("read", "file_path" to window.name, "offset" to 2) }
    rejected("INVALID_ARGUMENT") { call("read", "file_path" to window.name, "limit" to 2001) }
    window.writeText("\uFEFFone\r\ntwo\rthree\n\n")
    check(read(window.name).contains("1: one\n2: two\rthree\n3: \n\n(End of file - total 3 lines)"))
    window.writeText("x".repeat(8191) + "\r\nnext\n" + "a".repeat(2000) + "\r\n")
    val across = read(window.name)
    check(across.contains("... (line truncated to 2000 chars)\n2: next\n3: " + "a".repeat(2000) + "\n\n("))
    window.writeText(("中".repeat(2000) + "\n").repeat(9))
    check(read(window.name).contains("(Output capped. Showing lines 1-8. Use offset=9 to continue.)"))
    window.writeText(("a".repeat(1999) + "\n").repeat(25) + "b".repeat(1200) + "\nextra")
    check(read(window.name).contains("Showing lines 1-26. Use offset=27"))
    window.writeBytes(byteArrayOf(0, 1))
    rejected("FS_NOT_TEXT") { read(window.name) }
    window.writeText("first\n" + "x".repeat(90_000) + "\u0000tail")
    rejected("read_binary") { call("read", "file_path" to window.name, "limit" to 1) }
    val trailing = JSONObject(call("read_binary", "file_path" to window.name, "offset" to 90_006, "limit" to 1))
    check(trailing.getString("data") == "AA==")
    window.writeBytes(byteArrayOf(0xc3.toByte()))
    rejected("FS_NOT_TEXT") { read(window.name) }
    window.bufferedWriter().use { writer ->
        val chunk = "x".repeat(8192)
        repeat(1024) { writer.write(chunk) }
        writer.write("\nlast")
    }
    check(call("read", "file_path" to window.name, "offset" to 2).contains("2: last"))
    var checks = 0
    rejected("read cancelled") {
        TextTools(root, null, recovery) { if (++checks == 5) error("read cancelled") }.invokeTool("read", window.name)
    }
    rejected("PATCH_CONFLICT") { patch("*** Add File: conflict\n+x\n*** Add File: conflict/child\n+y") }
    rejected("PATCH_CONFLICT") { patch("*** Add File: conflict/child\n+y\n*** Add File: conflict\n+x") }
    check(!File(directory, "conflict").exists())
    val nestedFile = File(directory, "new/folder/crlf.txt")
    call("write", "file_path" to "new/folder/crlf.txt", "content" to "one\r\ntwo\r\nthree")
    call("edit", "file_path" to "new/folder/crlf.txt", "old_string" to "one\ntwo", "new_string" to "a\nb")
    check(nestedFile.readText() == "a\r\nb\r\nthree")
    rejected("FS_EDIT_NOT_FOUND") {
        call("edit", "file_path" to "new/folder/crlf.txt", "old_string" to "absent", "new_string" to "x")
    }
    val slow = object : WorkspaceStorage by root {
        override fun listFolder(path: String): List<String> {
            Thread.sleep(5000)
            return emptyList()
        }
    }
    rejected("tool call timed out after 50ms") {
        searchFiles(slow, ".", false, "grep", JSONObject().put("pattern", sentence), {}, 50)
    }
    // Simulate a provider that ignores interrupts until the underlying I/O finishes.
    val release = java.util.concurrent.CountDownLatch(1)
    val stopped = java.util.concurrent.CountDownLatch(1)
    val stuck = object : WorkspaceStorage by root {
        override fun listFolder(path: String): List<String> {
            try {
                while (true) {
                    try {
                        if (release.await(3, java.util.concurrent.TimeUnit.SECONDS)) break
                        error("Provider not released")
                    } catch (_: InterruptedException) {
                        // SAF providers may finish the current operation despite cancellation.
                    }
                }
                return emptyList()
            } finally {
                stopped.countDown()
            }
        }
    }
    try {
        val failure = runCatching {
            searchFiles(stuck, ".", false, "glob", JSONObject().put("pattern", "*"), {}, 150)
        }.exceptionOrNull()
        check(failure is ToolTimeoutError && failure.code == "TOOL_TIMEOUT" && failure.budgetMs == 150L)
        check(boundedSearch({}, 1000) { "next search" } == "next search")
    } finally {
        release.countDown()
    }
    check(stopped.await(2, java.util.concurrent.TimeUnit.SECONDS))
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
