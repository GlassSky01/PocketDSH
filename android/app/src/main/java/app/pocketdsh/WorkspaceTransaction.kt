package app.pocketdsh

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/** Durable undo journal for a single approved script. Pending entries are replayed
 * only against the original grant and only if the destination still matches. */
internal class WorkspaceTransaction(private val directory: File, private val active: () -> Unit) {
    private data class Step(
        val file: ShellPath, val before: ByteArray?, val after: ByteArray?, val folder: Boolean,
    )

    /** UI-only metadata. Never expose the saved bytes or a directory identifier. */
    data class RecoveryReview(val path: String, val previousBytes: Int?, val folder: Boolean)
    private data class Kept(val journal: String, val root: String, val path: String)
    private data class Conflict(val key: Kept, val review: RecoveryReview)
    private class Changed(path: String) : IllegalStateException("File changed at $path. Manual recovery required.")

    private data class Undo(
        val file: ShellPath, val before: ByteArray?, val afterHash: ByteArray?, val folder: Boolean,
    )

    var destination: String? = null
        private set
    var incomplete = false
        private set
    private var saved = 0L
    private val steps = mutableListOf<Step>()
    private val names = mutableSetOf<Pair<String, String>>()
    private val roots = mutableMapOf<WorkspaceStorage, String>()
    // Only during planning. The old path and the saved value are both resolved
    // afresh for every step. Never reuse a directory listing across a write.
    private val existingParents = mutableSetOf<Pair<String, String>>()

    fun put(file: ShellPath, before: ByteArray?, after: ByteArray?, folder: Boolean = false) {
        workspacePath(file.path)
        require(steps.size < 512 && (before != null || after != null)) { "[limit] A transaction may change at most 512 paths." }
        require((before?.size ?: 0) <= MAX_FILE && (after?.size ?: 0) <= MAX_FILE) { "[limit] File exceeds 16 MiB." }
        val root = roots.getOrPut(file.root) { identity(file.root) }
        check(names.add(root to file.path.lowercase())) { "Duplicate write: " + file.label }
        saved += before?.size ?: 0
        require(saved <= 33_554_432) { "[limit] Undo data exceeds 32 MiB." }
        steps.add(Step(file, before, after, folder))
    }

    /** Git creates missing object/ref directories before writing the first child. */
    fun parents(file: ShellPath) {
        val root = roots.getOrPut(file.root) { identity(file.root) }
        val parent = file.path.substringBeforeLast('/', "")
        if (parent.isEmpty() || (root to parent.lowercase()) in names || (root to parent) in existingParents) return
        if (file.root.exists(parent)) {
            existingParents.add(root to parent)
            return
        }
        val folder = file.copy(path = parent, label = file.label.substringBeforeLast('/'))
        parents(folder)
        put(folder, null, ByteArray(0), folder = true)
    }

    private fun RandomAccessFile.markAttempted(count: Int) {
        seek(0)
        writeInt(count)
        fd.sync()
    }

