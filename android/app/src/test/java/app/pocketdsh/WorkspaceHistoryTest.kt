package app.pocketdsh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceHistoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val directory get() = File(tmp.root, "transactions")
    private val root by lazy { LocalHomeStorage(tmp.newFolder("workspace")) }
    private val home by lazy { LocalHomeStorage(tmp.newFolder("home")) }
    private val owner = checkNotNull(WorkspaceHistory.owner("session", "reply"))
    private val next = checkNotNull(WorkspaceHistory.owner("session", "other"))
    private var clock = 1_700_000_000_000L
    private val history get() = WorkspaceHistory(directory) { clock }
    private fun read(path: String) = root.readBounded(path, 1_048_576)
    private fun text(path: String) = read(path).decodeToString()
    private fun write(path: String, content: String) = root.write(path) { it.write(content.toByteArray()) }

    private fun batch(who: WorkspaceHistory.Owner = owner, plan: WorkspaceTransaction.() -> Unit) {
        WorkspaceTransaction(directory) {}.retain(who).apply(plan).commit()
    }

    private fun WorkspaceTransaction.save(path: String, data: String?, storage: WorkspaceStorage = root) {
        val item = ShellPath(storage, path, if (storage === root) path else "~/.dsh/$path")
        if (data != null) parents(item)
        put(item, if (storage.exists(path)) storage.readBounded(path, 1_048_576) else null, data?.toByteArray())
    }

    @Test fun mergeAllEditsInTurnAndUndoOneThenRemainder() {
        write("a", "start")
        batch { save("a", "step 1"); save("z/b", "created") }
        batch { save("a", "step 2"); save("same", "global", home) }
        val review = history.review(owner)
        assertEquals(listOf("a","z/","z/b","~/.dsh/same"), review.items.map { it.path })
        assertTrue(history.review(next).items.isEmpty())
        assertEquals(1, history.undo(root, home, owner, review.revision, review.items.first().id))
        assertEquals("start", text("a"))
        assertTrue(root.exists("z/b") && home.exists("same"))
        assertThrows(IllegalStateException::class.java) { history.undo(root, home, owner, review.revision) }
        val remaining = history.review(owner)
        assertEquals(3, history.undo(root, home, owner, remaining.revision))
        assertTrue(!root.exists("z") && !home.exists("same"))
        assertTrue(history.review(owner).items.isEmpty())
        assertTrue(history.trash(root, home).isEmpty())
    }

    @Test fun conflictPreflightProtectsOtherFilesAndRequiresOriginalGrant() {
        batch { save("a", "one"); save("b","two") }
        val review = history.review(owner)
        for (other in listOf(home, null)) {
            assertThrows(IllegalStateException::class.java) { history.undo(other, null, owner, review.revision) }
        }
        val readOnly = object : WorkspaceStorage by root { override fun canWriteWorkspace() = false }
        assertThrows(IllegalStateException::class.java) { history.undo(readOnly, null, owner, review.revision) }
        write("b", "external")
        assertThrows(IllegalStateException::class.java) { history.undo(root, null, owner, review.revision) }
        assertEquals("one", text("a"))
        assertEquals("external", text("b"))
        assertEquals(1, history.undo(root, null, owner, review.revision, review.items.first().id))
        assertTrue(!root.exists("a"))
    }

    @Test fun neverBridgeAnExternalChangeBetweenTwoCommandsOfTheSameTurn() {
        write("a", "start")
        batch { save("a","first") }
        write("a", "other program")
        batch { save("a","last") }
        val review = history.review(owner)
        assertThrows(IllegalStateException::class.java) { history.undo(root, null, owner, review.revision) }
        assertEquals("last", text("a"))
    }

    @Test fun undoOfNewDirectoryDoesNotDeleteUnrelatedChildren() {
        batch { save("d/a","changed") }
        write("d/other","foreign")
        assertThrows(IllegalStateException::class.java) { history.undo(root,null,owner,history.review(owner).revision) }
        assertEquals("foreign", text("d/other"))
        assertEquals("changed", text("d/a"))
    }

    @Test fun deletedBytesStayPrivateAcrossRecoveryAndCanOnlyBeRestoredOnce() {
        val bytes = byteArrayOf(0, 1, -1, 0, -8, 8)
        root.write("blob") { it.write(bytes) }
        batch { save("blob", null) }
        WorkspaceTransaction.recover(directory,root,home,true)
        assertTrue(!root.exists("blob"))
        assertTrue(history.trash(home, null).isEmpty())
        val item = history.trash(root, null).single()
        assertEquals(6L, item.bytes)
        write("blob", "re-created")
        assertThrows(IllegalStateException::class.java) { history.restore(root,null,item.id) }
        assertEquals("re-created", text("blob"))
        root.deleteFile("blob")
        assertEquals(1, history.restore(root,null,item.id))
        assertArrayEquals(bytes, read("blob"))
        assertTrue(history.trash(root,null).isEmpty())
        assertTrue(history.review(owner).items.isEmpty())
        assertThrows(IllegalStateException::class.java) { history.restore(root,null,item.id) }
    }

    @Test fun gitUndoOnlyChangesWorkFiles() {
        batch(owner.copy(omitGit = true)) {
            save("repo/.git/HEAD","branch")
            save("repo/work","file")
        }
        assertTrue(history.review(owner).items.none { ".git" in it.path })
        val row = history.review(owner).items.single { it.path == "repo/work" }
        history.undo(root, null, owner, history.review(owner).revision, row.id)
        assertEquals("branch", text("repo/.git/HEAD"))
        assertTrue(!root.exists("repo/work"))
    }

    @Test fun folderTrashRestoresNestedBytesAndEmptyDirectoriesAsOneItem() {
        root.createFolder("dir")
        root.createFolder("dir/empty")
        root.createFolder("dir/nested")
        root.write("dir/nested/file.bin") { it.write(byteArrayOf(0, -2, 7)) }
        fun remove(recursive: Boolean) = WorkspaceTransaction(directory) {}.retain(owner)
            .removeTree(ShellPath(root, "dir", "dir"), recursive)
        assertThrows(IllegalArgumentException::class.java) { remove(false) }
        assertTrue(root.exists("dir/nested/file.bin"))
        remove(true)
        assertTrue(!root.exists("dir"))
        val item = history.trash(root, null).single()
        assertEquals("dir/", item.path)
        assertEquals(4, item.count)
        assertEquals(3L, item.bytes)
        assertEquals(4, history.restore(root, null, item.id))
        assertArrayEquals(byteArrayOf(0, -2, 7), read("dir/nested/file.bin"))
        assertTrue(root.isFolder("dir/empty") && history.trash(root, null).isEmpty())
    }

    @Test fun interruptedFolderRemovalRestoresPreviouslyRemovedChildren() {
        root.createFolder("dir")
        write("dir/a", "inside")
        val storage = object : WorkspaceStorage by root {
            override fun deleteFolder(path: String, recursive: Boolean) {
                assertTrue(!recursive)
                this@WorkspaceHistoryTest.write("dir/other", "foreign")
                root.deleteFolder(path, false)
            }
        }
        assertThrows(IllegalStateException::class.java) {
            WorkspaceTransaction(directory) {}.retain(owner).removeTree(ShellPath(storage, "dir", "dir"), true)
        }
        assertEquals("foreign", text("dir/other"))
        assertEquals("inside", text("dir/a"))
        assertTrue(history.trash(root, null).isEmpty())
    }

    @Test fun contentCorruptionIsDetectedBeforeReplacingAFile() {
        write("example", "original version")
        batch { save("example", "written") }
        val file = File(directory, "history").listFiles()!!.single()
        val bytes = file.readBytes()
        val position = bytes.toString(Charsets.ISO_8859_1).indexOf("original version")
        check(position > 0)
        bytes[position]++
        file.writeBytes(bytes)
        assertThrows(IllegalStateException::class.java) { history.undo(root, null, owner, history.review(owner).revision) }
        assertEquals("written", text("example"))
    }

    private fun move(from: String, to: String, perform: () -> String = { root.renameFolder(from, to) }) {
        WorkspaceTransaction(directory) {}.retain(owner)
            .relocateTree(ShellPath(root, from, from), ShellPath(root, to, to), perform)
    }

    @Test fun undoFollowsRepeatedNativeMovesWithoutCreatingTrashOrDroppingSiblings() {
        root.createFolder("first")
        write("first/a", "a")
        write("first/b", "b")
        move("first", "middle")
        move("middle", "last")
        assertTrue(!root.exists("first") && !root.exists("middle"))
        assertTrue(history.trash(root, null).isEmpty())
        val review = history.review(owner)
        assertTrue(review.items.size == 6 && review.items.all { it.kind == "moved" })
        val item = review.items.single { it.path == "last/a" }
        history.undo(root, null, owner, review.revision, item.id)
        assertEquals("a", text("first/a"))
        assertTrue(!root.exists("last/a"))
        assertEquals("b", text("last/b"))
        history.undo(root, null, owner, history.review(owner).revision)
        assertEquals("b", text("first/b"))
        assertTrue(!root.exists("last") && !root.exists("middle") && history.review(owner).items.isEmpty())
    }

    @Test fun failedNativeMoveKeepsAnExternalDestinationAndCanRecoverAfterProcessDeath() {
        root.createFolder("source")
        write("source/a", "important")
        assertThrows(IllegalStateException::class.java) {
            move("source", "race") {
                root.createFolder("race")
                write("race/a", "important")
                error("collision")
            }
        }
        assertEquals("important", text("race/a"))
        assertThrows(Error::class.java) {
            move("source", "destination") {
                root.renameFolder("source", "destination")
                throw Error("simulated process death")
            }
        }
        assertTrue(!root.exists("source") && root.exists("destination/a"))
        WorkspaceTransaction.recover(directory, root, null, true)
        assertEquals("important", text("source/a"))
        assertTrue(!root.exists("destination") && history.review(owner).items.isEmpty())
    }

    @Test fun undoDoesNotRemoveAnotherActiveGrantWithinTheOldTarget() {
        batch { save("new-home/file","created") }
        val nested = LocalHomeStorage(File(root.location(), "new-home"))
        assertThrows(IllegalArgumentException::class.java) {
            history.undo(root,nested,owner,history.review(owner).revision)
        }
        assertEquals("created", text("new-home/file"))
    }

    @Test fun failedCommitLeavesNoUndoOrTrashEntry() {
        write("x", "original")
        assertThrows(IllegalStateException::class.java) {
            batch {
                save("x", null)
                put(ShellPath(root, "missing", "missing"), "oops".toByteArray(), null)
            }
        }
        assertEquals("original", text("x"))
        assertTrue(history.trash(root, null).isEmpty() && history.review(owner).items.isEmpty())
    }

    @Test fun consecutiveBinaryWritesKeepOnlyTheOriginalAndAnyDeletedVersion() {
        val path = ShellPath(root, "image", "image")
        val initial = ByteArray(300_000) { it.toByte() }
        root.write("image") { it.write(initial) }
        var latest = initial
        repeat(8) { i ->
            val updated = BinaryFiles.patch(latest, byteArrayOf(-1), i)
            batch { put(path, latest, updated) }
            latest = updated
        }
        val dir = File(directory, "history")
        assertTrue(dir.listFiles()!!.sumOf { it.length() } < initial.size + 8192L)
        val review = history.review(owner)
        assertEquals(initial.size.toLong(), review.items.single().bytes)
        batch { put(path, latest, null) }
        history.restore(root, null, history.trash(root, null).single().id)
        assertArrayEquals(latest, read("image"))
        assertThrows(IllegalStateException::class.java) { history.undo(root, null, owner, review.revision) }
        history.undo(root, null, owner, history.review(owner).revision)
        assertArrayEquals(initial, read("image"))
        assertTrue(history.review(owner).items.isEmpty() && history.trash(root, null).isEmpty())
        assertTrue(dir.listFiles()!!.sumOf { it.length() } < 2 * initial.size + 8192L)
    }

    @Test fun compactedBatchKeepsIndependentOriginsAcrossGrantsAndMissingFiles() {
        write("a","first")
        batch { save("a", "next"); save("b", "new"); save("a", "global", home) }
        batch { save("a", "later"); save("b", "later"); save("c", "created"); save("a","edited",home) }
        val review = history.review(owner)
        assertEquals(4, history.undo(root, home, owner, review.revision))
        assertEquals("first", text("a"))
        assertTrue(!root.exists("b") && !root.exists("c") && !home.exists("a"))
        assertTrue(history.review(owner).items.isEmpty())
    }

    @Test fun missingOriginalNeverTurnsACompactedEditIntoADeletion() {
        write("a","old")
        batch { save("a","one") }
        val original = File(directory, "history").listFiles()!!.single()
        batch { save("a","two") }
        assertTrue(original.delete())
        assertThrows(IllegalStateException::class.java) { history.review(owner) }
        assertEquals("two", text("a"))
    }

    @Test fun fullTurnStillAllowsUndoAndBlocksAnAdditionalWrite() {
        write("a","start")
        repeat(256) { i -> batch { save("a", i.toString()) } }
        assertThrows(IllegalStateException::class.java) { batch { save("a","too many") } }
        assertEquals("255", text("a"))
        val revision = history.review(owner).revision
        assertEquals(1, history.undo(root, null, owner, revision))
        assertEquals("start", text("a"))
        assertTrue(history.review(owner).items.isEmpty())
        batch(next) { save("a", "next turn") }
        assertEquals("next turn", text("a"))
    }

    @Test fun expiredTurnsAreCleanedWithoutTouchingPendingRecovery() {
        write("x", "old")
        batch { save("x",null) }
        val interrupted = File(directory, "other.pending").apply { writeText("interrupted") }
        clock = System.currentTimeMillis() + 8L * 86_400_000
        assertTrue(history.trash(root,null).isEmpty() && history.review(owner).items.isEmpty())
        assertTrue(File(directory, "history").listFiles()!!.isEmpty())
        assertTrue(interrupted.isFile)
    }
}
