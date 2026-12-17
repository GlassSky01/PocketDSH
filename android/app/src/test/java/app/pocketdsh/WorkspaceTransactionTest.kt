package app.pocketdsh

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import java.io.OutputStream

class WorkspaceTransactionTest {
    @get:Rule val folder = TemporaryFolder()

    private val cache get() = File(folder.root, "recovery")
    private val root by lazy { LocalHomeStorage(folder.newFolder("repo")) }
    private fun data(name: String) = root.open(name).use { it.readBytes().decodeToString() }
    private fun write(name: String, text: String) = root.write(name) { it.write(text.toByteArray()) }
    private fun batch(storage: WorkspaceStorage, active: () -> Unit = {}): WorkspaceTransaction {
        write("old", "first")
        write("removed", "restore me")
        return WorkspaceTransaction(cache, active).apply {
            fun path(name: String) = ShellPath(storage, name, name)
            put(path("old"), "first".toByteArray(), "replacement".toByteArray())
            put(path("removed"), "restore me".toByteArray(), null)
            parents(path("nested/child/item"))
            put(path("nested/child/item"), null, "added".toByteArray())
            put(path("last"), null, "last".toByteArray())
        }
    }

    private fun unchanged() {
        assertEquals("first", data("old"))
        assertEquals("restore me", data("removed"))
        assertTrue(!root.exists("last") && !root.exists("nested"))
        assertTrue(cache.listFiles().isNullOrEmpty())
    }

    @Test fun failedOrShortWriteRestoresAllPriorPaths() {
        for (fail in listOf(false, true)) {
            val storage = object : WorkspaceStorage by root {
                override fun write(path: String, writer: (OutputStream) -> Unit) {
                    if (path == "last") {
                        val output = java.io.ByteArrayOutputStream().also(writer)
                        root.write(path) { it.write(output.toByteArray(), 0, 1) }
                        if (fail) error("provider failed after creating file")
                    } else root.write(path, writer)
                }
            }
            val tx = batch(storage)
            assertThrows(IllegalStateException::class.java) { tx.commit() }
            assertTrue(tx.incomplete)
            assertEquals("l", data("last"))
            assertEquals("first", data("old"))
            assertEquals("restore me", data("removed"))
            assertTrue(!root.exists("nested"))
            assertThrows(IllegalStateException::class.java) { WorkspaceTransaction.recover(cache, root, null, true) }
            root.deleteFile("last")
            WorkspaceTransaction.recover(cache, root, null, true)
            unchanged()
        }
    }

    @Test fun failedWriteCannotReplaceAnInterveningExternalEdit() {
        for (fail in listOf(false, true)) {
            var firstWrite = true
            val storage = object : WorkspaceStorage by root {
                override fun write(path: String, writer: (OutputStream) -> Unit) {
                    root.write(path, writer)
                    if (path == "last" && firstWrite) {
                        firstWrite = false
                        root.write(path) { it.write("external".toByteArray()) }
                        if (fail) error("provider failed after someone else saved")
                    }
                }
            }
            val tx = batch(storage)
            assertThrows(IllegalStateException::class.java) { tx.commit() }
            assertTrue(tx.incomplete)
            assertEquals("external", data("last"))
            assertEquals("first", data("old"))
            assertTrue(cache.listFiles()!!.single().extension == "pending")
            assertThrows(IllegalStateException::class.java) { WorkspaceTransaction.recover(cache, root, null, true) }
            root.deleteFile("last")
            WorkspaceTransaction.recover(cache, root, null, true)
            unchanged()
        }
    }

    @Test fun failedDeletionCannotReplaceNewerContents() {
        val storage = object : WorkspaceStorage by root {
            override fun deleteFile(path: String) {
                root.write(path) { it.write("edited elsewhere".toByteArray()) }
                error("provider denied deletion")
            }
        }
        val tx = batch(storage)
        assertThrows(IllegalStateException::class.java) { tx.commit() }
        assertTrue(tx.incomplete)
        assertEquals("edited elsewhere", data("removed"))
        assertEquals("first", data("old"))
    }