    fun commit(beforeWrite: (ShellPath) -> Unit = {}, beforeFinish: () -> Unit = {}) = synchronized(WorkspaceFiles) {
        if (steps.isEmpty()) return@synchronized
        active()
        check(roots.keys.all { it.canWriteWorkspace() }) { "Write grant expired." }
        check(directory.isDirectory || directory.mkdirs())
        val id = UUID.randomUUID().toString()
        val pending = File(directory, "$id.pending")
        val temp = File(directory, "$id.tmp")
        try {
            temp.outputStream().use { output ->
                val data = DataOutputStream(output.buffered())
                data.writeInt(0)
                data.writeInt(MAGIC)
                data.writeInt(steps.size)
                for ((file, before, after, folder) in steps) {
                    active()
                    data.writeUTF(roots.getValue(file.root))
                    data.writeUTF(file.path)
                    data.writeBoolean(folder)
                    data.writeInt(before?.size ?: -1)
                    if (before != null) data.write(before)
                    data.writeBoolean(after != null)
                    if (after != null) data.write(digest(after))
                }
                data.flush()
                output.fd.sync()
            }
            Files.move(temp.toPath(), pending.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }

        var attempted = 0
        try {
            RandomAccessFile(pending, "rw").use { marker ->
                for ((i, step) in steps.withIndex()) {
                    active()
                    val (file, before, after, folder) = step
                    destination = file.label
                    val root = file.root
                    check(matches(root, file.path, folder, before?.let(::digest))) {
                        "Destination changed before write: " + file.label
                    }
                    active()
                    beforeWrite(file)
                    marker.markAttempted(i + 1)
                    attempted++
                    if (folder) {
                        if (after == null) root.deleteFolder(file.path, false)
                        else try {
                            val actual = root.createFolder(file.path)
                            if (actual != file.path) {
                                runCatching { root.deleteFolder(actual, false) }
                                error("Provider renamed folder: " + file.label)
                            }
                        } catch (failure: Exception) {
                            // A name collision can mean another app created this
                            // directory. Never roll it back as our own.
                            attempted--
                            marker.markAttempted(attempted)
                            throw failure
                        }
                    } else if (after == null) root.deleteFile(file.path)
                    else root.write(file.path) { it.write(after) }
                    check(matches(root, file.path, folder, after?.let(::digest))) {
                        "Provider did not save the requested content: " + file.label
                    }
                }
            }
            // A later write (or cancellation during the last provider call)
            // can invalidate an earlier path. Keep the journal until the entire
            // batch has been checked against the live grant.
            for ((file, _, after, folder) in steps) {
                active()
                check(matches(file.root, file.path, folder, after?.let(::digest))) {
                    "Destination changed during write: " + file.label
                }
            }
            beforeFinish()
            active()
            check(pending.delete()) { "Could not finish workspace transaction." }
        } catch (error: Exception) {
            val blocked = mutableListOf<String>()
            for (i in attempted - 1 downTo 0) {
                val (file, before, after, folder) = steps[i]
                runCatching {
                    restore(file.root, file.path, folder, before, after?.let(::digest))
                }.onFailure {
                    blocked.add(file.label)
                    error.addSuppressed(it)
                }
            }
            if (blocked.isNotEmpty() || !pending.delete()) {
                incomplete = true
                val paths = blocked.joinToString(limit = 3).ifEmpty { "the undo journal" }
                throw IllegalStateException("Workspace rollback incomplete. Check $paths before retrying.", error)
            }
            throw error
        }
    }

    companion object {
        private const val MAX_FILE = 16_777_216
        private const val MAGIC = 0x50445431
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun identity(root: WorkspaceStorage) = digest(root.instructionIdentity().toByteArray()).gitHex()

        private fun matches(root: WorkspaceStorage, path: String, folder: Boolean, expected: ByteArray?): Boolean {
            if (expected == null) return !root.exists(path)
            if (folder) {
                if (root is DocumentWorkspaceStorage) return root.isFolder(path)
                if (root is LocalHomeStorage) return root.isFolder(path)
                if (!root.exists(path)) return false
                root.listFolder(path)
                return true
            }
            val hash = MessageDigest.getInstance("SHA-256")
            // A SAF lookup walks each level of the tree. Resolve the name and
            // open that exact document in a single pass, including after writes.
            val stream = when {
                root is DocumentWorkspaceStorage -> root.openIfPresent(path) ?: return false
                root.exists(path) -> root.open(path)
                else -> return false
            }
            var total = 0
            stream.use { input ->
                val buffer = ByteArray(32768)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_FILE) return false
                    hash.update(buffer, 0, count)
                }
            }
            // A short or empty file might have been saved by another program.
            // A common prefix never proves that we own the current bytes.
            return hash.digest().contentEquals(expected)
        }

