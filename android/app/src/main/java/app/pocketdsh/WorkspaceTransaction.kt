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
        require(steps.size < 512 && (before != null || after != null))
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

    fun commit() = synchronized(WorkspaceFiles) {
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
        var partial: ByteArray? = null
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
                    marker.seek(0)
                    marker.writeInt(i + 1)
                    marker.fd.sync()
                    attempted++
                    if (folder) {
                        if (after == null) root.deleteFolder(file.path, false)
                        else {
                            val actual = root.createFolder(file.path)
                            if (actual != file.path) {
                                runCatching { root.deleteFolder(actual, false) }
                                error("Provider renamed folder: " + file.label)
                            }
                        }
                    } else if (after == null) root.deleteFile(file.path)
                    else root.write(file.path) {
                        // Only the stream we actually opened can leave a partial
                        // write. Direct storage replaces the file atomically.
                        if (root !is LocalHomeStorage) partial = after
                        it.write(after)
                    }
                    check(matches(root, file.path, folder, after?.let(::digest))) {
                        "Provider did not save the requested content: " + file.label
                    }
                    partial = null
                }
            }
            check(pending.delete()) { "Could not finish workspace transaction." }
        } catch (error: Exception) {
            val blocked = mutableListOf<String>()
            for (i in attempted - 1 downTo 0) {
                val (file, before, after, folder) = steps[i]
                runCatching {
                    restore(file.root, file.path, folder, before, after?.let(::digest),
                        if (i == attempted - 1) partial else null)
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
        private const val MAGIC = 0x50445431
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun identity(root: WorkspaceStorage) = digest(root.instructionIdentity().toByteArray()).gitHex()

        private fun matches(root: WorkspaceStorage, path: String, folder: Boolean, expected: ByteArray?,
                            partial: ByteArray? = null): Boolean {
            if (expected == null) return !root.exists(path)
            if (folder) {
                if (root is DocumentWorkspaceStorage) return root.isFolder(path)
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
                    if (total > 16_777_216) return false
                    hash.update(buffer, 0, count)
                }
            }
            val actual = hash.digest()
            if (actual.contentEquals(expected)) return true
            // A provider can truncate a write or fail part-way through. A
            // different file must survive, even when the provider threw.
            if (partial == null || total >= partial.size) return false
            hash.update(partial, 0, total)
            return hash.digest().contentEquals(actual)
        }

        private fun restore(root: WorkspaceStorage, path: String, folder: Boolean, before: ByteArray?,
                            expected: ByteArray?, partial: ByteArray? = null) {
            if (matches(root, path, folder, before?.let(::digest))) return
            check(matches(root, path, folder, expected, partial)) { "Newer change at $path. Manual recovery required." }
            if (folder) {
                if (before == null) root.deleteFolder(path, false)
                else check(root.createFolder(path) == path)
            } else if (before == null) root.deleteFile(path)
            else root.write(path) { it.write(before) }
            check(matches(root, path, folder, before?.let(::digest))) { "Could not restore $path." }
        }

        fun recover(directory: File, workspace: WorkspaceStorage?, home: WorkspaceStorage?, writable: Boolean) =
            synchronized(WorkspaceFiles) {
                val files = directory.listFiles() ?: return@synchronized
                val roots = listOfNotNull(workspace, home).associateBy(::identity)
                for (file in files) {
                    if (file.extension == "tmp") {
                        file.delete()
                        continue
                    }
                    if (file.extension != "pending") continue
                    val undo = mutableListOf<() -> Unit>()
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
                            require(size in -1..16_777_216)
                            total += maxOf(0, size)
                            require(total <= 33_554_432)
                            val before = if (size < 0) null else ByteArray(size).also { input.readFully(it) }
                            val after = if (!input.readBoolean()) null else ByteArray(32).also { input.readFully(it) }
                            if (root == null) absent = true
                            else undo.add {
                                check(writable && root.canWriteWorkspace()) { "Pending recovery requires write access." }
                                restore(root, path, folder, before, after)
                            }
                        }
                    }
                    if (absent && undo.isEmpty()) continue
                    check(!absent) { "Reconnect the original workspace and global directory to recover an interrupted write." }
                    undo.asReversed().forEach { it() }
                    check(file.delete())
                }
            }
    }
}