    @Test fun failedOpenDoesNotClaimMatchingPrefixFromAnExternalWriter() {
        var fail = true
        val storage = object : WorkspaceStorage by root {
            override fun write(path: String, writer: (OutputStream) -> Unit) {
                if (!fail) return root.write(path, writer)
                fail = false
                root.write(path) { it.write("repl".toByteArray()) }
                error("provider refused to open destination")
            }
        }
        val tx = batch(storage)
        assertThrows(IllegalStateException::class.java) { tx.commit() }
        assertTrue(tx.incomplete)
        assertEquals("repl", data("old"))
    }

    @Test fun ambiguousShortWritesNeverOverwriteExternalEdits() {
        for (external in listOf("", "rep")) for (fail in listOf(false, true)) {
            val storage = object : WorkspaceStorage by root {
                override fun write(path: String, writer: (OutputStream) -> Unit) {
                    root.write(path, writer)
                    if (path != "old") return
                    this@WorkspaceTransactionTest.write(path, external)
                    if (fail) error("provider failed after another writer saved")
                }
            }
            val tx = batch(storage)
            assertThrows(IllegalStateException::class.java) { tx.commit() }
            assertTrue(tx.incomplete)
            assertEquals(external, data("old"))
            assertThrows(IllegalStateException::class.java) { WorkspaceTransaction.recover(cache, root, null, true) }
            WorkspaceTransaction.recover(cache, root, null, true) {
                assertEquals(WorkspaceTransaction.RecoveryReview("old", 5, false), it)
                true
            }
            assertEquals(external, data("old"))
            assertTrue(cache.listFiles()!!.isEmpty())
        }
    }

    @Test fun concurrentChangeOfEarlierEntryDuringLastWriteDoesNotCommitTheRest() {
        val storage = object : WorkspaceStorage by root {
            override fun write(path: String, writer: (OutputStream) -> Unit) {
                root.write(path, writer)
                if (path == "last") this@WorkspaceTransactionTest.write("old", "external")
            }
        }
        val tx = batch(storage)
        assertThrows(IllegalStateException::class.java) { tx.commit() }
        assertTrue(tx.incomplete)
        assertEquals("external", data("old"))
        assertEquals("restore me", data("removed"))
        assertTrue(!root.exists("last") && !root.exists("nested"))
    }

    @Test fun cancellationDuringLastProviderCallRollsBack() {
        assertThrows(IllegalStateException::class.java) {
            batch(root) { if (root.exists("last")) error("cancel") }.commit()
        }
        unchanged()
    }

    @Test fun cancellationRestoresAlreadySavedPaths() {
        assertThrows(IllegalStateException::class.java) {
            batch(root) { if (root.exists("nested/child/item")) error("cancel") }.commit()
        }
        unchanged()
    }

    private fun interrupt() {
        val storage = object : WorkspaceStorage by root {
            override fun write(path: String, writer: (OutputStream) -> Unit) {
                root.write(path, writer)
                if (path == "last") throw Error("process stopped")
            }
        }
        assertThrows(Error::class.java) { batch(storage).commit() }
        assertTrue(cache.listFiles()!!.any { it.extension == "pending" })
    }

    @Test fun recoveryRequiresTheOriginalWritableRootAndIsIdempotent() {
        interrupt()
        WorkspaceTransaction.recover(cache, LocalHomeStorage(folder.newFolder("other")), null, true)
        assertThrows(IllegalStateException::class.java) { WorkspaceTransaction.recover(cache, root, null, false) }
        assertEquals("last", data("last"))
        repeat(2) { WorkspaceTransaction.recover(cache, root, null, true) }
        unchanged()
    }

    @Test fun recoveryDoesNotOverwriteANewerEdit() {
        interrupt()
        write("old", "saved externally")
        assertThrows(IllegalStateException::class.java) { WorkspaceTransaction.recover(cache, root, null, true) }
        assertEquals("saved externally", data("old"))
        write("old", "first")
        WorkspaceTransaction.recover(cache, root, null, true)
        unchanged()
    }