        private fun restore(root: WorkspaceStorage, path: String, folder: Boolean, before: ByteArray?,
                            expected: ByteArray?) {
            if (!folder && (root is DocumentWorkspaceStorage && root.isFolder(path) ||
                root is LocalHomeStorage && root.isFolder(path))) throw Changed(path)
            if (matches(root, path, folder, before?.let(::digest))) return
            if (!matches(root, path, folder, expected)) throw Changed(path)
            if (folder) {
                if (before == null) {
                    if (root.listFolder(path).isNotEmpty()) throw Changed(path)
                    root.deleteFolder(path, false)
                } else check(root.createFolder(path) == path)
            } else if (before == null) root.deleteFile(path)
            else root.write(path) { it.write(before) }
            check(matches(root, path, folder, before?.let(::digest))) { "Could not restore $path." }
        }

        /**
         * Each approval keeps just one path in a specific interrupted operation.
         * Release the file lock while waiting for the user. On resume, re-open
         * the journal and re-check every grant and file before writing anything.
         */
        fun recover(directory: File, workspace: WorkspaceStorage?, home: WorkspaceStorage?, writable: Boolean,
                    keepChanged: ((RecoveryReview) -> Boolean)? = null) {
            val kept = mutableSetOf<Kept>()
            while (true) {
                val conflict = synchronized(WorkspaceFiles) {
                    recoverNext(directory, workspace, home, writable, kept)
                } ?: return
                check(keepChanged?.invoke(conflict.review) == true) {
                    "File recovery paused at " + conflict.review.path + ". Check the file and retry."
                }
                check(kept.add(conflict.key))
            }
        }

        private fun recoverNext(directory: File, workspace: WorkspaceStorage?, home: WorkspaceStorage?,
                                writable: Boolean, kept: Set<Kept>): Conflict? {
            val files = directory.listFiles() ?: return null
            val roots = listOfNotNull(workspace, home).associateBy(::identity)
            for (file in files) {
                if (file.extension == "tmp") {
                    file.delete()
                    continue
                }
                if (file.extension != "pending") continue
                val undo = mutableListOf<Undo>()
                var absent = false
                DataInputStream(file.inputStream().buffered()).use { input ->
                    val attempted = input.readInt()
                    require(input.readInt() == MAGIC)
                    val count = input.readInt()
                    require(count in 1..512 && attempted in 0..count)
                    var total = 0
                    repeat(attempted) {
                        val root = roots[input.readUTF()]
                        val path = input.readUTF()
                        workspacePath(path)
                        val folder = input.readBoolean()
                        val size = input.readInt()
                        require(size in -1..MAX_FILE)
                        total += maxOf(0, size)
                        require(total <= 33_554_432)
                        val before = if (size < 0) null else ByteArray(size).also { input.readFully(it) }
                        val afterHash = if (!input.readBoolean()) null else ByteArray(32).also { input.readFully(it) }
                        if (root == null) absent = true
                        else {
                            val label = if (root === home) "~/.dsh/$path" else path
                            undo.add(Undo(ShellPath(root, path, label), before, afterHash, folder))
                        }
                    }
                }
                if (absent && undo.isEmpty()) continue
                check(!absent) { "Reconnect the original workspace and global directory to recover an interrupted write." }
                check(undo.isEmpty() || writable && undo.map { it.file.root }.distinct().all { it.canWriteWorkspace() }) {
                    "Pending recovery requires write access."
                }
                for ((target, before, afterHash, folder) in undo.asReversed()) {
                    val (root, path, label) = target
                    val key = Kept(file.name, identity(root), path)
                    if (key in kept) continue
                    // A kept file also needs any of its newly-created parents.
                    if (folder && before == null && kept.any {
                        it.journal == key.journal && it.root == key.root && it.path.startsWith("$path/")
                    }) continue
                    try {
                        restore(root, path, folder, before, afterHash)
                    } catch (_: Changed) {
                        return Conflict(key, RecoveryReview(label, before?.size, folder))
                    }
                }
                check(file.delete())
            }
            return null
        }
    }
}
