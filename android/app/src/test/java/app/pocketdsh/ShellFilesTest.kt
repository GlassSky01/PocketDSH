package app.pocketdsh

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShellFilesTest {
    @get:Rule val folder = TemporaryFolder()

    private val cache get() = File(folder.root, "journals")
    private val dir by lazy { folder.newFolder("repo") }
    private val root by lazy { LocalHomeStorage(dir) }
    private val source get() = File(dir, "in")
    private val target get() = File(dir, "out")
    private val changes = mutableListOf<String>()

    private fun files(storage: WorkspaceStorage, active: () -> Unit = {}) =
        ShellFiles(storage, null, ShellState(), true, active, { _, _ -> },
            { path, _, _ -> changes.add(path) }, cache)

    @Test fun fileOperationsPreserveArbitraryBytesOutsideTheTextBudget() {
        val content = ByteArray(400_000) { it.toByte() }
        source.writeBytes(content)
        target.writeBytes(byteArrayOf(-1, 0, 3))
        val broker = files(root)
        broker.modify("cp", listOf("in", "out"))
        assertArrayEquals(content, target.readBytes())
        broker.modify("mv", listOf("out", "next"))
        assertFalse(target.exists())
        assertArrayEquals(content, File(dir, "next").readBytes())
        broker.modify("rm", listOf("next"))
        assertFalse(File(dir, "next").exists())
        assertArrayEquals(content, source.readBytes())
        assertEquals(listOf("out", "next", "out", "next"), changes)
    }

    @Test fun catAndStreamRedirectsAreBinarySafeAndCheckForLateWrites() {
        val data = ByteArray(210_000) { it.toByte() }
        val tail = byteArrayOf(0, -1, -64, 10)
        source.writeBytes(data)
        target.writeBytes(byteArrayOf(1, 0))
        fun run(command: String, stream: (() -> FilterResult)? = null) =
            WorkspaceShell(command, root, null, stream = { _, _, _ -> checkNotNull(stream).invoke() })
                .execute(true, cache, {}, { _, _ -> error("Expected raw bytes") }) { path, _, _ -> changes.add(path) }
        assertFalse(run("cat in > out").isError)
        assertArrayEquals(data, target.readBytes())
        assertFalse(run("cat in in >> out").isError)
        assertArrayEquals(data + data + data, target.readBytes())
        val redirected = run("head -n 1 in >> out") { FilterResult(0, tail, "[stderr]\nwarning\n") }
        assertFalse(redirected.isError)
        assertTrue(redirected.content.contains("warning"))
        assertArrayEquals(data + data + data + tail, target.readBytes())
        assertTrue(run("head -n 1 in > out") { FilterResult(1, "failed") }.isError)
        assertArrayEquals(data + data + data + tail, target.readBytes())
        assertThrows(IllegalStateException::class.java) {
            run("head -n 1 in > out") {
                target.writeBytes(tail)
                FilterResult(0, byteArrayOf(1))
            }
        }
        assertArrayEquals(tail, target.readBytes())
        assertEquals(listOf("out", "out", "out"), changes)
    }

    @Test fun pipelineSeparatesDiagnosticsAndOnlyDecodesDisplayedOutput() {
        assertEquals("ok\n[stderr]\nwarning\n", FilterResult(0, "ok\n".toByteArray(), "[stderr]\nwarning\n").text)
        for (invalid in listOf(byteArrayOf(0), byteArrayOf(-1), byteArrayOf(-64, 10))) {
            val result = FilterResult(0, invalid)
            assertArrayEquals(invalid, result.raw)
            assertTrue(assertThrows(IllegalArgumentException::class.java) { result.text }.message!!.contains("read_binary"))
        }
    }

    @Test fun failedMoveRestoresExistingOrMissingDestination() {
        for (initial in listOf(null, "old contents")) {
            source.writeText("move me")
            if (initial != null) target.writeText(initial)
            val storage = object : WorkspaceStorage by root {
                override fun deleteFile(path: String) {
                    if (path == "in") error("delete denied")
                    root.deleteFile(path)
                }
            }
            assertThrows(IllegalStateException::class.java) {
                files(storage).modify("mv", listOf("in", "out"))
            }
            assertEquals(initial, target.takeIf { it.exists() }?.readText())
            assertEquals("move me", source.readText())
            assertTrue(changes.isEmpty() && cache.listFiles().isNullOrEmpty())
        }
    }

    @Test fun cancellationDuringMoveDoesNotPublishHalfAChange() {
        source.writeText("move me")
        assertThrows(IllegalStateException::class.java) {
            files(root) { if (target.exists()) error("cancelled") }.modify("mv", listOf("in", "out"))
        }
        assertFalse(target.exists())
        assertEquals("move me", source.readText())
        assertTrue(changes.isEmpty() && cache.listFiles().isNullOrEmpty())
    }

    @Test fun mkdirParentsRemovesOnlyFoldersItCreatedOnFailure() {
        val existing = File(dir, "existing").apply { mkdir() }
        val storage = object : WorkspaceStorage by root {
            override fun createFolder(path: String): String {
                if (path.endsWith("end")) error("create denied")
                return root.createFolder(path)
            }
        }
        assertThrows(IllegalStateException::class.java) {
            files(storage).modify("mkdir", listOf("-p", "existing/new/end"))
        }
        assertTrue(existing.isDirectory && existing.listFiles()!!.isEmpty())
        assertTrue(cache.listFiles().isNullOrEmpty())
    }

    @Test fun moveReportsBothChangesOnlyOnSuccess() {
        source.writeText("内容")
        val broker = files(root)
        broker.modify("mv", listOf("in", "out"))
        assertFalse(source.exists())
        assertEquals("内容", target.readText())
        assertEquals(listOf("out", "in"), changes)
        assertTrue(cache.listFiles().isNullOrEmpty())
    }

    @Test fun redirectChecksPriorContentAndCombinedByteLength() {
        target.writeText("original")
        val broker = files(root)
        val resolved = broker.resolve("out")
        val original = broker.prior(resolved)
        target.writeText("external")
        assertThrows(IllegalStateException::class.java) { broker.save(resolved, original, "replace") }
        assertThrows(IllegalArgumentException::class.java) { broker.save(resolved, "external", "中".repeat(50_000)) }
        assertEquals("external", target.readText())
        assertTrue(changes.isEmpty() && cache.listFiles().isNullOrEmpty())
    }
}