    @Test fun failedFolderCreationNeverRemovesAnExistingName() {
        for (renamed in listOf(false, true)) {
            val storage = object : WorkspaceStorage by root {
                override fun createFolder(path: String): String {
                    root.createFolder(path)
                    if (renamed) return root.createFolder("$path (1)")
                    error("name already exists")
                }
            }
            val tx = batch(storage)
            assertThrows(IllegalStateException::class.java) { tx.commit() }
            assertTrue(root.isFolder("nested"))
            assertTrue(!root.exists("nested (1)"))
            root.deleteFolder("nested", false)
            unchanged()
        }
    }

    @Test fun keepingAnExternalEditIsOptionalAndDoesNotHoldTheWorkspaceLock() {
        interrupt()
        write("last", "important change")
        var reviews = 0
        assertThrows(IllegalStateException::class.java) {
            WorkspaceTransaction.recover(cache, root, null, true) {
                reviews++
                assertTrue(!Thread.holdsLock(WorkspaceFiles))
                assertEquals(WorkspaceTransaction.RecoveryReview("last", null, false), it)
                false
            }
        }
        assertEquals(1, reviews)
        assertEquals("important change", data("last"))
        assertEquals("replacement", data("old"))
        assertTrue(cache.listFiles()!!.single().extension == "pending")
        WorkspaceTransaction.recover(cache, root, null, true) {
            // Changes made while the question is open need a separate decision.
            if (reviews++ == 1) write("old", "newer edit")
            else assertEquals(WorkspaceTransaction.RecoveryReview("old", 5, false), it)
            true
        }
        assertEquals(3, reviews)
        assertEquals("important change", data("last"))
        assertEquals("newer edit", data("old"))
        assertEquals("restore me", data("removed"))
        assertTrue(!root.exists("nested") && cache.listFiles()!!.isEmpty())
    }

    @Test fun keepingAFileAlsoPreservesItsParentsWithoutSkippingItsSiblings() {
        interrupt()
        write("nested/child/item", "edited after interruption")
        val kept = mutableListOf<String>()
        WorkspaceTransaction.recover(cache, root, null, true) { kept.add(it.path) }
        assertEquals(listOf("nested/child/item"), kept)
        assertEquals("edited after interruption", data("nested/child/item"))
        assertEquals("first", data("old"))
        assertTrue(!root.exists("last") && cache.listFiles()!!.isEmpty())
    }

    @Test fun recoveryNeverPromptsForADifferentGrantOrReadOnlyConversation() {
        interrupt()
        write("old", "newer")
        val other = LocalHomeStorage(folder.newFolder("elsewhere"))
        var asked = false
        WorkspaceTransaction.recover(cache, other, null, true) { asked = true; true }
        assertThrows(IllegalStateException::class.java) {
            WorkspaceTransaction.recover(cache, root, null, false) { asked = true; true }
        }
        assertTrue(!asked && cache.listFiles()!!.isNotEmpty())
        assertEquals("newer", data("old"))
        WorkspaceTransaction.recover(cache, null, root, true) {
            assertEquals("~/.dsh/old", it.path)
            true
        }
        assertEquals("newer", data("old"))
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun recoveryPreservesTypeChangesAndDirectoriesWithNewContents() {
        interrupt()
        root.deleteFile("old")
        root.createFolder("old")
        write("old/document", "new")
        write("nested/child/foreign", "other")
        val kept = mutableListOf<String>()
        WorkspaceTransaction.recover(cache, root, null, true) { kept.add(it.path) }
        assertEquals(listOf("nested/child", "old"), kept)
        assertTrue(!root.exists("last") && !root.exists("nested/child/item"))
        assertEquals("new", data("old/document"))
        assertEquals("other", data("nested/child/foreign"))
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun completedTransactionDoesNotLeaveABackup() {
        batch(root).commit()
        assertTrue(cache.listFiles().isNullOrEmpty())
        assertEquals("replacement", data("old"))
        assertEquals("added", data("nested/child/item"))
        assertTrue(!root.exists("removed"))
    }
}
